"""Bounded per-user tool calls, task-local observations and redacted audit metadata."""
import asyncio
from datetime import datetime, timezone
import hashlib
import json
import time

_RESERVE = """
if redis.call('exists', KEYS[2]) == 1 then return 0 end
local n = tonumber(redis.call('get',KEYS[1]) or '0')
if n >= tonumber(ARGV[1]) then return 0 end
redis.call('incr',KEYS[1])
redis.call('expire',KEYS[1],172800)
return 1
"""


_TRACE = """
if redis.call('exists', KEYS[2]) == 1 then return 0 end
redis.call('rpush', KEYS[1], ARGV[1])
redis.call('ltrim', KEYS[1], -200, -1)
redis.call('expire', KEYS[1], ARGV[2])
return 1
"""
_CACHE_READ = """
if redis.call('exists', KEYS[2]) == 1 then return nil end
return redis.call('get', KEYS[1])
"""
_CACHE = """
if redis.call('exists', KEYS[2]) == 1 then return 0 end
redis.call('set', KEYS[1], ARGV[1], 'EX', ARGV[2])
return 1
"""


async def erase_tool_memory(redis, user_id):
    if type(user_id) is not int or user_id <= 0:
        raise ValueError("user_id must be a positive integer")
    # Trailing colon prevents account 42 from matching account 420.
    for pattern in (f"ai:tools:{user_id}:*", f"ai:tools:budget:{user_id}:*"):
        pending = []
        async for key in redis.scan_iter(match=pattern, count=100):
            pending.append(key)
            if len(pending) == 100:
                await redis.delete(*pending)
                pending.clear()
        if pending:
            await redis.delete(*pending)


class GovernedTools:
    def __init__(self, redis, executor, user_id, task_id, phase, limit=300, ttl=3600, context=None):
        self.redis, self.executor = redis, executor
        self.user_id, self.task_id, self.phase = user_id, task_id, phase
        self.limit, self.ttl = limit, ttl
        self.tombstone = f"account:erased:{user_id}"
        self.prefix = f"ai:tools:{user_id}:{task_id}"
        self.context = hashlib.sha256(json.dumps(context or {}, sort_keys=True,
                                      ensure_ascii=False, default=str).encode()).hexdigest()

    async def audit(self, action, status, elapsed=0):
        # Keep no prompts, arguments, return payloads, tokens or account credentials.
        key = self.prefix + ":trace"
        await self.redis.eval(_TRACE, 2, key, self.tombstone,
                              json.dumps(dict(phase=self.phase, action=action, status=status,
                                              milliseconds=int(elapsed * 1000))), self.ttl)

    async def before_round(self):
        day = datetime.now(timezone.utc).strftime("%Y%m%d")
        allowed = await self.redis.eval(_RESERVE, 2, f"ai:tools:budget:{self.user_id}:{day}", self.tombstone, self.limit)
        if not allowed:
            await self.audit("model", "daily_limit")
        return bool(allowed)

    async def after_round(self, successful, elapsed):
        await self.audit("model", "success" if successful else "failed", elapsed)

    async def execute(self, name, arguments):
        digest = hashlib.sha256(json.dumps([name, arguments], sort_keys=True,
                                ensure_ascii=False).encode()).hexdigest()
        key = self.prefix + ":cache:" + self.context + ":" + digest
        # Mutable inventory and prices must always be queried again.
        cacheable = name in {"call_trending_styles", "search_fashion_trend"}
        if cacheable:
            previous = await self.redis.eval(_CACHE_READ, 2, key, self.tombstone)
            if previous is not None:
                await self.audit(name, "task_memory")
                return json.loads(previous)
        if not await self.before_round():
            return {"error": "本日智能工具调用额度已用完"}
        start = time.monotonic()
        try:
            result = await asyncio.wait_for(self.executor.execute(name, arguments), timeout=12)
        except Exception:
            await self.audit(name, "failed", time.monotonic()-start)
            return {"error": "工具暂时不可用"}
        failed = isinstance(result, dict) and bool(result.get("error"))
        if cacheable and not failed:
            await self.redis.eval(_CACHE, 2, key, self.tombstone,
                                  json.dumps(result, ensure_ascii=False), self.ttl)
        await self.audit(name, "failed" if failed else "success", time.monotonic()-start)
        return result


async def governed_tools(state, phase):
    from app.api.deps import get_redis
    from app.core.config import settings
    from app.tools.decision_tool_executor import DecisionToolExecutor
    executor = DecisionToolExecutor(
        task_id=state.get("task_id"), user_id=state.get("user_id"),
        query_vector=state.get("query_vector"), shop_ids=state.get("shop_ids"),
        season=state.get("season"), target_gender=state.get("target_gender"),
        user_city=state.get("user_city"), user_country=state.get("user_country"),
        style_tags=state.get("style_tags"), scene_desc=state.get("scene_desc"))
    return GovernedTools(await get_redis(), executor, state["user_id"], state["task_id"],
                         phase, limit=settings.agent_daily_call_limit, context={
                             key: state.get(key) for key in ("style_tags", "scene_desc", "season",
                                                            "target_gender", "user_city", "user_country")})
