"""
图像生成客户端

千问 wan2.7-image
- GenClient（默认）：千问 wan2.7-image 实现（QwenGenClient）

千问 wan2.7-image 关键差异：
- 输入接受 URL（不接受 Base64），需先将 bytes 上传 OSS 获得 URL
- API 路径：POST /services/aigc/multimodal-generation/generation
- 异步模式 Header：X-DashScope-Async: enable
- 鉴权：单一 Bearer Token（复用 llm_api_key）
- 任务查询：GET /tasks/{task_id}
- 结果字段：output.choices[0].message.content[0].image（URL，24h 有效）

业务用途：
1. AI 模特功能后处理图生图（edit_image）：导演评估不通过时，对 VTON 输出图做
   精准细节修改（补光/调色/换妆面），保持主体特征不变
2. 人物姿势微调（edit_image）：基于 VTON 基准图生成 N 个姿势变体
3. 文生图兜底（generate_text_only_model_image）：系统模特图池为空时，
   用 prompt 生成模特白底全身照（ai-outfit 场景 A 兜底）

注意：本客户端不使用 wan2.7-image-pro（按用户要求）
"""
import asyncio
import logging

import httpx

from shared.model_client.dashscope_uploader import DashScopeUploader
from shared.model_client.vton_client import (
    POLL_INITIAL_DELAY,
    POLL_INTERVAL,
    POLL_MAX_DURATION,
    HTTP_TIMEOUT,
    QWEN_TASK_QUERY_PATH_PREFIX,
)

logger = logging.getLogger(__name__)


# ============================================================================
# 千问 wan2.7-image 实现（默认）
# ============================================================================

# 千问万相 API 路径（多模态图像生成）
QWEN_WAN_CREATE_PATH = "/services/aigc/multimodal-generation/generation"


class QwenGenClient:
    """图像生成客户端（千问 wan2.7-image）

    基于千问万相 2.7 图像编辑模型实现：
    - 图生图（edit_image）：source_image + prompt → 修改后的图
    - 文生图（generate_text_only_model_image）：prompt → 模特白底图

    由于接口契约要求 bytes 输入，
    内部通过 OssUploader 把 bytes 转 URL，调用方无感知。
    """

    def __init__(
        self,
        api_url: str = "",
        api_key: str = "",
        model: str = "wan2.7-image",
        oss_uploader=None,
        timeout: int = 120,
    ):
        """
        Args:
            api_url: 千问 DashScope base URL
            api_key: 千问 API Key（复用 llm_api_key）
            model: 万相模型名（wan2.7-image，不使用 pro 版本）
            oss_uploader: OssUploader 实例（bytes → URL），None 时图生图降级返回 None
            timeout: HTTP 单次请求超时秒数（同步模式需要较长等待，默认 120s）
        """
        self.api_url = api_url.rstrip("/")
        self.api_key = api_key
        self.model = model
        self.oss_uploader = oss_uploader
        self.timeout = timeout
        self._client = httpx.AsyncClient(timeout=timeout, trust_env=False)

    def _is_configured(self) -> bool:
        """是否配置了千问 API（api_url + api_key）"""
        return bool(self.api_url and self.api_key)

    def _build_headers(self) -> dict[str, str]:
        # 同步模式：不加 X-DashScope-Async 头
        # 部分 API Key 不支持异步调用（403 AccessDenied: does not support asynchronous calls）
        # X-DashScope-OssResourceResolve: enable — 解析百炼临时存储 oss:// URL
        return {
            "Content-Type": "application/json",
            "Authorization": f"Bearer {self.api_key}",
            "X-DashScope-OssResourceResolve": "enable",
        }

    async def _upload_to_url(self, image_bytes: bytes, tag: str = "gen") -> str | None:
        """上传图片获得公网可访问的 URL

        优先走 OssUploader；OSS 未配置时降级用百炼临时存储。
        """
        if tag in ('person_wear', 'source'):
            from shared.model_client.image_edit_vton import image_data_url
            return image_data_url(image_bytes)

        # 1. 优先走 OSS
        if self.oss_uploader is not None:
            try:
                url = await asyncio.to_thread(
                    self.oss_uploader.upload_image,
                    image_bytes,
                    "gen",
                    "png",
                )
                if url and url.startswith(("http://", "https://")):
                    return url
            except Exception as e:
                logger.warning("OSS 上传异常，降级用百炼临时存储: tag=%s, error=%s", tag, e)

        # 2. 百炼临时存储
        if not hasattr(self, "_ds_uploader") or self._ds_uploader is None:
            self._ds_uploader = DashScopeUploader(self.api_key) if self.api_key else None
        if self._ds_uploader is not None:
            return await self._ds_uploader.upload_image(image_bytes, self.model, "png")

        logger.warning("无可用上传方式（OSS + 百炼均未配置）: tag=%s", tag)
        return None

    async def edit_image(
        self,
        source_image: bytes,
        prompt: str,
        aspect_ratio: str = "3:4",
    ) -> bytes | None:
        """图生图（单次调用，含异步任务轮询）

        基于千问 wan2.7-image 实现：
        1. 上传 source_image 到 OSS 获得 URL
        2. 构造多模态消息：[{text: prompt}, {image: source_url}]
        3. POST 创建任务 → task_id
        4. GET 轮询任务状态 → image_url
        5. 下载结果图 bytes

        Args:
            source_image: 源图二进制（VTON 输出的最终图）
            prompt: 修改指令（如 "soft warm lighting from left, cinematic tone"）
            aspect_ratio: 画面比例（保留接口兼容，wan2.7 用 size 参数控制）
        Returns:
            修改后的图二进制，失败返回 None
        """
        if not self._is_configured():
            logger.warning(
                "图生图 API 未配置（需 qwen_api_url + llm_api_key），返回 None"
            )
            return None

        try:
            # 1. 上传源图
            source_url = await self._upload_to_url(source_image, "source")
            if source_url is None:
                return None

            # 2. 创建图生图任务
            task_id = await self._create_task(
                prompt=prompt,
                image_urls=[source_url],
            )
            if task_id is None:
                return None

            # 3. 轮询任务状态
            image_url = await self._poll_task(task_id)
            if image_url is None:
                return None

            # 4. 下载结果图
            result = await self._download_image(image_url)
            if result is not None:
                logger.info("图生图成功: task_id=%s, bytes=%d", task_id, len(result))
            return result
        except Exception as e:
            logger.error("图生图 API 异常: %s", e, exc_info=True)
            return None

    async def generate_text_only_model_image(self, prompt: str) -> bytes | None:
        """文生图（仅 prompt，无参考图，用于模特图兜底）

        基于千问 wan2.7-image 实现：
        1. 构造多模态消息：[{text: prompt}]（无 image）
        2. POST 创建任务 → task_id
        3. GET 轮询任务状态 → image_url
        4. 下载结果图 bytes

        Args:
            prompt: 文生图 prompt（如 "专业时尚模特，全身照，简约背景"）
        Returns:
            生成的模特图二进制，失败返回 None
        """
        if not self._is_configured():
            logger.warning(
                "文生图 API 未配置（需 qwen_api_url + llm_api_key），返回 None"
            )
            return None

        try:
            # 1. 创建文生图任务（无 image）
            task_id = await self._create_task(
                prompt=prompt,
                image_urls=[],
            )
            if task_id is None:
                return None

            # 2. 轮询任务状态
            image_url = await self._poll_task(task_id)
            if image_url is None:
                return None

            # 3. 下载结果图
            result = await self._download_image(image_url)
            if result is not None:
                logger.info("文生图成功: task_id=%s, bytes=%d", task_id, len(result))
            return result
        except Exception as e:
            logger.error("文生图 API 异常: %s", e, exc_info=True)
            return None

    async def wear_accessory(
        self,
        person_image: bytes,
        accessory_image: bytes,
        category: str,
    ) -> bytes | None:
        """虚拟穿戴配饰/包/鞋类（千问 wan2.7-image）

        VTON（aitryon-plus）不支持配饰/包/鞋类的虚拟穿戴，用 wan2.7-image 图生图实现：
        1. 上传 person_image + accessory_image 到 OSS 获得 URL
        2. 构造多模态消息：[prompt, person_image, accessory_image]
        3. POST 创建任务 → 轮询 → 下载结果

        prompt 约束（2026-08-06 强化）：
        - 保持人物面部/姿态/服装/背景完全不变（防止 AI 生图切换人物或场景）
        - 精确还原第二张图单品的款式、颜色、版型、图案等细节

        Args:
            person_image: VTON 输出的人物图（已穿上服装）
            accessory_image: 配饰/包/鞋 的商品白底图
            category: 品类（"鞋" | "包" | "配饰"），用于生成精准 prompt
        Returns:
            穿戴单品后的人物图二进制，失败返回 None（调用方降级用原 VTON 图）
        """
        if not self._is_configured():
            logger.warning("虚拟穿戴 API 未配置（需 qwen_api_url + llm_api_key），返回 None")
            return None
        if self.oss_uploader is None:
            logger.warning("OssUploader 未注入，无法上传配饰穿戴图片")
            return None

        # 按品类构造中文 prompt（保持人物/背景不变 + 精确还原单品细节）
        if category == "鞋":
            prompt = (
                "请为第一张图中的人物穿上第二张图所示的鞋子，"
                "保持人物面部、服装、姿态、背景完全不变，"
                "鞋子的款式、颜色、材质需与第二张图完全一致"
            )
        elif category == "包":
            prompt = (
                "请为第一张图中的人物搭配第二张图所示的包，"
                "手提或单肩背着，保持人物面部、服装、姿态、背景不变，"
                "包的款式、颜色、图案需与第二张图完全一致"
            )
        elif category == "帽子":
            prompt = (
                "请为第一张图中的人物戴上第二张图所示的帽子，"
                "戴在头部，保持人物面部、服装、姿态、背景不变，"
                "帽子的款式、颜色、图案需与第二张图完全一致"
            )
        else:  # 配饰
            prompt = (
                "请为第一张图中的人物佩戴第二张图所示的配饰，"
                "保持人物面部、服装、姿态、背景不变，"
                "配饰的款式、颜色、材质需与第二张图完全一致"
            )

        try:
            # 1. 上传人物图 + 配饰图
            person_url = await self._upload_to_url(person_image, "person_wear")
            accessory_url = await self._upload_to_url(accessory_image, "accessory")
            if person_url is None or accessory_url is None:
                return None

            # 2. 创建图生图任务（两张参考图）
            task_id = await self._create_task(
                prompt=prompt,
                image_urls=[person_url, accessory_url],
            )
            if task_id is None:
                return None

            # 3. 轮询任务状态
            image_url = await self._poll_task(task_id)
            if image_url is None:
                return None

            # 4. 下载结果图
            result = await self._download_image(image_url)
            if result is not None:
                logger.info("虚拟穿戴配饰成功: category=%s, bytes=%d", category, len(result))
            return result
        except Exception as e:
            logger.error("虚拟穿戴配饰 API 异常: category=%s, error=%s", category, e, exc_info=True)
            return None

    async def _create_task(
        self,
        prompt: str,
        image_urls: list[str],
    ) -> str | None:
        """创建万相图像生成任务，返回 task_id

        千问 wan2.7-image 请求 Body：
        - model: wan2.7-image
        - input.messages: [{role: "user", content: [{text}, {image}...]}]
        - parameters.size: "2K"（清晰度足够，4K 成本高且慢）
        - parameters.n: 1
        - parameters.watermark: false
        """
        url = f"{self.api_url}{QWEN_WAN_CREATE_PATH}"
        # 构造多模态消息内容
        content: list[dict[str, str]] = [{"text": prompt}]
        for img_url in image_urls:
            content.append({"image": img_url})

        payload = {
            "model": self.model,
            "input": {
                "messages": [
                    {"role": "user", "content": content}
                ]
            },
            "parameters": {
                "size": "2K",
                "n": 1,
                "watermark": False,
            },
        }
        resp = await self._client.post(url, headers=self._build_headers(), json=payload)
        if resp.status_code != 200:
            logger.error("创建图生图任务失败: status=%s", resp.status_code)
            return None
        data = resp.json()
        output = data.get("output", {})
        task_id = output.get("task_id")
        if not task_id:
            # 同步模式可能直接返回结果（无 task_id）
            choices = output.get("choices") or []
            if choices:
                contents = choices[0].get("message", {}).get("content", [])
                for c in contents:
                    if c.get("image"):
                        logger.info("图生图同步模式直接返回结果")
                        # 返回一个特殊标记，让调用方知道是同步结果
                        return f"SYNC:{c['image']}"
            logger.error("创建图生图任务响应缺 task_id: %s", data)
            return None
        logger.info("图生图任务已创建: task_id=%s, status=%s", task_id, output.get("task_status"))
        return task_id

    async def _poll_task(self, task_id: str) -> str | None:
        """轮询任务状态，返回结果图片 URL

        支持 SYNC: 前缀（同步模式直接返回的图片 URL，跳过轮询）
        """
        # 同步模式直接返回 URL
        if task_id.startswith("SYNC:"):
            return task_id[5:]

        url = f"{self.api_url}{QWEN_TASK_QUERY_PATH_PREFIX}{task_id}"
        headers = {
            "Content-Type": "application/json",
            "Authorization": f"Bearer {self.api_key}",
        }

        await asyncio.sleep(POLL_INITIAL_DELAY)
        elapsed = POLL_INITIAL_DELAY

        while elapsed < POLL_MAX_DURATION:
            try:
                resp = await self._client.get(url, headers=headers)
                if resp.status_code != 200:
                    logger.warning("查询图生图任务失败（将重试）: status=%s, body=%s",
                                   resp.status_code, resp.text[:200])
                else:
                    data = resp.json()
                    output = data.get("output", {})
                    status = output.get("task_status")
                    if status == "SUCCEEDED":
                        # wan2.7 结果在 output.choices[0].message.content[0].image
                        choices = output.get("choices") or []
                        if choices:
                            contents = choices[0].get("message", {}).get("content", [])
                            for c in contents:
                                if c.get("image"):
                                    logger.info("图生图任务成功: task_id=%s, elapsed=%.1fs",
                                                task_id, elapsed)
                                    return c["image"]
                        logger.error("图生图任务 SUCCEEDED 但无 image: %s", output)
                        return None
                    elif status in ("FAILED", "UNKNOWN", "CANCELED"):
                        logger.error("图生图任务失败: task_id=%s, status=%s, code=%s, message=%s",
                                     task_id, status, output.get("code"), output.get("message"))
                        return None
            except Exception as e:
                logger.warning("查询图生图任务异常（将重试）: %s", e)

            await asyncio.sleep(POLL_INTERVAL)
            elapsed += POLL_INTERVAL

        logger.error("图生图任务轮询超时（%ds）: task_id=%s", int(POLL_MAX_DURATION), task_id)
        return None

    async def _download_image(self, image_url: str) -> bytes | None:
        try:
            resp = await self._client.get(image_url)
            if resp.status_code == 200:
                return resp.content
            logger.error("下载图生图结果失败: status=%s, url=%s", resp.status_code, image_url[:100])
            return None
        except Exception as e:
            logger.error("下载图生图结果异常: url=%s, error=%s", image_url[:100], e)
            return None

    async def close(self):
        await self._client.aclose()


# ============================================================================
# 默认类型别名（运行时使用千问实现）
# ============================================================================

# GenClient 默认指向千问 QwenGenClient
GenClient = QwenGenClient
