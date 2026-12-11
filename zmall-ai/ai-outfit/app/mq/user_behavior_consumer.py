"""
用户行为事件 MQ 消费者（§2.10 / §9.5 Step 51）

订阅 user.behavior.exchange，消费 Java 微服务（item/cart/trade）和 Python ai-outfit
发送的用户行为事件，调 EmbedClient 编码商品文本后写入 Qdrant user_behavior collection。

纯文本向量模式：拼接商品文本属性（name+category+color+season+styleTags）后编码为向量
（encode_text），与商品入库向量模式一致，确保行为向量与商品向量在同一向量空间。

消息格式（与 Java 侧 UserBehaviorMessage 对齐）：
  Exchange: user.behavior.exchange
  Routing Key: user.behavior.{type}（如 user.behavior.ITEM_VIEW）
  Payload: {
    userId, itemId, shopId, name, category(中文), color, season, price,
    type, timestamp, imageUrl, styleTags[],
    itemGender, userGender,  # 性别对齐检查用
    extra  # OUTFIT_ACCEPT 时含 outfitTaskId/outfitIndex
  }

失败处理：
  - 单条消息处理失败重试 3 次（间隔 2s/4s/8s）
  - 超过重试次数后 nack（requeue=False），消息进入死信队列 user.behavior.dlq
"""
import asyncio
import json
import logging
import threading
import time
from typing import Any

from shared.mq_client.consumer import MqConsumer, connect_while_running
from shared.db_client import DbClient
from shared.qdrant_client.client import COLLECTION_ITEM_STYLE
from shared.qdrant_client.client import QdrantClientWrapper
from shared.qdrant_client.user_behavior import UserBehaviorIndexer
from shared.model_client.embed_client import EmbedClient
from app.core.config import settings

logger = logging.getLogger(__name__)

# MQ 常量（与 Java 侧 MqConstants 对齐）
USER_BEHAVIOR_EXCHANGE = "user.behavior.exchange"
USER_BEHAVIOR_QUEUE = "user.behavior.event.queue"
USER_BEHAVIOR_ROUTING_KEY = "user.behavior.*"  # 通配符匹配所有行为类型
USER_BEHAVIOR_DLQ = "user.behavior.dlq"
USER_BEHAVIOR_DLQ_KEY = "user.behavior.dlq"

# 单条消息重试参数
MAX_RETRIES = 3
RETRY_BACKOFF = [2, 4, 8]


def _build_behavior_item_text(payload: dict) -> str:
    """从用户行为消息 payload 拼接商品文本用于向量编码

    纯文本向量模式：拼接 name + category + color + season + styleTags，
    与商品入库（index_items.py）和商品同步（item_sync_consumer.py）的文本拼接逻辑一致，
    确保行为向量与商品向量在同一向量空间。
    """
    parts = []

    name = payload.get("name")
    if name:
        parts.append(str(name).strip())

    category = payload.get("category")
    if category:
        parts.append(str(category).strip())

    color = payload.get("color")
    if color:
        parts.append(str(color).strip())

    season = payload.get("season")
    if season:
        parts.append(str(season).strip())

    raw_style = payload.get("styleTags")
    if raw_style:
        try:
            if isinstance(raw_style, str):
                parsed = json.loads(raw_style)
                if isinstance(parsed, list):
                    style_tags = [str(s) for s in parsed if s]
                else:
                    style_tags = [str(parsed)]
            elif isinstance(raw_style, list):
                style_tags = [str(s) for s in raw_style if s]
            else:
                style_tags = []
            if style_tags:
                parts.extend(style_tags)
        except (ValueError, TypeError):
            pass

    return " ".join(parts) if parts else ""


class UnknownBehaviorAccount(Exception):
    """An event with no corresponding account needs manual review."""


class UserBehaviorMqConsumer:
    """用户行为事件 MQ 消费者（独立线程运行）

    消费 4 类行为事件：ITEM_VIEW / CART_ADD / ORDER_PLACE / OUTFIT_ACCEPT
    """

    def __init__(self, loop: asyncio.AbstractEventLoop):
        self._loop = loop
        self._db = DbClient()
        self._thread: threading.Thread | None = None
        self._consumer: MqConsumer | None = None
        self._running = False
        # Qdrant 索引器（同步客户端，线程内创建避免跨线程共享）
        self._indexer: UserBehaviorIndexer | None = None
        # Embed 客户端（用于商品文本向量化）
        self._embed_client: EmbedClient | None = None

    def start(self):
        """在独立线程中启动 MQ 消费者"""
        self._running = True
        self._thread = threading.Thread(
            target=self._run, daemon=True, name="user-behavior-mq-consumer"
        )
        self._thread.start()
        logger.info("用户行为事件 MQ 消费者线程已启动")

    def stop(self):
        """停止 MQ 消费者"""
        self._running = False
        if self._consumer:
            try:
                self._consumer.stop()
            except Exception as e:
                logger.warning("关闭用户行为 MQ 消费者连接异常: %s", e)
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
        logger.info("用户行为事件 MQ 消费者已停止")

    def _run(self):
        """消费者线程主逻辑"""
        try:
            # 初始化 Qdrant 客户端（同步，线程内独占）
            qdrant_wrapper = QdrantClientWrapper(
                host=settings.qdrant_host,
                port=settings.qdrant_port,
                api_key=settings.qdrant_api_key,
                prefix=settings.qdrant_prefix,
                proxy_url=settings.proxy_url,
            )
            self._indexer = UserBehaviorIndexer(qdrant_wrapper)
            try:
                self._indexer.ensure_collection()
            except Exception as e:
                logger.warning("ensure_collection 失败（不退出，DLQ 兜底）: %s", e)

            # 初始化 Embed 客户端（用于商品文本向量化）
            if settings.user_behavior_cloud_embedding_enabled:
                self._embed_client = EmbedClient(
                    api_url=settings.embed_api_url, api_key=settings.embed_api_key,
                    timeout=20, vector_dim=1024,
                )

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
            self._consumer.declare_exchange(USER_BEHAVIOR_EXCHANGE, exchange_type="topic")
            # 主队列：声明 DLX 参数，失败消息自动路由到 DLQ
            self._consumer.declare_queue(
                USER_BEHAVIOR_QUEUE,
                arguments={
                    "x-dead-letter-exchange": USER_BEHAVIOR_EXCHANGE,
                    "x-dead-letter-routing-key": USER_BEHAVIOR_DLQ_KEY,
                },
            )
            # 死信队列：普通队列，无 DLX 参数
            self._consumer.declare_queue(USER_BEHAVIOR_DLQ)
            # 通配符绑定：匹配所有 user.behavior.* 的消息
            self._consumer.bind(USER_BEHAVIOR_EXCHANGE, USER_BEHAVIOR_QUEUE, USER_BEHAVIOR_ROUTING_KEY)
            self._consumer.bind(USER_BEHAVIOR_EXCHANGE, USER_BEHAVIOR_DLQ, USER_BEHAVIOR_DLQ_KEY)

            # 启动消费（auto_ack=False，处理成功后手动 ack）
            self._consumer.start_consuming(
                queue=USER_BEHAVIOR_QUEUE,
                callback=self._on_message,
                auto_ack=False,
                prefetch_count=5,  # 预取 5 条并行处理
            )
        except Exception as e:
            logger.error("用户行为 MQ 消费者启动失败: %s", e, exc_info=True)

    def _on_message(self, channel, method, properties, body: bytes):
        """消息处理回调（同步，在 pika 线程中执行）

        流程：
          1. 解析消息体
          2. 调 EmbedClient 编码商品文本（拼接 name+category+color+season+styleTags）
          3. 调 UserBehaviorIndexer 写入 Qdrant
        失败重试 3 次，超过后 nack 进死信队列。
        """
        # The legacy topic wildcard also matches the dead-letter routing key.
        # RabbitMQ has already routed its own copy to the DLQ.
        if method.routing_key == USER_BEHAVIOR_DLQ_KEY:
            channel.basic_ack(delivery_tag=method.delivery_tag)
            return
        try:
            payload: dict[str, Any] = json.loads(body.decode("utf-8"))
        except Exception as e:
            logger.error("用户行为消息 JSON 解析失败，nack 进死信队列: %s, body=%s", e, body[:200])
            channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)
            return

        routing_key = method.routing_key
        logger.info(
            "收到用户行为消息: routingKey=%s, userId=%s, itemId=%s, type=%s",
            routing_key, payload.get("userId"), payload.get("itemId"), payload.get("type"),
        )

        # 重试逻辑
        for attempt in range(1, MAX_RETRIES + 1):
            try:
                self._process_message(payload)
                channel.basic_ack(delivery_tag=method.delivery_tag)
                return
            except UnknownBehaviorAccount:
                logger.info("行为消息的账号不存在，转入死信队列: userId=%s", payload.get("userId"))
                channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)
                return
            except Exception as e:
                logger.warning(
                    "处理用户行为消息失败(第%d次): userId=%s, itemId=%s, error=%s",
                    attempt, payload.get("userId"), payload.get("itemId"), e,
                )
                if attempt < MAX_RETRIES:
                    time.sleep(RETRY_BACKOFF[attempt - 1])

        # 重试耗尽，nack 进死信队列
        logger.error(
            "用户行为消息处理失败（重试 %d 次耗尽），nack 进死信队列: userId=%s, itemId=%s",
            MAX_RETRIES, payload.get("userId"), payload.get("itemId"),
        )
        channel.basic_nack(delivery_tag=method.delivery_tag, requeue=False)

    def _process_message(self, payload: dict):
        """处理单条用户行为消息

        1. 编码商品文本（拼接 name+category+color+season+styleTags）
        2. 写入 Qdrant user_behavior collection
        """
        user_id = int(payload.get("userId", 0))
        item_id = int(payload.get("itemId", 0))
        behavior_type = payload.get("type", "ITEM_VIEW")
        timestamp = payload.get("timestamp", "")
        category = payload.get("category")
        color = payload.get("color")
        price = payload.get("price")
        shop_id = payload.get("shopId")
        style_tags = payload.get("styleTags", [])
        if isinstance(style_tags, str):
            try:
                style_tags = json.loads(style_tags)
            except ValueError:
                style_tags = [style_tags]
        if not isinstance(style_tags, list):
            style_tags = []
        payload = dict(payload, styleTags=style_tags)
        item_gender = payload.get("itemGender")
        user_gender = payload.get("userGender")
        # OUTFIT_ACCEPT 事件的附加信息（outfitTaskId/outfitIndex，审计追溯用）
        extra = payload.get("extra")

        if not user_id or not item_id:
            logger.warning("用户行为消息缺少 userId/itemId，跳过: %s", payload)
            return
        if self._is_user_erased(user_id):
            logger.info("账号已删除，丢弃延迟用户行为消息: userId=%s, itemId=%s", user_id, item_id)
            return

        if not self._history_event_allowed(user_id, payload):
            return

        if not self._db.execute("SELECT 1 FROM `hm-user`.`user` WHERE id=:uid", {"uid": user_id}):
            raise UnknownBehaviorAccount(user_id)

        # OUTFIT_ACCEPT 审计日志（extra 不写入 Qdrant payload，仅日志追溯搭配任务来源）
        if behavior_type == "OUTFIT_ACCEPT" and extra:
            logger.info(
                "[OUTFIT_ACCEPT] 用户采纳搭配: userId=%s, itemId=%s, extra=%s",
                user_id, item_id, extra,
            )

        # 1. 编码商品文本（纯文本向量模式，与商品入库向量模式一致）
        vector = None
        if self._embed_client:
            item_text = _build_behavior_item_text(payload)
            if item_text:
                try:
                    future = asyncio.run_coroutine_threadsafe(
                        self._embed_client.encode_text(item_text),
                        self._loop,
                    )
                    vector = future.result(timeout=30)
                except Exception as e:
                    logger.warning(
                        "编码商品文本失败（继续写入，vector=None）: itemId=%s, error=%s, text=%s",
                        item_id, e, item_text[:80],
                    )
            else:
                logger.debug("商品文本为空，跳过编码: itemId=%s", item_id)

        elif self._indexer:
            # Reuse the catalog vector. A missing catalog point still contributes
            # structured signals (style, price, color) to the user profile.
            points = self._indexer.client.retrieve(
                collection_name=COLLECTION_ITEM_STYLE, ids=[item_id],
                with_vectors=True, with_payload=False,
            )
            if points:
                vector = points[0].vector

        # 2. 写入 Qdrant
        if self._indexer:
            index_kwargs = {
                "user_id": user_id,
                "item_id": item_id,
                "behavior_type": behavior_type,
                "timestamp": timestamp,
                "category": category,
                "color": color,
                "price": float(price) if price else None,
                "shop_id": int(shop_id) if shop_id else None,
                "style_tags": style_tags,
                "item_gender": item_gender,
                "user_gender": user_gender,
                "vector": vector,
            }
            future = asyncio.run_coroutine_threadsafe(
                self._index_behavior_if_account_active(user_id, index_kwargs, (extra or {}).get("outfitTaskId")),
                self._loop,
            )
            indexed = future.result(timeout=40)
            # 强行为已经落库后立即失效画像缓存，避免 CART_ADD/ORDER_PLACE/OUTFIT_ACCEPT
            # 只能等 24 小时 TTL 才进入画像。ITEM_VIEW 频率高且是弱信号，继续使用 TTL，
            # 避免每次浏览都触发画像重算；失效失败不影响 MQ 消息成功处理。
            if indexed and behavior_type in {"CART_ADD", "ORDER_PLACE", "OUTFIT_ACCEPT"}:
                try:
                    from app.services.profile_service import get_profile_service

                    future = asyncio.run_coroutine_threadsafe(
                        self._invalidate_profile_cache(get_profile_service, user_id),
                        self._loop,
                    )
                    future.result(timeout=3)
                except Exception as e:
                    logger.warning(
                        "行为已写入但画像缓存失效失败: userId=%s, error=%s",
                        user_id, e,
                    )
        else:
            raise RuntimeError("行为记忆索引尚未就绪")

    @staticmethod
    async def _invalidate_profile_cache(profile_service_factory, user_id: int):
        """在线程消费者中回到 FastAPI 事件循环失效画像缓存。"""
        profile_service = await profile_service_factory()
        await profile_service.invalidate_profile(user_id)

    def _is_user_erased(self, user_id: int) -> bool:
        """Read the persistent account tombstone from the app event loop."""
        async def check():
            from app.api.deps import get_redis
            from shared.qdrant_client.user_memory import ERASED_USER_KEY_PREFIX

            redis = await get_redis()
            return bool(await redis.exists(f"{ERASED_USER_KEY_PREFIX}{user_id}"))

        future = asyncio.run_coroutine_threadsafe(check(), self._loop)
        return future.result(timeout=5)

    def _history_event_allowed(self, user_id: int, payload: dict) -> bool:
        async def check():
            from app.api.deps import get_redis
            from app.services.memory_management import history_event_allowed

            return await history_event_allowed(await get_redis(), user_id, payload.get("timestamp"),
                item_id=payload.get("itemId"), category=payload.get("category"), color=payload.get("color"),
                style_tags=payload.get("styleTags"), price=float(payload["price"]) if payload.get("price") else None,
                task_id=(payload.get("extra") or {}).get("outfitTaskId"))
        future = asyncio.run_coroutine_threadsafe(check(), self._loop)
        return future.result(timeout=5)

    async def _index_behavior_if_account_active(self, user_id: int, index_kwargs: dict, task_id=None) -> bool:
        """Serialize Qdrant writes with account erasure and discard tombstoned events."""
        from app.api.deps import get_redis
        from app.services.memory_management import history_event_allowed
        from shared.distributed_lock import DistributedLock
        from shared.qdrant_client.user_memory import ERASED_USER_KEY_PREFIX, delete_user_memories

        redis = await get_redis()
        async with DistributedLock(
            redis, f"lock:user_preference:{user_id}", wait_timeout=10, lease_timeout=-1,
        ) as acquired:
            if not acquired:
                raise TimeoutError("等待用户记忆写锁超时")
            if await redis.exists(f"{ERASED_USER_KEY_PREFIX}{user_id}"):
                return False
            if not await history_event_allowed(redis, user_id, index_kwargs.get("timestamp"),
                item_id=index_kwargs.get("item_id"), category=index_kwargs.get("category"),
                color=index_kwargs.get("color"), style_tags=index_kwargs.get("style_tags"),
                price=index_kwargs.get("price"), task_id=task_id):
                return False
            indexed = await asyncio.to_thread(self._indexer.index_behavior, **index_kwargs, task_id=task_id)
            if not indexed:
                raise RuntimeError("行为记忆未写入")
            if await redis.exists(f"{ERASED_USER_KEY_PREFIX}{user_id}"):
                await asyncio.to_thread(delete_user_memories, self._indexer.client, user_id)
                return False
            return indexed
