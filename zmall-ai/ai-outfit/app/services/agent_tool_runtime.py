"""Account-aware tool calls, task-local observations and redacted audit metadata."""
import asyncio
import hashlib
import json
import time
from datetime import date

from app.services.platform_stats import CALL_PREFIX, MAX_DAYS, PHASES, TOOLS, preferred_tools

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
    # Include counters left by older releases; new calls do not create them.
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
    def __init__(self, redis, executor, user_id, task_id, phase, ttl=3600, context=None):
        self.redis, self.executor = redis, executor
        self.user_id, self.task_id, self.phase = user_id, task_id, phase
        self.ttl = ttl
        self.attempted = {}
        self.tombstone = f"account:erased:{user_id}"
        self.prefix = f"ai:tools:{user_id}:{task_id}"
        self.context = hashlib.sha256(json.dumps(context or {}, sort_keys=True,
                                      ensure_ascii=False, default=str).encode()).hexdigest()

    async def audit(self, action, status, elapsed=0, usage=None):
        # Only numeric usage, never the provider response or account credentials.
        key = self.prefix + ":trace"
        event = dict(phase=self.phase, action=action, status=status, milliseconds=int(elapsed * 1000))
        if action == "model" and isinstance(usage, dict):
            total = usage.get("total_tokens")
            parts = [usage.get(k) for k in ("prompt_tokens", "completion_tokens")]
            if total is None and all(type(v) is int and v >= 0 for v in parts):
                total = sum(parts)
            if type(total) is int and total >= 0:
                event["tokenUsage"] = total
        written = await self.redis.eval(_TRACE, 2, key, self.tombstone,
                                        json.dumps(event), self.ttl)
        if (not written or self.phase not in PHASES or action not in (*TOOLS, "model")
                or status not in ("success", "empty", "failed")):
            return
        day = CALL_PREFIX + date.today().isoformat()
        field = f"{self.phase}:{action}:"
        try:
            async with self.redis.pipeline() as pipe:
                pipe.hincrby(day, field + status, 1)
                pipe.hincrby(day, field + "milliseconds", int(elapsed * 1000))
                if "tokenUsage" in event:
                    pipe.hincrby(day, "tokens", event["tokenUsage"])
                    pipe.hincrby(day, "tokenSamples", 1)
                pipe.expire(day, MAX_DAYS * 86400)
                await asyncio.wait_for(pipe.execute(), timeout=.5)
        except Exception:
            # Aggregate collection is optional even when the task trace is healthy.
            pass

    async def tool_priority(self, names):
        try:
            return await asyncio.wait_for(preferred_tools(self.redis, self.phase, names), timeout=.5)
        except Exception:
            return []

    async def before_round(self):
        # No daily call allowance. Retain the account-erasure guard for every round.
        return not bool(await self.redis.exists(self.tombstone))

    async def after_round(self, successful, elapsed, usage=None):
        await self.audit("model", "success" if successful else "failed", elapsed, usage)

    async def execute(self, name, arguments):
        if name not in {"re_search", "get_item_details", "call_price_balance", "call_trending_styles"}:
            return {"error": "仅支持商城推荐读取工具"}
        if not isinstance(arguments, dict):
            return {"error": "工具参数无效"}
        canonical = {k: sorted(set(v), key=str) if isinstance(v, list) and all(isinstance(x, (str, int)) for x in v) else v for k, v in arguments.items()}
        digest = hashlib.sha256(json.dumps([name, canonical], sort_keys=True,
                                ensure_ascii=False).encode()).hexdigest()
        key = self.prefix + ":cache:" + self.context + ":" + digest
        # Deduplicate identical calls within one phase (including failed/empty calls).
        if not await self.before_round():
            return {"error": "账号已注销，无法调用智能工具"}
        if name in {"re_search", "get_item_details"} and digest in self.attempted:
            await self.audit(name, "duplicate")
            return self.attempted[digest]
        # Mutable inventory and prices are always independently checked at final verification.
        cacheable = name in {"call_trending_styles", "search_fashion_trend"}
        if cacheable:
            previous = await self.redis.eval(_CACHE_READ, 2, key, self.tombstone)
            if previous is not None:
                await self.audit(name, "task_memory")
                return json.loads(previous)
        if not await self.before_round():
            return {"error": "账号已注销，无法调用智能工具"}
        start = time.monotonic()
        try:
            result = await asyncio.wait_for(self.executor.execute(name, arguments), timeout=12)
        except Exception:
            await self.audit(name, "failed", time.monotonic()-start)
            self.attempted[digest] = {"error": "工具暂时不可用"}
            return self.attempted[digest]
        failed = isinstance(result, dict) and bool(result.get("error"))
        if cacheable and not failed:
            await self.redis.eval(_CACHE, 2, key, self.tombstone,
                                  json.dumps(result, ensure_ascii=False), self.ttl)
        if name in {"re_search", "get_item_details"}:
            self.attempted[digest] = result
        empty = not result or (isinstance(result, dict) and
                              (result.get("items") == [] or result.get("trending_styles") == []))
        await self.audit(name, "failed" if failed else "empty" if empty else "success", time.monotonic()-start)
        return result


async def governed_tools(state, phase):
    from app.api.deps import get_redis
    from app.tools.decision_tool_executor import DecisionToolExecutor
    executor = DecisionToolExecutor(
        task_id=state.get("task_id"), user_id=state.get("user_id"),
        query_vector=state.get("query_vector"), shop_ids=state.get("shop_ids"),
        season=state.get("season"), target_gender=state.get("target_gender"),
        user_city=state.get("user_city"), user_country=state.get("user_country"),
        style_tags=state.get("style_tags"), scene_desc=state.get("scene_desc"))
    from app.tools.recommendation_policy import item_id
    executor.state = state
    executor.allowed_ids = {item_id(it) for o in (state.get("outfit_candidates") or []) + (state.get("top_candidates_pool") or []) for it in o.get("items", [])}
    executor.allowed_ids.update(item_id(it) for group in (state.get("candidate_items_by_category") or {}).values() for it in group)
    return GovernedTools(await get_redis(), executor, state["user_id"], state["task_id"],
                         phase, context={
                             key: state.get(key) for key in ("style_tags", "scene_desc", "season",
                                                            "target_gender", "user_city", "user_country")})
