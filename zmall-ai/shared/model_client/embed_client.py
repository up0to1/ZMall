"""
文本向量编码客户端（通义 text-embedding-v4）

将文本编码为向量，用于 Qdrant 向量检索。

text-embedding-v4 特性：
- 纯文本向量模型（基于 Qwen3 训练），不支持图像
- OpenAI 兼容接口：https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings
- 支持 64~2048 维用户自定义向量维度（默认 1024，与 Qdrant collection 对齐）
- 价格：0.25 元/百万 tokens
- 国内访问，无需代理

申请：https://help.aliyun.com/zh/model-studio/get-api-key
API Key 复用 LLM_API_KEY（同一阿里百炼账号）

  现切换为纯文本向量模型，商品入库时用"名称+描述+颜色+风格+季节"拼接文本编码，
  查询时用用户文本编码。丧失以图搜图能力，但成本更低且国内访问稳定。
"""
import asyncio
import logging

import httpx

logger = logging.getLogger(__name__)

# text-embedding-v4 默认配置
DEFAULT_API_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings"
MODEL_NAME = "text-embedding-v4"

# 429 限流重试配置
MAX_RETRIES = 5
RETRY_BASE_DELAY = 5  # 首次重试等待 5 秒，后续指数退避：5, 10, 20, 40, 60


class EmbeddingAccountError(RuntimeError):
    """A batch cannot proceed until the configured provider account is restored."""


class EmbedClient:
    """文本向量编码客户端（通义 text-embedding-v4）"""

    def __init__(
        self,
        api_url: str = "",
        api_key: str = "",
        timeout: int = 30,
        vector_dim: int = 1024,
        proxy_url: str = "",
    ):
        """
        Args:
            api_url: DashScope OpenAI 兼容 endpoint，空时用默认
            api_key: 阿里百炼 API Key（Bearer Token，复用 LLM_API_KEY）
            timeout: HTTP 超时秒数
            vector_dim: 向量维度（默认 1024，与 Qdrant collection 对齐；text-embedding-v4 支持 64~2048）
            proxy_url: 可选 HTTP 代理；显式配置后用于请求 embedding endpoint
        """
        self.api_url = api_url or DEFAULT_API_URL
        self.api_key = api_key
        self.timeout = timeout
        self.vector_dim = vector_dim
        # 尊重显式配置的代理。DashScope 通常可直连，但某些网络环境下直连
        # 会遇到 DNS/TLS 问题；此时调用方配置的本地代理是必要的出口。
        client_kwargs = {"timeout": timeout}
        if proxy_url:
            client_kwargs["proxy"] = proxy_url
            logger.info("EmbedClient 启用代理: %s", proxy_url)
        self._client = httpx.AsyncClient(**client_kwargs)

    def _is_configured(self) -> bool:
        return bool(self.api_key)

    def _build_headers(self) -> dict[str, str]:
        return {
            "Content-Type": "application/json",
            "Authorization": f"Bearer {self.api_key}",
        }

    async def _post_with_retry(self, payload: dict) -> httpx.Response | None:
        """带 429 限流重试的 POST 请求

        text-embedding-v4 限流策略见阿里百炼文档。
        遇到 429 时指数退避等待重试。

        Returns:
            成功时返回 Response，重试耗尽返回 None
        """
        for attempt in range(MAX_RETRIES + 1):
            resp = await self._client.post(
                self.api_url, headers=self._build_headers(), json=payload,
            )
            if resp.status_code != 429:
                return resp
            # 429 限流，指数退避等待
            delay = min(RETRY_BASE_DELAY * (2 ** attempt), 60)
            logger.warning(
                "Embedding API 限流 429（第 %d/%d 次重试），等待 %ds 后重试",
                attempt + 1, MAX_RETRIES, delay,
            )
            await asyncio.sleep(delay)
        logger.error("Embedding API 限流 429，重试 %d 次后仍失败", MAX_RETRIES)
        return None

    async def encode_text(self, text: str, *, fail_on_account_error: bool = False) -> list[float] | None:
        """将文本编码为向量

        用于：
        - 商品入库：拼接商品文本（名称+类目+颜色+季节+风格）后编码
        - 节点1 HyDE 查询改写：用户查询文本编码
        - 商品驱动模式：主商品文本属性编码（替代原 encode_image）

        Args:
            text: 文本字符串
        Returns:
            向量列表（默认 1024 维），失败返回 None
        """
        if not self._is_configured():
            if fail_on_account_error:
                raise EmbeddingAccountError("missing_credentials")
            logger.warning("向量编码 API 未配置（需配置 EMBED_API_KEY），返回 None")
            return None
        if not text:
            return None

        try:
            # OpenAI 兼容接口格式
            payload = {
                "model": MODEL_NAME,
                "input": text,
                "dimensions": self.vector_dim,
            }
            resp = await self._post_with_retry(payload)
            if resp is None or resp.status_code != 200:
                if fail_on_account_error and resp is not None:
                    if resp.status_code in (401, 403) or "Arrearage" in resp.text:
                        raise EmbeddingAccountError("Arrearage" if "Arrearage" in resp.text else "access_denied")
                status = resp.status_code if resp else "限流重试耗尽"
                body = resp.text[:300] if resp else ""
                logger.error("文本向量编码失败: status=%s, body=%s", status, body)
                return None
            data = resp.json()
            # OpenAI 兼容响应格式：{"data": [{"embedding": [...], "index": 0}]}
            embeddings = data.get("data", [])
            if not embeddings:
                logger.error("API 响应缺 data 字段: %s", data)
                return None
            vector = embeddings[0].get("embedding")
            if not vector or len(vector) != self.vector_dim:
                logger.error("向量维度不符: 期望=%d, 实际=%s",
                             self.vector_dim, len(vector) if vector else 0)
                return None
            return vector
        except EmbeddingAccountError:
            raise
        except Exception as e:
            logger.error("文本向量编码 API 异常: %s", e)
            return None

    async def close(self):
        await self._client.aclose()
