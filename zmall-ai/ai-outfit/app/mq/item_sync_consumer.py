"""Product projection invalidation consumer, with bounded retries and DLQ fallback."""
import asyncio
import json
import logging
import threading
import time
from typing import Any

from shared.mq_client.consumer import MqConsumer, connect_while_running
from shared.qdrant_client.indexer import QdrantIndexer
from shared.qdrant_client.client import QdrantClientWrapper
from shared.model_client.embed_client import EmbedClient
from app.core.config import settings
from app.mq.item_projection import ItemProjection, MysqlItemSource, refresh_message

logger = logging.getLogger(__name__)

# MQ 常量（与 Java 侧 MqConstants 对应）
ITEM_SYNC_EXCHANGE = "item.sync.exchange"
ITEM_SYNC_UPSERT_QUEUE = "item.sync.upsert.queue"
ITEM_SYNC_UPSERT_KEY = "item.upsert"
ITEM_SYNC_DELETE_QUEUE = "item.sync.delete.queue"
ITEM_SYNC_DELETE_KEY = "item.delete"

# 死信队列（处理失败的消息进入此处人工排查）
ITEM_SYNC_DLQ = "item.sync.dlq"
# DLQ 路由 key（upsert 队列的 x-dead-letter-routing-key 指向此值）
# main queue nack(requeue=False) 后，消息会被自动路由到 DLX(=item.sync.exchange) + 此 routing key
ITEM_SYNC_DLQ_KEY = "item.dlq"

# 单条消息重试参数
MAX_RETRIES = 3
RETRY_BACKOFF = [2, 4, 8]

class ItemSyncMqConsumer:
    """商品库同步 MQ 消费者（独立线程运行）

    同时订阅 item.upsert 和 item.delete 两个 routing key。
    """

    def __init__(self, loop: asyncio.AbstractEventLoop):
        self._loop = loop
        self._thread: threading.Thread | None = None
        self._consumer: MqConsumer | None = None
        self._running = False
        # Qdrant 索引器（同步客户端，线程内创建避免跨线程共享）
        self._indexer: QdrantIndexer | None = None
        # Embed 客户端（用于商品文本向量化，线程内创建）
        self._embed_client: EmbedClient | None = None
        self._source: MysqlItemSource | None = None
        self._projection: ItemProjection | None = None

    def start(self):
        """在独立线程中启动 MQ 消费者"""
        self._running = True
        self._thread = threading.Thread(
            target=self._run, daemon=True, name="item-sync-mq-consumer"
        )
        self._thread.start()
        logger.info("商品库同步 MQ 消费者线程已启动")

    def stop(self):
        """停止 MQ 消费者"""
        self._running = False
        if self._consumer:
            try:
                self._consumer.stop()
            except Exception as e:
                logger.warning("关闭商品库同步 MQ 消费者连接异常: %s", e)
        if self._thread:
            self._thread.join(timeout=5)
        # 关闭 embed 客户端
        if self._embed_client:
            try:
                future = asyncio.run_coroutine_threadsafe(
                    self._embed_client.close(), self._loop
                )
                future.result(timeout=3)
            except Exception as e:
                logger.warning("关闭 EmbedClient 异常: %s", e)
        logger.info("商品库同步 MQ 消费者已停止")

    def _run(self):
        """消费者线程主逻辑"""
        try:
            # 初始化 Qdrant 索引器（同步客户端，线程内独占）
            qdrant_wrapper = QdrantClientWrapper(
                host=settings.qdrant_host,
                port=settings.qdrant_port,
                api_key=settings.qdrant_api_key,
                prefix=settings.qdrant_prefix,
                proxy_url=settings.proxy_url,
            )
            # 启动时确保 collection 存在，否则首条 upsert 消息会
            # 因 "collection not found" 失败 → 进 DLQ → DLQ 也失败 → 商品永远不入 Qdrant
            # 主线程 lifespan 已预先调用过 ensure_collections，这里失败不退出线程，
            # upsert 失败会进 DLQ 重试。
            try:
                qdrant_wrapper.ensure_collections()
            except Exception as e:
                logger.warning("ensure_collections 失败（不退出，DLQ 兜底）: %s", e)
            self._indexer = QdrantIndexer(qdrant_wrapper)

            # 初始化 Embed 客户端（用于商品文本向量化）
            self._embed_client = EmbedClient(
                api_url=settings.embed_api_url,
                api_key=settings.embed_api_key,
                timeout=20,
                vector_dim=1024,
            )

            self._source = MysqlItemSource()
            self._projection = ItemProjection(self._source, self._indexer, self._encode)

            # 创建消费者
            self._consumer = MqConsumer(
                host=settings.rabbitmq_host,
                port=settings.rabbitmq_port,
                username=settings.rabbitmq_username,
                password=settings.rabbitmq_password,
                virtual_host=settings.rabbitmq_vhost,
            )
            if not connect_while_running(self._consumer, lambda: self._running):
                return

            # 声明 Exchange + Queues + Bindings
            # 统一用 UPSERT 队列绑定 upsert + delete 两个 routing_key，
            # 在 _on_message 中按 routing_key 分发到对应处理逻辑。
            #
            # UPSERT 队列加 x-dead-letter-exchange 参数，nack(requeue=False)
            # 后消息自动路由到 DLX(=本 exchange) + DLQ_KEY → 进 item.sync.dlq 队列
            # （由独立的 ItemSyncDlqConsumer 消费做重试 / 人工排查）
            self._consumer.declare_exchange(ITEM_SYNC_EXCHANGE, exchange_type="topic")
            # 主队列：声明 DLX 参数，失败消息自动路由到 item.sync.exchange + "item.dlq"
            self._consumer.declare_queue(
                ITEM_SYNC_UPSERT_QUEUE,
                arguments={
                    "x-dead-letter-exchange": ITEM_SYNC_EXCHANGE,
                    "x-dead-letter-routing-key": ITEM_SYNC_DLQ_KEY,
                },
            )
            # 死信队列：普通队列，无 DLX 参数
            self._consumer.declare_queue(ITEM_SYNC_DLQ)
            # 单队列绑定两个 routing_key，由 _on_message 内分发
            self._consumer.bind(ITEM_SYNC_EXCHANGE, ITEM_SYNC_UPSERT_QUEUE, ITEM_SYNC_UPSERT_KEY)
            self._consumer.bind(ITEM_SYNC_EXCHANGE, ITEM_SYNC_UPSERT_QUEUE, ITEM_SYNC_DELETE_KEY)
            # DLQ 绑定到 exchange 的 item.dlq routing key
            # 主队列 nack(requeue=False) → DLX → DLQ_KEY → DLQ
            self._consumer.bind(ITEM_SYNC_EXCHANGE, ITEM_SYNC_DLQ, ITEM_SYNC_DLQ_KEY)

            # 启动消费（auto_ack=False，处理成功后手动 ack）
            self._consumer.start_consuming(
                queue=ITEM_SYNC_UPSERT_QUEUE,
                callback=self._on_message,
                auto_ack=False,
            )
        except Exception as e:
            logger.error("商品库同步 MQ 消费者启动失败: %s", type(e).__name__)
        finally:
            if self._source is not None:
                self._source.close()

    def _on_message(self, channel, method, properties, body: bytes):
        """消息处理回调（同步，在 pika 线程中执行）

        根据 routing_key 分发到 upsert/delete 处理逻辑。
        失败重试 3 次，超过后 nack 进死信队列。
        """
        routing_key = method.routing_key
        try:
            payload: dict[str, Any] = json.loads(body.decode("utf-8"))
            if not isinstance(payload, dict):
                raise ValueError("商品消息不是 JSON object")
        except Exception as e:
            # 毒丸消息 nack 进死信队列保留排查
            logger.error("商品同步消息 JSON 解析失败，nack 进死信队列: %s", type(e).__name__)
            channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)
            return

        logger.info("收到商品同步消息: routingKey=%s, itemId=%s",
                     routing_key, payload.get("itemId"))

        last_exc = None
        for attempt in range(MAX_RETRIES):
            try:
                if routing_key not in (ITEM_SYNC_UPSERT_KEY, ITEM_SYNC_DELETE_KEY):
                    raise ValueError("未知商品同步 routing key")
                if self._projection is None:
                    raise RuntimeError("商品同步组件尚未初始化")
                refresh_message(self._projection, payload)
                # 处理成功 → ack
                channel.basic_ack(delivery_tag=method.delivery_tag)
                logger.info("商品同步消息处理成功: routingKey=%s, itemId=%s",
                             routing_key, payload.get("itemId"))
                return
            except Exception as e:
                last_exc = e
                if attempt < MAX_RETRIES - 1:
                    wait = RETRY_BACKOFF[attempt]
                    logger.warning("商品同步消息处理失败（第 %d 次），%ds 后重试: %s",
                                    attempt + 1, wait, type(e).__name__)
                    time.sleep(wait)

        # 重试耗尽 → nack（requeue=False），消息进入死信队列
        logger.error("商品同步消息重试 %d 次仍失败，nack 进死信队列: itemId=%s, error=%s",
                      MAX_RETRIES, payload.get("itemId"), type(last_exc).__name__)
        channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)

    def _encode(self, item_text: str) -> list[float]:
        if self._embed_client is None:
            raise RuntimeError("EmbedClient 未初始化")
        future = asyncio.run_coroutine_threadsafe(self._embed_client.encode_text(item_text), self._loop)
        try:
            return future.result(timeout=30)
        except Exception:
            future.cancel()
            raise
