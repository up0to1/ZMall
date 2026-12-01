"""
阿里云百炼临时存储上传

百炼平台提供免费临时存储空间（48小时有效），可将本地文件上传获得 oss:// URL，
用于调用千问 VTON / wan2.7-image 等需要公网 URL 的模型 API。

API 文档：https://help.aliyun.com/zh/model-studio/get-temporary-file-url

流程：
1. GET /api/v1/uploads?action=getPolicy&model=xxx 获取上传凭证
2. POST <upload_host>（multipart/form-data）上传文件到 OSS
3. 获得 oss:// URL，调用模型时加 header X-DashScope-OssResourceResolve: enable
"""
import logging
import uuid

import httpx

logger = logging.getLogger(__name__)

DASHSCOPE_UPLOAD_API = "https://dashscope.aliyuncs.com/api/v1/uploads"


class DashScopeUploader:
    """百炼临时存储文件上传器

    将图片 bytes 上传到百炼免费临时存储空间，获得 oss:// URL（48h 有效）。
    用于 VTON/wan2.7-image 等需要公网 URL 的模型调用，替代自建 OSS。

    注意：
    - 文件与模型绑定：上传时指定的 model 必须与后续调用的模型一致
    - 限流 100 QPS，不适合生产环境高并发
    - URL 有效期 48 小时
    """

    def __init__(self, api_key: str):
        """
        Args:
            api_key: 百炼 API Key（复用 llm_api_key）
        """
        self.api_key = api_key
        self._client = httpx.AsyncClient(timeout=30.0, trust_env=False)

    async def upload_image(self, image_bytes: bytes, model: str, file_ext: str = "png") -> str | None:
        """上传图片到百炼临时存储，返回 oss:// URL

        Args:
            image_bytes: 图片二进制数据
            model: 绑定的模型名（如 aitryon-plus / wan2.7-image）
            file_ext: 文件扩展名
        Returns:
            oss:// URL 或 None（失败）
        """
        if not self.api_key:
            logger.warning("百炼 API Key 未配置，无法上传文件")
            return None

        try:
            # 1. 获取上传凭证
            policy = await self._get_upload_policy(model)
            if policy is None:
                return None

            # 2. 上传文件到 OSS
            file_name = f"{uuid.uuid4().hex}.{file_ext}"
            key = f"{policy['upload_dir']}/{file_name}"
            oss_url = await self._upload_to_oss(policy, key, file_name, image_bytes)
            if oss_url is None:
                return None

            logger.info("百炼临时存储上传成功: model=%s, url=%s", model, oss_url[:100])
            return oss_url
        except Exception as e:
            logger.error("百炼临时存储上传异常: model=%s, error=%s", model, e)
            return None

    async def _get_upload_policy(self, model: str) -> dict | None:
        """获取文件上传凭证"""
        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
        }
        params = {"action": "getPolicy", "model": model}
        try:
            resp = await self._client.get(DASHSCOPE_UPLOAD_API, headers=headers, params=params)
            if resp.status_code != 200:
                logger.error("获取百炼上传凭证失败: status=%s, body=%s",
                             resp.status_code, resp.text[:200])
                return None
            data = resp.json().get("data")
            if not data:
                logger.error("百炼上传凭证响应缺 data: %s", resp.text[:200])
                return None
            return data
        except Exception as e:
            logger.error("获取百炼上传凭证异常: %s", e)
            return None

    async def _upload_to_oss(
        self, policy: dict, key: str, file_name: str, file_data: bytes
    ) -> str | None:
        """上传文件到百炼 OSS 临时存储"""
        upload_host = policy["upload_host"]
        files = {
            "OSSAccessKeyId": (None, policy["oss_access_key_id"]),
            "Signature": (None, policy["signature"]),
            "policy": (None, policy["policy"]),
            "x-oss-object-acl": (None, policy["x_oss_object_acl"]),
            "x-oss-forbid-overwrite": (None, policy["x_oss_forbid_overwrite"]),
            "key": (None, key),
            "success_action_status": (None, "200"),
            "file": (file_name, file_data),
        }
        try:
            resp = await self._client.post(upload_host, files=files)
            if resp.status_code != 200:
                logger.error("百炼 OSS 上传失败: status=%s, body=%s",
                             resp.status_code, resp.text[:200])
                return None
            return f"oss://{key}"
        except Exception as e:
            logger.error("百炼 OSS 上传异常: %s", e)
            return None

    async def close(self):
        await self._client.aclose()
