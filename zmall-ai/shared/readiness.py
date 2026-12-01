"""Bounded infrastructure probes and idempotent collection initialization."""
import asyncio
import time


class CollectionInitializer:
    """Keep one worker alive across probe timeouts; retry failures after a cooldown."""
    def __init__(self, initialize, retry_interval=5.0):
        self._initialize = initialize
        self._retry_interval = retry_interval
        self._last_started = float("-inf")
        self._task = None

    async def ensure(self, *args):
        if self._task is None or self._task.done():
            if time.monotonic() - self._last_started < self._retry_interval:
                return
            self._last_started = time.monotonic()
            self._task = asyncio.create_task(asyncio.to_thread(self._initialize, *args))
            # A timed-out caller must not cause unobserved background exceptions.
            self._task.add_done_callback(lambda task: None if task.cancelled() else task.exception())
        await asyncio.shield(self._task)


def consumer_ready(consumer):
    """A reconnecting thread alone does not mean its broker subscription is ready."""
    if consumer is None or not consumer._running:
        return False
    thread = consumer._thread
    transport = consumer._consumer
    return bool(thread and thread.is_alive() and transport and transport._running
                and transport._connection and transport._connection.is_open
                and transport._channel and transport._channel.is_open)


async def readiness_status(registrar, consumers, get_redis, qdrant, required_collections=(),
                           initialize_collections=None):
    checks = {"nacos": "UP" if registrar.registered else "DOWN"}
    checks.update({"consumer_" + name: "UP" if consumer_ready(consumer) else "DOWN"
                   for name, consumer in consumers.items()})

    async def redis_probe():
        redis = await get_redis()
        return bool(await redis.ping())

    async def qdrant_probe():
        result = await asyncio.to_thread(qdrant.get_collections)
        names = {collection.name for collection in result.collections}
        if not set(required_collections).issubset(names) and initialize_collections:
            await initialize_collections()
            result = await asyncio.to_thread(qdrant.get_collections)
            names = {collection.name for collection in result.collections}
        return set(required_collections).issubset(names)

    async def check(name, probe):
        try:
            checks[name] = "UP" if await asyncio.wait_for(probe(), timeout=4.0) else "DOWN"
        except Exception:
            # Errors may contain connection strings or credentials; expose only status.
            checks[name] = "DOWN"

    await asyncio.gather(check("redis", redis_probe), check("qdrant", qdrant_probe))
    return all(value == "UP" for value in checks.values()), checks
