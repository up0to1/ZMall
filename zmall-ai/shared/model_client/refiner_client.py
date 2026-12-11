"""
虚拟试衣后精修模型客户端（千问 aitryon-refiner）

对 AI 试衣生成的效果图进行二次生成，输出还原度更高的精修试衣效果图

业务场景（用户要求）：
- VTON 生成虚拟换装后，用户可能对整体生成效果不喜欢，但是喜欢那一套衣服单品
- 此时触发精修：用 VTON 生成图作为 coarse_image，配合原 person_image + 服饰图，
  生成还原度更高的精修图

API 关键约束（来自千问文档）：
- 调用本精修 API 前，VTON 必须设置 resolution=-1 + restore_face=true（VtonClient 已配置）
- 输入 URL（不接受 Base64），需先上传 OSS
- 输入字段：
  - top_garment_url: 上装/连衣裙/全身套装 URL（必填）
  - bottom_garment_url: 下装 URL（可选）
  - person_image_url: 模特人物图 URL（必填）
  - coarse_image_url: VTON 结果图 URL（必填）
- parameters.gender: woman | man（必填）

异步任务模式（与 VtonClient 一致）：
1. POST /services/aigc/image2image/image-synthesis/ 创建任务（注意末尾斜杠）
2. GET  /tasks/{task_id} 轮询任务状态
3. SUCCEEDED 后下载 output.image_url
"""
import asyncio
import logging

import httpx

from shared.model_client.vton_client import (
    POLL_INITIAL_DELAY,
    POLL_INTERVAL,
    POLL_MAX_DURATION,
    HTTP_TIMEOUT,
    QWEN_TASK_QUERY_PATH_PREFIX,
)

logger = logging.getLogger(__name__)

# 千问精修 API 路径（注意末尾斜杠，与 VTON 不同）
QWEN_REFINER_CREATE_PATH = "/services/aigc/image2image/image-synthesis/"


class QwenRefinerClient:
    """虚拟试衣后精修客户端（千问 aitryon-refiner）

    对 VTON 生成图做二次精修，提升还原度。设计文档 §3.19：用户反馈不喜欢整体效果时触发。

    调用约束：
    - VTON 调用必须 resolution=-1 + restore_face=true（VtonClient 已默认配置）
    - gender 必填（由调用方传入，根据模特图性别选择）
    - top_garment_url 必填，bottom_garment_url 可选
    """

    def __init__(
        self,
        api_url: str = "",
        api_key: str = "",
        model: str = "aitryon-refiner",
        oss_uploader=None,
        timeout: int = HTTP_TIMEOUT,
    ):
        """
        Args:
            api_url: 千问 DashScope base URL
            api_key: 千问 API Key（复用 llm_api_key）
            model: 精修模型名（默认 aitryon-refiner）
            oss_uploader: OssUploader 实例（bytes → URL）
            timeout: HTTP 单次请求超时秒数
        """
        self.api_url = api_url.rstrip("/")
        self.api_key = api_key
        self.model = model
        self.oss_uploader = oss_uploader
        self.timeout = timeout
        self._client = httpx.AsyncClient(timeout=timeout, trust_env=False)

    def _is_configured(self) -> bool:
        return bool(self.api_url and self.api_key and self.oss_uploader is not None)

    def _build_headers(self) -> dict[str, str]:
        return {
            "Content-Type": "application/json",
            "Authorization": f"Bearer {self.api_key}",
            "X-DashScope-Async": "enable",
            "X-DashScope-OssResourceResolve": "enable",
        }

    async def _upload_to_url(self, image_bytes: bytes, tag: str = "refiner") -> str | None:
        """上传图片获得公网 URL（OSS 未配置时降级用百炼临时存储）"""
        if tag in ('person', 'coarse'):
            from shared.model_client.image_edit_vton import image_data_url
            return image_data_url(image_bytes)

        # 1. 优先走 OSS
        if self.oss_uploader is not None:
            try:
                url = await asyncio.to_thread(
                    self.oss_uploader.upload_image,
                    image_bytes,
                    "refiner",
                    "png",
                )
                if url and url.startswith(("http://", "https://")):
                    return url
            except Exception as e:
                logger.warning("OSS 上传异常，降级用百炼临时存储: tag=%s, error=%s", tag, e)

        # 2. 百炼临时存储
        if not hasattr(self, "_ds_uploader") or self._ds_uploader is None:
            from shared.model_client.dashscope_uploader import DashScopeUploader
            self._ds_uploader = DashScopeUploader(self.api_key) if self.api_key else None
        if self._ds_uploader is not None:
            return await self._ds_uploader.upload_image(image_bytes, self.model, "png")

        logger.warning("无可用上传方式（OSS + 百炼均未配置）: tag=%s", tag)
        return None

    async def refine(
        self,
        person_image: bytes,
        coarse_image: bytes,
        top_garment_image: bytes | None = None,
        bottom_garment_image: bytes | None = None,
        gender: str = "woman",
    ) -> bytes | None:
        """虚拟试衣后精修（单次调用，含异步任务轮询）

        Args:
            person_image: 原始模特人物图（与 VTON 输入同一张）
            coarse_image: VTON 生成图（作为精修的参考粗图）
            top_garment_image: 上装/连衣裙/全身套装图（与 VTON 输入一致）
            bottom_garment_image: 下装图（可选，与 VTON 输入一致）
            gender: 模特性别（woman | man，必填）
        Returns:
            精修后的换装效果图二进制，失败返回 None
        """
        if not self._is_configured():
            logger.warning(
                "VTON 精修 API 未配置（需 qwen_api_url + llm_api_key + OssUploader），返回 None"
            )
            return None

        if gender not in ("woman", "man"):
            logger.warning("VTON 精修 gender 参数非法（%s），默认用 woman", gender)
            gender = "woman"

        if not top_garment_image:
            logger.error("VTON 精修 top_garment_image 必填（千问 aitryon-refiner API 要求 top_garment_url 必填）")
            return None

        try:
            # 1. 上传图片到 OSS
            person_url = await self._upload_to_url(person_image, "person")
            coarse_url = await self._upload_to_url(coarse_image, "coarse")
            if not person_url or not coarse_url:
                return None
            top_url = None
            bottom_url = None
            if top_garment_image:
                top_url = await self._upload_to_url(top_garment_image, "top_garment")
                if not top_url:
                    return None
            if bottom_garment_image:
                bottom_url = await self._upload_to_url(bottom_garment_image, "bottom_garment")
                if not bottom_url:
                    return None

            # 2. 创建精修任务
            task_id = await self._create_task(
                person_url=person_url,
                coarse_url=coarse_url,
                top_garment_url=top_url,
                bottom_garment_url=bottom_url,
                gender=gender,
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
                logger.info("VTON 精修成功: task_id=%s, bytes=%d", task_id, len(result))
            return result
        except Exception as e:
            logger.error("VTON 精修 API 异常: %s", e, exc_info=True)
            return None

    async def _create_task(
        self,
        person_url: str,
        coarse_url: str,
        top_garment_url: str | None,
        bottom_garment_url: str | None,
        gender: str,
    ) -> str | None:
        """创建精修任务，返回 task_id

        千问 aitryon-refiner 请求 Body：
        - model: aitryon-refiner
        - input.top_garment_url: 上装/连衣裙 URL（必填）
        - input.bottom_garment_url: 下装 URL（可选）
        - input.person_image_url: 模特人物图 URL（必填）
        - input.coarse_image_url: VTON 结果图 URL（必填）
        - parameters.gender: woman | man（必填）
        """
        url = f"{self.api_url}{QWEN_REFINER_CREATE_PATH}"
        input_data: dict[str, str] = {
            "person_image_url": person_url,
            "coarse_image_url": coarse_url,
        }
        if top_garment_url:
            input_data["top_garment_url"] = top_garment_url
        if bottom_garment_url:
            input_data["bottom_garment_url"] = bottom_garment_url

        payload = {
            "model": self.model,
            "input": input_data,
            "parameters": {"gender": gender},
        }
        resp = await self._client.post(url, headers=self._build_headers(), json=payload)
        if resp.status_code != 200:
            logger.error("创建精修任务失败: status=%s", resp.status_code)
            return None
        data = resp.json()
        output = data.get("output", {})
        task_id = output.get("task_id")
        if not task_id:
            logger.error("创建精修任务响应缺 task_id: %s", data)
            return None
        logger.info("精修任务已创建: task_id=%s, status=%s", task_id, output.get("task_status"))
        return task_id

    async def _poll_task(self, task_id: str) -> str | None:
        """轮询任务状态，返回结果图片 URL（复用 VtonClient 的轮询逻辑）"""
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
                    logger.warning("查询精修任务失败（将重试）: status=%s, body=%s",
                                   resp.status_code, resp.text[:200])
                else:
                    data = resp.json()
                    output = data.get("output", {})
                    status = output.get("task_status")
                    if status == "SUCCEEDED":
                        image_url = output.get("image_url")
                        if image_url:
                            logger.info("精修任务成功: task_id=%s, elapsed=%.1fs",
                                        task_id, elapsed)
                            return image_url
                        logger.error("精修任务 SUCCEEDED 但无 image_url: %s", output)
                        return None
                    elif status in ("FAILED", "UNKNOWN", "CANCELED", "SUSPENDED"):
                        logger.error("精修任务失败: task_id=%s, status=%s, code=%s, message=%s",
                                     task_id, status, output.get("code"), output.get("message"))
                        return None
            except Exception as e:
                logger.warning("查询精修任务异常（将重试）: %s", e)

            await asyncio.sleep(POLL_INTERVAL)
            elapsed += POLL_INTERVAL

        logger.error("精修任务轮询超时（%ds）: task_id=%s", int(POLL_MAX_DURATION), task_id)
        return None

    async def _download_image(self, image_url: str) -> bytes | None:
        try:
            resp = await self._client.get(image_url)
            if resp.status_code == 200:
                return resp.content
            logger.error("下载精修结果图片失败: status=%s, url=%s", resp.status_code, image_url[:100])
            return None
        except Exception as e:
            logger.error("下载精修结果图片异常: url=%s, error=%s", image_url[:100], e)
            return None

    async def close(self):
        await self._client.aclose()


# 默认类型别名
RefinerClient = QwenRefinerClient
