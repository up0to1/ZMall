"""Retry once from the DLQ, then retain failures for operator inspection/replay."""
import asyncio
import json
import logging
import threading
from typing import Any

from shared.mq_client.consumer import MqConsumer, connect_while_running
from shared.qdrant_client.indexer import QdrantIndexer
from shared.qdrant_client.client import QdrantClientWrapper
from shared.model_client.embed_client import EmbedClient
from app.core.config import settings
from app.mq.item_projection import ItemProjection, MysqlItemSource, refresh_message
import pika
from app.mq.item_sync_consumer import (
    ITEM_SYNC_EXCHANGE,
    ITEM_SYNC_DLQ,
    ITEM_SYNC_DLQ_KEY,
    ITEM_SYNC_UPSERT_KEY,
    ITEM_SYNC_DELETE_KEY,
)

logger = logging.getLogger(__name__)


ITEM_SYNC_FAILED = "item.sync.failed.queue"
ITEM_SYNC_FAILED_KEY = "item.failed"


class ItemSyncDlqConsumer:
    """Same refresh path as main consumer; unrecovered messages are parked durably."""

    def __init__(self, loop: asyncio.AbstractEventLoop):
        self._loop = loop
        self._thread: threading.Thread | None = None
        self._consumer: MqConsumer | None = None
        self._running = False
        self._indexer: QdrantIndexer | None = None
        self._embed_client: EmbedClient | None = None
        self._source: MysqlItemSource | None = None
        self._projection: ItemProjection | None = None

    def start(self):
        """在独立线程中启动 DLQ 消费者"""
        self._running = True
        self._thread = threading.Thread(
            target=self._run, daemon=True, name="item-sync-dlq-consumer"
        )
        self._thread.start()
        logger.info("商品库同步 DLQ 消费者线程已启动")

    def stop(self):
        """停止 DLQ 消费者"""
        self._running = False
        if self._consumer:
            try:
                self._consumer.stop()
            except Exception as e:
                logger.warning("关闭 DLQ 消费者连接异常: %s", e)
        if self._thread:
            self._thread.join(timeout=5)
        if self._embed_client:
            try:
                future = asyncio.run_coroutine_threadsafe(
                    self._embed_client.close(), self._loop
                )
                future.result(timeout=3)
            except Exception as e:
                logger.warning("关闭 EmbedClient 异常: %s", e)
        logger.info("商品库同步 DLQ 消费者已停止")

    def _run(self):
        """DLQ 消费者线程主逻辑"""
        try:
            qdrant_wrapper = QdrantClientWrapper(
                host=settings.qdrant_host,
                port=settings.qdrant_port,
                api_key=settings.qdrant_api_key,
                prefix=settings.qdrant_prefix,
                proxy_url=settings.proxy_url,
            )
            # DLQ 重试也需要 collection 存在
            # 主线程 lifespan 已预先调用过 ensure_collections，这里失败不退出线程。
            try:
                qdrant_wrapper.ensure_collections()
            except Exception as e:
                logger.warning("DLQ ensure_collections 失败（不退出）: %s", e)
            self._indexer = QdrantIndexer(qdrant_wrapper)

            # DLQ 消费者仅在重试时需要 encode（图片变更场景），
            # 不配置 embed_api_url 时跳过 encode，仅记日志
            self._embed_client = EmbedClient(
                api_url=settings.embed_api_url,
                api_key=settings.embed_api_key,
                timeout=20,
                vector_dim=1024,
            )

            self._source = MysqlItemSource()
            self._projection = ItemProjection(self._source, self._indexer, self._encode)

            self._consumer = MqConsumer(
                host=settings.rabbitmq_host,
                port=settings.rabbitmq_port,
                username=settings.rabbitmq_username,
                password=settings.rabbitmq_password,
                virtual_host=settings.rabbitmq_vhost,
            )
            if not connect_while_running(self._consumer, lambda: self._running):
                return

            # 声明 DLQ（与主消费者一致，确保队列存在）
            # 注意：DLQ 本身不需要 x-dead-letter-exchange（避免死循环）
            self._consumer.declare_exchange(ITEM_SYNC_EXCHANGE, exchange_type="topic")
            self._consumer.declare_queue(ITEM_SYNC_DLQ)
            self._consumer.bind(ITEM_SYNC_EXCHANGE, ITEM_SYNC_DLQ, ITEM_SYNC_DLQ_KEY)
            self._consumer.declare_queue(ITEM_SYNC_FAILED)
            self._consumer.bind(ITEM_SYNC_EXCHANGE, ITEM_SYNC_FAILED, ITEM_SYNC_FAILED_KEY)

            self._consumer.start_consuming(
                queue=ITEM_SYNC_DLQ,
                callback=self._on_message,
                auto_ack=False,
            )
        except Exception as e:
            logger.error("DLQ 消费者启动失败: %s", type(e).__name__)
        finally:
            if self._source is not None:
                self._source.close()

    def _on_message(self, channel, method, properties, body: bytes):
        item_id = None
        original_key = self._extract_original_routing_key(properties)
        try:
            payload = json.loads(body.decode("utf-8"))
            if not isinstance(payload, dict):
                raise ValueError("商品消息不是 JSON object")
            item_id = payload.get("itemId")
            if original_key not in (ITEM_SYNC_UPSERT_KEY, ITEM_SYNC_DELETE_KEY):
                raise ValueError("DLQ 原 routing key 不明")
            if self._projection is None:
                raise RuntimeError("DLQ 同步组件未初始化")
            refresh_message(self._projection, payload)
        except Exception as exc:
            # Retain the raw body and original routing information. ACK only once
            # mandatory/confirmed publication to the terminal queue has succeeded.
            logger.error("DLQ 商品同步失败，转人工队列: itemId=%s error=%s", item_id, type(exc).__name__)
            try:
                channel.confirm_delivery()
                channel.basic_publish(
                    exchange=ITEM_SYNC_EXCHANGE, routing_key=ITEM_SYNC_FAILED_KEY,
                    body=body, mandatory=True, properties=pika.BasicProperties(
                        delivery_mode=2, content_type="application/json",
                        headers={"original-routing-key": original_key or "unknown", "error-code": type(exc).__name__},
                    ),
                )
            except Exception as publish_error:
                logger.error("DLQ 人工队列投递未确认，保留原消息: %s", type(publish_error).__name__)
                # Leave the original on the DLQ; a small backoff avoids hot-looping.
                import time
                time.sleep(5)
                channel.basic_nack(delivery_tag=method.delivery_tag, requeue=True)
                return
        channel.basic_ack(delivery_tag=method.delivery_tag)

    @staticmethod
    def _extract_original_routing_key(properties) -> str | None:
        for death in (getattr(properties, "headers", None) or {}).get("x-death", []):
            for key in death.get("routing-keys", []):
                if key in (ITEM_SYNC_UPSERT_KEY, ITEM_SYNC_DELETE_KEY):
                    return key
        return None

    def _encode(self, item_text: str) -> list[float]:
        if self._embed_client is None:
            raise RuntimeError("EmbedClient 未初始化")
        future = asyncio.run_coroutine_threadsafe(self._embed_client.encode_text(item_text), self._loop)
        try:
            return future.result(timeout=30)
        except Exception:
            future.cancel()
            raise
