"""
虚拟换装客户端，默认使用千问 qwen-image-3.0 图像编辑。

默认路径通过同步多模态图像编辑接口，按人物加最多两件服饰分批处理。
接受图片 bytes，内部转 Base64；任何批次失败均返回 None。
显式配置旧 aitryon 模型时保留原 URL 上传和异步轮询接口以兼容旧部署。
"""
import asyncio
import logging
import time

import httpx

from shared.metrics import record_vton_call
from shared.model_client.dashscope_uploader import DashScopeUploader

logger = logging.getLogger(__name__)

# 重试参数（后端架构方案 §4.3：模型 API 瞬时失败重试 3 次，间隔 2s/4s/8s）
MAX_RETRIES = 3
RETRY_BACKOFF = [2, 4, 8]

# 异步任务轮询参数（千问 aitryon-plus 耗时约 90s，延长超时到 180s）
POLL_INITIAL_DELAY = 3.0   # 创建任务后首次查询的等待秒数
POLL_INTERVAL = 3.0        # 后续每次查询的间隔秒数
POLL_MAX_DURATION = 180.0  # 单次 try_on 的最大等待秒数（超时返回 None）

# HTTP 单次请求超时
HTTP_TIMEOUT = 30


# ============================================================================
# 千问 aitryon-plus 实现（默认）
# ============================================================================

# 千问 API 路径
QWEN_VTON_CREATE_PATH = "/services/aigc/image2image/image-synthesis"
QWEN_TASK_QUERY_PATH_PREFIX = "/tasks/"


class QwenVtonClient:
    """统一换装接口，按显式模型配置选择现代图像编辑或旧版异步 API。"""

    @classmethod
    def from_settings(cls, settings, oss_uploader=None):
        url = settings.qwen_vton_api_url.strip()
        key = settings.qwen_vton_api_key.strip()
        if bool(url) != bool(key):
            raise ValueError("QWEN_VTON_API_URL and QWEN_VTON_API_KEY must be configured together")
        if url and (not url.startswith("https://") or not settings.qwen_vton_model.startswith("qwen-image-")):
            raise ValueError("A dedicated VTON gateway requires HTTPS and a qwen-image model")
        return cls(api_url=url or settings.qwen_api_url, api_key=key or settings.qwen_api_key or settings.llm_api_key,
                   model=settings.qwen_vton_model, oss_uploader=oss_uploader)

    def __init__(
        self,
        api_url: str = "",
        api_key: str = "",
        model: str = "qwen-image-3.0",
        oss_uploader=None,
        timeout: int = HTTP_TIMEOUT,
    ):
        """
        Args:
            api_url: 千问 DashScope base URL（如 https://dashscope.aliyuncs.com/api/v1）
            api_key: 千问 API Key（复用 llm_api_key）
            model: 默认 qwen-image-3.0；显式旧模型配置保留 legacy 请求协议
            oss_uploader: OssUploader 实例（用于 bytes → URL 转换）
                          OSS 未配置时降级用百炼临时存储（DashScopeUploader）
            timeout: HTTP 单次请求超时秒数（不含轮询等待）
        """
        self.api_url = api_url.rstrip("/")
        self.api_key = api_key
        self.model = model
        self.oss_uploader = oss_uploader
        self.timeout = timeout
        # trust_env=False：阿里百炼是国内服务，不走系统代理
        self._client = httpx.AsyncClient(timeout=timeout, trust_env=False)
        # 百炼临时存储上传器（OSS 未配置时降级用，复用同一个 API Key）
        self._ds_uploader = DashScopeUploader(api_key) if api_key else None

    def _is_configured(self) -> bool:
        """是否配置了千问 API（api_url + api_key）"""
        return bool(self.api_url and self.api_key)

    def _build_headers(self) -> dict[str, str]:
        """构造请求头

        X-DashScope-Async: enable — 异步任务模式
        X-DashScope-OssResourceResolve: enable — 解析百炼临时存储 oss:// URL
        """
        return {
            "Content-Type": "application/json",
            "Authorization": f"Bearer {self.api_key}",
            "X-DashScope-Async": "enable",
            "X-DashScope-OssResourceResolve": "enable",
        }

    async def _upload_to_url(self, image_bytes: bytes, tag: str = "vton") -> str | None:
        """上传图片获得公网可访问的 URL

        优先级：
        1. OssUploader（OSS 配置完整时）→ 返回 https://xxx.aliyuncs.com/... URL
        2. DashScopeUploader（OSS 未配置时）→ 返回 oss://... URL（需 X-DashScope-OssResourceResolve: enable）
        两者均不可用返回 None。

        Args:
            image_bytes: 图片二进制
            tag: 日志标签（person / garment）
        Returns:
            公网可访问的图片 URL 或 None
        """
        # 0. 图片预处理：确保分辨率在千问 API 要求范围内
        # 千问 aitryon-plus 要求：最大边 ≤ 4096，最小边 ≥ 150，文件大小 5kb-5mb
        image_bytes = await self._preprocess_image_size(image_bytes, tag)

        if tag in ('person',):
            from shared.model_client.image_edit_vton import image_data_url
            return image_data_url(image_bytes)

        # 1. 优先走 OSS（配置完整时）
        if self.oss_uploader is not None:
            try:
                url = await asyncio.to_thread(
                    self.oss_uploader.upload_image,
                    image_bytes,
                    "vton",
                    "png",
                )
                if url and url.startswith(("http://", "https://")):
                    return url
                # OSS 未配置降级 → 走百炼临时存储
                if url and url.startswith("/"):
                    logger.info("OSS 未配置，降级用百炼临时存储: tag=%s", tag)
                elif url is None:
                    logger.info("OSS 上传失败，降级用百炼临时存储: tag=%s", tag)
            except Exception as e:
                logger.warning("OSS 上传异常，降级用百炼临时存储: tag=%s, error=%s", tag, e)

        # 2. 百炼临时存储（OSS 未配置或失败时）
        if self._ds_uploader is not None:
            return await self._ds_uploader.upload_image(image_bytes, self.model, "png")

        logger.warning("无可用上传方式（OSS + 百炼均未配置）: tag=%s", tag)
        return None

    async def _preprocess_image_size(self, image_bytes: bytes, tag: str = "vton") -> bytes:
        """图片预处理：确保分辨率在千问 API 要求范围内

        千问 aitryon-plus 要求：
        - 最大边 ≤ 4096 像素
        - 最小边 ≥ 150 像素
        - 文件大小 5kb - 5mb

        处理策略：
        1. 最大边 > 4096 → 等比缩放到 4096
        2. 文件大小 > 5mb → JPEG 压缩到 90% 质量后重新检查
        3. 文件大小 < 5kb → 不处理（极少情况，千问 API 允许略小）
        """
        try:
            from PIL import Image
            import io as _io

            img = Image.open(_io.BytesIO(image_bytes))
            w, h = img.size
            max_side = max(w, h)
            min_side = min(w, h)

            # 1. 最大边 > 4096 → 等比缩放
            if max_side > 4096:
                ratio = 4096.0 / max_side
                new_w = int(w * ratio)
                new_h = int(h * ratio)
                # 确保最小边不小于 150
                if min(new_w, new_h) < 150:
                    logger.warning("[VTON预处理] 缩放后最小边 < 150: tag=%s, 原尺寸=%dx%d, 新尺寸=%dx%d",
                                   tag, w, h, new_w, new_h)
                img = img.resize((new_w, new_h), Image.LANCZOS)
                logger.info("[VTON预处理] 图片缩放: tag=%s, 原尺寸=%dx%d → 新尺寸=%dx%d",
                            tag, w, h, new_w, new_h)

            # 2. 文件大小检查
            buf = _io.BytesIO()
            # 统一转 RGB（避免 RGBA/Mode P 报错）
            if img.mode != "RGB":
                img = img.convert("RGB")
            img.save(buf, format="PNG")
            new_bytes = buf.getvalue()

            # 3. 文件大小 > 5mb → JPEG 压缩
            if len(new_bytes) > 5 * 1024 * 1024:
                buf = _io.BytesIO()
                img.save(buf, format="JPEG", quality=90)
                new_bytes = buf.getvalue()
                logger.info("[VTON预处理] 图片压缩为 JPEG: tag=%s, 原大小=%dKB → 新大小=%dKB",
                            tag, len(image_bytes) // 1024, len(new_bytes) // 1024)

            return new_bytes
        except Exception as e:
            logger.warning("[VTON预处理] 图片预处理失败（返回原图）: tag=%s, error=%s", tag, e)
            return image_bytes

    async def try_on(
        self,
        user_photo: bytes,
        garment_image: bytes,
    ) -> bytes | None:
        """虚拟试衣（单次调用，含异步任务轮询）

        基于 千问 aitryon-plus 实现：
        1. 上传 user_photo + garment_image 到 OSS 获得 URL
        2. POST 创建试衣任务 → task_id
        3. GET 轮询任务状态 → image_url
        4. 下载结果图 bytes

        Args:
            user_photo: 用户真人照片二进制
            garment_image: 商品图二进制（单件衣物白底图）
        Returns:
            换装效果图二进制，失败返回 None
        """
        if self.model.startswith("qwen-image"):
            return await self.try_on_chain(user_photo, [garment_image], ["服装"])
        if not self._is_configured():
            logger.warning(
                "虚拟试衣 API 未配置（需 qwen_api_url + llm_api_key + OssUploader），返回 None"
            )
            return None

        _start = time.monotonic()
        try:
            # 1. 上传图片到 OSS
            person_url = await self._upload_to_url(user_photo, "person")
            garment_url = await self._upload_to_url(garment_image, "garment")
            if not person_url or not garment_url:
                record_vton_call(status="failed", stage="try_on", duration_seconds=time.monotonic() - _start)
                return None

            # 2. 创建试衣任务
            task_id = await self._create_task(person_url, garment_url, bottom_garment_url=None)
            if task_id is None:
                record_vton_call(status="failed", stage="try_on", duration_seconds=time.monotonic() - _start)
                return None

            # 3. 轮询任务状态
            image_url = await self._poll_task(task_id)
            if image_url is None:
                record_vton_call(status="failed", stage="try_on", duration_seconds=time.monotonic() - _start)
                return None

            # 4. 下载结果图
            result = await self._download_image(image_url)
            if result is not None:
                logger.info("虚拟试衣生成成功: task_id=%s, bytes=%d", task_id, len(result))
                record_vton_call(status="success", stage="try_on", duration_seconds=time.monotonic() - _start)
            else:
                record_vton_call(status="failed", stage="try_on", duration_seconds=time.monotonic() - _start)
            return result
        except Exception as e:
            logger.error("虚拟试衣 API 异常: %s", e, exc_info=True)
            record_vton_call(status="failed", stage="try_on", duration_seconds=time.monotonic() - _start)
            return None

    async def _create_task(
        self,
        person_url: str,
        top_garment_url: str | None,
        bottom_garment_url: str | None,
    ) -> str | None:
        """创建试衣任务，返回 task_id

        千问 aitryon-plus 请求 Body：
        - model: aitryon-plus
        - input.person_image_url: 模特人物图 URL
        - input.top_garment_url: 上装/连衣裙/全身套装 URL（可选）
        - input.bottom_garment_url: 下装 URL（可选）
        - parameters.resolution: -1（与原图一致，refiner 必需）
        - parameters.restore_face: true（保留原图人脸，refiner 必需）
        """
        _start = time.monotonic()
        url = f"{self.api_url}{QWEN_VTON_CREATE_PATH}"
        input_data: dict[str, str] = {"person_image_url": person_url}
        if top_garment_url:
            input_data["top_garment_url"] = top_garment_url
        if bottom_garment_url:
            input_data["bottom_garment_url"] = bottom_garment_url

        payload = {
            "model": self.model,
            "input": input_data,
            "parameters": {
                "resolution": -1,        # 与原图一致（refiner 必需）
                "restore_face": True,    # 保留原图人脸（refiner 必需）
            },
        }
        resp = await self._client.post(url, headers=self._build_headers(), json=payload)
        if resp.status_code != 200:
            logger.error("创建试衣任务失败: status=%s", resp.status_code)
            record_vton_call(status="failed", stage="create", duration_seconds=time.monotonic() - _start)
            return None
        data = resp.json()
        output = data.get("output", {})
        task_id = output.get("task_id")
        if not task_id:
            logger.error("创建试衣任务响应缺 task_id: %s", data)
            record_vton_call(status="failed", stage="create", duration_seconds=time.monotonic() - _start)
            return None
        logger.info("试衣任务已创建: task_id=%s, status=%s", task_id, output.get("task_status"))
        record_vton_call(status="success", stage="create", duration_seconds=time.monotonic() - _start)
        return task_id

    async def _poll_task(self, task_id: str) -> str | None:
        """轮询任务状态，返回结果图片 URL

        千问任务状态：PENDING / PRE-PROCESSING / RUNNING / POST-PROCESSING / SUCCEEDED / FAILED
        """
        url = f"{self.api_url}{QWEN_TASK_QUERY_PATH_PREFIX}{task_id}"
        headers = {
            "Content-Type": "application/json",
            "Authorization": f"Bearer {self.api_key}",
        }

        _start = time.monotonic()
        # 初始等待
        await asyncio.sleep(POLL_INITIAL_DELAY)
        elapsed = POLL_INITIAL_DELAY

        while elapsed < POLL_MAX_DURATION:
            try:
                resp = await self._client.get(url, headers=headers)
                if resp.status_code != 200:
                    logger.warning("查询试衣任务失败（将重试）: status=%s, body=%s",
                                   resp.status_code, resp.text[:200])
                else:
                    data = resp.json()
                    output = data.get("output", {})
                    status = output.get("task_status")
                    if status == "SUCCEEDED":
                        image_url = output.get("image_url")
                        if image_url:
                            logger.info("试衣任务成功: task_id=%s, elapsed=%.1fs",
                                        task_id, elapsed)
                            record_vton_call(status="success", stage="poll", duration_seconds=time.monotonic() - _start)
                            return image_url
                        logger.error("试衣任务 SUCCEEDED 但无 image_url: %s", output)
                        record_vton_call(status="failed", stage="poll", duration_seconds=time.monotonic() - _start)
                        return None
                    elif status in ("FAILED", "UNKNOWN", "CANCELED"):
                        logger.error("试衣任务失败: task_id=%s, status=%s, code=%s, message=%s",
                                     task_id, status, output.get("code"), output.get("message"))
                        record_vton_call(status="failed", stage="poll", duration_seconds=time.monotonic() - _start)
                        return None
                    # PENDING / PRE-PROCESSING / RUNNING / POST-PROCESSING → 继续轮询
            except Exception as e:
                logger.warning("查询试衣任务异常（将重试）: %s", e)

            await asyncio.sleep(POLL_INTERVAL)
            elapsed += POLL_INTERVAL

        logger.error("试衣任务轮询超时（%ds）: task_id=%s", int(POLL_MAX_DURATION), task_id)
        record_vton_call(status="failed", stage="poll", duration_seconds=time.monotonic() - _start)
        return None

    async def _download_image(self, image_url: str) -> bytes | None:
        """下载结果图片"""
        _start = time.monotonic()
        try:
            resp = await self._client.get(image_url)
            if resp.status_code == 200:
                record_vton_call(status="success", stage="download", duration_seconds=time.monotonic() - _start)
                return resp.content
            logger.error("下载试衣结果图片失败: status=%s, url=%s", resp.status_code, image_url[:100])
            record_vton_call(status="failed", stage="download", duration_seconds=time.monotonic() - _start)
            return None
        except Exception as e:
            logger.error("下载试衣结果图片异常: url=%s, error=%s", image_url[:100], e)
            record_vton_call(status="failed", stage="download", duration_seconds=time.monotonic() - _start)
            return None

    async def try_on_with_retry(
        self,
        user_photo: bytes,
        garment_image: bytes,
        max_retries: int = MAX_RETRIES,
    ) -> bytes | None:
        """虚拟试衣（带重试）

        设计文档 §4.3 要求"模型 API 瞬时失败重试 3 次，间隔 2s/4s/8s"。
        由于 try_on 内部把所有异常 try/except 后返回 None，按异常重试的包装器会失效，
        因此本方法按返回值 None 重试。

        Args:
            user_photo: 用户真人照片二进制
            garment_image: 商品图二进制（单件衣物白底图）
            max_retries: 最大重试次数（默认 3）
        Returns:
            换装效果图二进制，全部失败返回 None
        """
        # API 未配置时不重试
        if not self._is_configured():
            return await self.try_on(user_photo, garment_image)

        for attempt in range(1, max_retries + 1):
            result = await self.try_on(user_photo, garment_image)
            if result is not None:
                if attempt > 1:
                    logger.info("虚拟试衣在第 %d 次重试后成功", attempt)
                return result
            if attempt < max_retries:
                delay = RETRY_BACKOFF[min(attempt - 1, len(RETRY_BACKOFF) - 1)]
                logger.warning("虚拟试衣失败，%ds 后第 %d/%d 次重试", delay, attempt, max_retries - 1)
                await asyncio.sleep(delay)
        logger.error("虚拟试衣 %d 次重试全部失败", max_retries)
        return None

    async def try_on_chain(
        self,
        user_photo: bytes,
        garments: list[bytes],
        categories: list[str] | None = None,
        max_retries_per_item: int = 1,
    ) -> bytes | None:
        """链式VTON：依次将多件衣物"穿"到人图上（全身换装）

        基于千问 aitryon-plus 的链式调用实现：
        - 第1次：person=user_photo, top_garment=上衣 → result1（穿上衣）
        - 第2次：person=result1, top_garment=下装 → result2（穿上衣+下装）
        - 第3次：person=result2, top_garment=帽子 → result3（完整搭配）
        - ...直到最后一件

        注：千问 VTON 原生支持 top+bottom 同时穿，但链式接口保持单件调用以向后兼容。
        单件失败不中断，用上一步结果继续（后续衣物仍可尝试）。

        Args:
            user_photo: 用户真人照片
            garments: 衣物白底图列表（按穿戴顺序：上衣→下装→全身套装→帽→包→配饰→鞋）
            categories: 与 garments 一一对应的品类列表（如 ["上衣","下装","鞋"]）。
                        提供时启用智能分流：上衣+下装同时穿、下装塞 bottom_garment_url。
                        未提供时走原链式逻辑（所有件塞 top_garment_url，向后兼容）。
            max_retries_per_item: 每件衣物的重试次数（链式场景默认1次，避免单件卡太久）
        Returns:
            最终换装图二进制；全部失败返回 None
        """
        if self.model.startswith("qwen-image"):
            from shared.model_client.image_edit_vton import edit_outfit
            return await edit_outfit(self._client, self.api_url, self.api_key, self.model,
                                     user_photo, garments, categories or ["服装"] * len(garments))

        if not garments:
            return user_photo

        # 有品类信息时，启用智能分流（上衣+下装同时穿，下装塞 bottom_garment_url）
        if categories and len(categories) == len(garments):
            return await self._try_on_chain_categorized(
                user_photo, garments, categories, max_retries_per_item
            )

        # 无品类信息，保持原逻辑（所有件塞 top_garment_url，向后兼容）
        current_image = user_photo
        success_count = 0
        for idx, garment in enumerate(garments):
            result = await self.try_on_with_retry(
                current_image, garment, max_retries=max_retries_per_item
            )
            if result is None:
                logger.warning("链式VTON第%d件失败，用上一步结果继续", idx + 1)
                # 首件即失败时整体降级 PIL 贴图，避免生成"缺首件"的残缺搭配图
                # （后续件基于原始 user_photo 继续，但调用方无法感知首件缺失，会直接采用残缺结果）
                if idx == 0:
                    logger.error("链式VTON首件即失败，整体降级 PIL 贴图: 件数=%d", len(garments))
                    return None
                # 不中断，用当前 current_image 继续（后续衣物仍可尝试）
                continue
            current_image = result
            success_count += 1
            logger.info("链式VTON第%d件成功: 累计成功%d件", idx + 1, success_count)

        if success_count == 0:
            logger.error("链式VTON全部失败: 件数=%d", len(garments))
            return None
        logger.info("链式VTON完成: 总件数=%d, 成功=%d", len(garments), success_count)
        return current_image

    async def _try_on_chain_categorized(
        self,
        user_photo: bytes,
        garments: list[bytes],
        categories: list[str],
        max_retries_per_item: int = 1,
    ) -> bytes | None:
        """有品类信息的链式VTON：上衣+下装同时穿，其余件链式调用

        千问 aitryon-plus 原生支持 top_garment_url + bottom_garment_url 同时传，
        上衣和下装在同一次调用中协同生成，避免链式调用时"下装被当上衣穿"的错位问题。

        穿戴顺序：
        1. 上衣+下装同时穿（如果都有）→ 一次调用 _try_on_pair
        2. 全身套装 → 链式（塞 top_garment_url，覆盖上衣符合"连衣裙套在上衣外"）
        3. 帽子 → 链式（塞 top_garment_url）
        4. 鞋 → 链式（塞 top_garment_url）

        半身裙归"下装"，正确塞 bottom_garment_url，不再被当上衣处理。
        """
        current_image = user_photo
        success_count = 0

        # 1. 上衣+下装优先同时穿（千问原生支持 top+bottom 协同生成）
        top_idx = next((i for i, c in enumerate(categories) if c == "上衣"), None)
        bottom_idx = next((i for i, c in enumerate(categories) if c == "下装"), None)
        processed: set[int] = set()

        if top_idx is not None and bottom_idx is not None:
            result = await self._try_on_pair_with_retry(
                current_image, garments[top_idx], garments[bottom_idx],
                max_retries=max_retries_per_item,
            )
            if result is not None:
                current_image = result
                success_count += 2
                processed.update([top_idx, bottom_idx])
                logger.info("[链式VTON] 上衣+下装同时穿成功")
            else:
                # 降级：分别穿（上衣先，下装后）
                # 关键修复：下装必须走 _try_on_bottom（bottom_garment_url），
                # 不能复用 try_on_with_retry（会把裤子当上衣穿到上身，导致效果图与单品不一致）
                logger.warning("[链式VTON] 上衣+下装同时穿失败，降级为分别穿")
                r_top = await self.try_on_with_retry(
                    current_image, garments[top_idx], max_retries=max_retries_per_item)
                if r_top is not None:
                    current_image = r_top
                    success_count += 1
                processed.add(top_idx)
                r_bottom = await self._try_on_bottom_with_retry(
                    current_image, garments[bottom_idx], max_retries=max_retries_per_item)
                if r_bottom is not None:
                    current_image = r_bottom
                    success_count += 1
                processed.add(bottom_idx)
        elif top_idx is not None:
            # 只有上衣 → 塞 top_garment_url（原逻辑）
            result = await self.try_on_with_retry(
                current_image, garments[top_idx], max_retries=max_retries_per_item)
            if result is not None:
                current_image = result
                success_count += 1
            processed.add(top_idx)
        elif bottom_idx is not None:
            # 只有下装 → 塞 bottom_garment_url（关键修复：避免下装被当上衣穿）
            result = await self._try_on_bottom_with_retry(
                current_image, garments[bottom_idx], max_retries=max_retries_per_item)
            if result is not None:
                current_image = result
                success_count += 1
            processed.add(bottom_idx)

        # 2. 其余件按顺序链式调用（全身套装/帽子/鞋 → 塞 top_garment_url）
        for idx, garment in enumerate(garments):
            if idx in processed:
                continue
            result = await self.try_on_with_retry(
                current_image, garment, max_retries=max_retries_per_item)
            if result is None:
                logger.warning("[链式VTON] 第%d件(%s)失败，用上一步结果继续",
                               idx + 1, categories[idx])
                if success_count == 0:
                    logger.error("[链式VTON] 首件即失败，整体降级 PIL 贴图")
                    return None
                continue
            current_image = result
            success_count += 1
            logger.info("[链式VTON] 第%d件(%s)成功", idx + 1, categories[idx])

        if success_count == 0:
            logger.error("[链式VTON] 全部失败: 件数=%d", len(garments))
            return None
        logger.info("[链式VTON] 完成: 总件数=%d, 成功=%d", len(garments), success_count)
        return current_image

    async def _try_on_pair(
        self,
        user_photo: bytes,
        top_garment: bytes,
        bottom_garment: bytes,
    ) -> bytes | None:
        """同时穿上衣+下装（千问原生支持 top_garment_url + bottom_garment_url 同时传）

        相比链式分别穿，同一次调用中上衣和下装协同生成，避免覆盖错位。
        """
        if not self._is_configured():
            logger.warning("虚拟试衣 API 未配置，返回 None")
            return None

        _start = time.monotonic()
        try:
            person_url = await self._upload_to_url(user_photo, "person")
            top_url = await self._upload_to_url(top_garment, "top_garment")
            bottom_url = await self._upload_to_url(bottom_garment, "bottom_garment")
            if not person_url or not top_url or not bottom_url:
                record_vton_call(status="failed", stage="try_on_pair",
                                 duration_seconds=time.monotonic() - _start)
                return None

            task_id = await self._create_task(person_url, top_url, bottom_url)
            if task_id is None:
                record_vton_call(status="failed", stage="try_on_pair",
                                 duration_seconds=time.monotonic() - _start)
                return None

            image_url = await self._poll_task(task_id)
            if image_url is None:
                record_vton_call(status="failed", stage="try_on_pair",
                                 duration_seconds=time.monotonic() - _start)
                return None

            result = await self._download_image(image_url)
            if result is not None:
                logger.info("虚拟试衣(上衣+下装)生成成功: task_id=%s, bytes=%d",
                            task_id, len(result))
                record_vton_call(status="success", stage="try_on_pair",
                                 duration_seconds=time.monotonic() - _start)
            else:
                record_vton_call(status="failed", stage="try_on_pair",
                                 duration_seconds=time.monotonic() - _start)
            return result
        except Exception as e:
            logger.error("虚拟试衣(上衣+下装) API 异常: %s", e, exc_info=True)
            record_vton_call(status="failed", stage="try_on_pair",
                             duration_seconds=time.monotonic() - _start)
            return None

    async def _try_on_pair_with_retry(
        self,
        user_photo: bytes,
        top_garment: bytes,
        bottom_garment: bytes,
        max_retries: int = 1,
    ) -> bytes | None:
        """带上衣+下装同时穿的重试"""
        for attempt in range(max_retries + 1):
            result = await self._try_on_pair(user_photo, top_garment, bottom_garment)
            if result is not None:
                return result
            if attempt < max_retries:
                delay = RETRY_BACKOFF[min(attempt, len(RETRY_BACKOFF) - 1)]
                logger.warning("虚拟试衣(上衣+下装)失败，%ds 后第 %d 次重试",
                               delay, attempt + 1)
                await asyncio.sleep(delay)
        logger.error("虚拟试衣(上衣+下装) %d 次重试全部失败", max_retries)
        return None

    async def _try_on_bottom(
        self,
        user_photo: bytes,
        bottom_garment: bytes,
    ) -> bytes | None:
        """只穿下装（bottom_garment_url）

        关键修复：下装必须塞 bottom_garment_url，不能塞 top_garment_url，
        否则千问 API 会把裤子/裙子当上衣穿到上身，导致效果图与单品不一致。
        """
        if not self._is_configured():
            logger.warning("虚拟试衣 API 未配置，返回 None")
            return None

        _start = time.monotonic()
        try:
            person_url = await self._upload_to_url(user_photo, "person")
            bottom_url = await self._upload_to_url(bottom_garment, "bottom_garment")
            if not person_url or not bottom_url:
                record_vton_call(status="failed", stage="try_on_bottom",
                                 duration_seconds=time.monotonic() - _start)
                return None

            # top_garment_url=None, bottom_garment_url=bottom_url
            task_id = await self._create_task(person_url, None, bottom_url)
            if task_id is None:
                record_vton_call(status="failed", stage="try_on_bottom",
                                 duration_seconds=time.monotonic() - _start)
                return None

            image_url = await self._poll_task(task_id)
            if image_url is None:
                record_vton_call(status="failed", stage="try_on_bottom",
                                 duration_seconds=time.monotonic() - _start)
                return None

            result = await self._download_image(image_url)
            if result is not None:
                logger.info("虚拟试衣(下装)生成成功: task_id=%s, bytes=%d",
                            task_id, len(result))
                record_vton_call(status="success", stage="try_on_bottom",
                                 duration_seconds=time.monotonic() - _start)
            else:
                record_vton_call(status="failed", stage="try_on_bottom",
                                 duration_seconds=time.monotonic() - _start)
            return result
        except Exception as e:
            logger.error("虚拟试衣(下装) API 异常: %s", e, exc_info=True)
            record_vton_call(status="failed", stage="try_on_bottom",
                             duration_seconds=time.monotonic() - _start)
            return None

    async def _try_on_bottom_with_retry(
        self,
        user_photo: bytes,
        bottom_garment: bytes,
        max_retries: int = 1,
    ) -> bytes | None:
        """带只穿下装的重试"""
        for attempt in range(max_retries + 1):
            result = await self._try_on_bottom(user_photo, bottom_garment)
            if result is not None:
                return result
            if attempt < max_retries:
                delay = RETRY_BACKOFF[min(attempt, len(RETRY_BACKOFF) - 1)]
                logger.warning("虚拟试衣(下装)失败，%ds 后第 %d 次重试",
                               delay, attempt + 1)
                await asyncio.sleep(delay)
        logger.error("虚拟试衣(下装) %d 次重试全部失败", max_retries)
        return None

    async def try_on_chain_with_intermediates(
        self,
        user_photo: bytes,
        garments: list[bytes],
        categories: list[str] | None = None,
        max_retries_per_item: int = 1,
    ) -> list[tuple[bytes, int]]:
        """链式VTON并返回所有中间结果（AI 模特专用）

        基于 千问 aitryon-plus 实现，与 try_on_chain 相同的链式调用逻辑，
        但返回所有中间结果供 AI 模特场景输出给商家查看。

        返回值携带每件成功件在 garments 中的原始下标，
        调用方据此与商品列表对齐品类标注，禁止用 item_categories[:len(intermediate_images)]
        从头部截取（中间件失败跳过时会导致品类标签与图片错位）。

        与 try_on_chain 的区别：返回 list[tuple[bytes, int]] 而非 bytes | None
        - 每个元组 = (成功穿上后的图, 该图对应的原始 garment 下标)
        - 返回下标用于调用方与商品列表对齐品类标注，避免中间件失败导致错位
        - list[-1][0] = 最终合成图
        - 全部失败返回空 list（调用方降级 PIL 贴图或返回错误）
        - 单件失败不中断，用上一步结果继续

        设计文档 §1.7：AI 模特路径专用，每件商品穿上后的中间图都输出给商家查看。
        随心搭路径不需要中间图，仍用 try_on_chain。

        Args:
            user_photo: 模特图二进制（来自三级模特图池）
            garments: 衣物白底图列表（按链式顺序：全身套装→上衣→下装→帽子）
            categories: 与 garments 一一对应的品类列表（如 ["上衣","下装","帽子"]）。
                        提供时下装走 bottom_garment_url（避免裤子被当上衣穿），
                        未提供时所有件塞 top_garment_url（向后兼容）。
            max_retries_per_item: 每件衣物的重试次数（链式场景默认1次）
        Returns:
            (image, original_idx) 列表（按成功顺序）；全部失败返回空 list
        """
        if not garments:
            return []

        current_image = user_photo
        intermediate_results: list[tuple[bytes, int]] = []
        for idx, garment in enumerate(garments):
            # 下装必须走 bottom_garment_url，否则 aitryon-plus 会把裤子当上衣穿到上身
            is_bottom = bool(categories) and idx < len(categories) and categories[idx] == "下装"
            if is_bottom:
                result = await self._try_on_bottom_with_retry(
                    current_image, garment, max_retries=max_retries_per_item
                )
            else:
                result = await self.try_on_with_retry(
                    current_image, garment, max_retries=max_retries_per_item
                )
            if result is None:
                logger.warning("链式VTON(中间图)第%d件失败，跳过（用上一步结果继续）",
                               idx + 1)
                continue
            current_image = result
            # 保留原始 idx（garments 中的下标），调用方按下标对齐品类，
            # 避免中间件失败 continue 后用 item_categories[:len(...)] 截取导致错位
            intermediate_results.append((result, idx))
            logger.info("链式VTON(中间图)第%d件成功: 累计输出%d张",
                        idx + 1, len(intermediate_results))

        if not intermediate_results:
            logger.error("链式VTON(中间图)全部失败: 件数=%d", len(garments))
        else:
            logger.info("链式VTON(中间图)完成: 总件数=%d, 成功=%d, 输出图数=%d",
                        len(garments), len(intermediate_results), len(intermediate_results))
        return intermediate_results

    async def close(self):
        await self._client.aclose()


# ============================================================================
# 默认类型别名（运行时使用千问实现）
# ============================================================================

# VtonClient 默认指向千问 QwenVtonClient
VtonClient = QwenVtonClient
