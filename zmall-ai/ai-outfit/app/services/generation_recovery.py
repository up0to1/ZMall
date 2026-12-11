"""Recover interrupted outfit operations without replaying model or debit requests."""
import asyncio
from contextvars import ContextVar
import json
import logging
from datetime import datetime
from uuid import uuid4

logger = logging.getLogger(__name__)
PREFIX = "ai:outfit:generation:"
LEASE = 120
RESULT_TTL = 3600
active_run = ContextVar("outfit_generation", default=None)

_BEGIN = """
if redis.call('exists', KEYS[1]) == 1 then return 0 end
redis.call('hset', KEYS[1], 'run', ARGV[1], 'user', ARGV[2], 'quota', ARGV[3], 'type', ARGV[4])
redis.call('set', KEYS[2], ARGV[1], 'EX', ARGV[5])
return 1
"""
_OWNED = """
if redis.call('hget', KEYS[1], 'run') ~= ARGV[1] then return 0 end
"""
_LIVE = _OWNED + """
if redis.call('get', KEYS[2]) ~= ARGV[1] then return 0 end
"""
_FINISH = _LIVE + """
redis.call('hset', KEYS[1], 'decision', ARGV[2])
redis.call('set', KEYS[3], ARGV[3], 'EX', ARGV[4])
redis.call('del', KEYS[2])
return 1
"""
_INTERRUPT = _OWNED + """
if redis.call('exists', KEYS[2]) == 1 or redis.call('hexists', KEYS[1], 'decision') == 1 then return 0 end
redis.call('hset', KEYS[1], 'decision', 'FAILED')
redis.call('set', KEYS[3], ARGV[2], 'EX', ARGV[3])
return 1
"""
_DELETE = _OWNED + "return redis.call('del', KEYS[1], KEYS[2])"


class GenerationRecovery:
    def __init__(self, redis):
        self.redis = redis
        self.active = {}

    @staticmethod
    def keys(task):
        return PREFIX + task, "ai:outfit:lease:" + task, "ai:task:status:" + task

    async def deduct(self, client, *, user_id, quota_type, task_id, credits, task_type):
        run = "outfit-run-" + uuid4().hex
        job, lease, _ = self.keys(task_id)
        if not await self.redis.eval(_BEGIN, 2, job, lease, run, user_id, quota_type, task_type, LEASE):
            return {"success": False, "code": "CONCURRENT", "msg": "上一轮搭配仍在处理中，请稍后重试"}
        active_run.set(run)
        self.active[task_id] = (run, asyncio.current_task())
        result = await client.credits_deduct(user_id=user_id, quota_type=quota_type, task_id=run, credits=credits)
        if result is not None and result.get("success") is False:
            await self.redis.eval(_DELETE, 2, job, lease, run)
            self.active.pop(task_id, None)
        return result

    def track(self, task_id, task):
        self.active[task_id] = (active_run.get(), task)

    async def processing(self, task_id, status):
        keys = self.keys(task_id)
        if not await self.redis.eval(_LIVE + "return redis.call('set', KEYS[3], ARGV[2])",
                                     3, *keys, active_run.get(), status):
            raise RuntimeError("生成任务已中断")

    async def finish(self, task_id, decision, result):
        return await self.redis.eval(_FINISH, 3, *self.keys(task_id), active_run.get(), decision, result, RESULT_TTL)

    async def renew(self):
        for task_id, (run, task) in list(self.active.items()):
            if task.done():
                self.active.pop(task_id, None)
                continue
            await self.redis.eval(_LIVE + "return redis.call('expire', KEYS[2], ARGV[2])",
                                  2, *self.keys(task_id)[:2], run, LEASE)

    async def reconcile(self, client):
        async for job in self.redis.scan_iter(match=PREFIX + "*", count=100):
            task_id = job[len(PREFIX):]
            data = await self.redis.hgetall(job)
            if not data:
                continue
            keys = self.keys(task_id)
            decision = data.get("decision")
            if not decision:
                finished_at = datetime.now().isoformat()
                failure = dict(status="FAILED", taskId=task_id, userId=int(data["user"]),
                               taskType=data["type"], errorMsg="生成任务已中断，请重新搭配", finishedAt=finished_at)
                if not await self.redis.eval(_INTERRUPT, 3, *keys, data["run"], json.dumps(failure), RESULT_TTL):
                    continue
                from app.services.platform_stats import record_terminal
                await record_terminal(self.redis, task_id, data["type"], "FAILED", finished_at,
                                      error_msg=failure["errorMsg"])
                decision = "FAILED"
            operation = client.credits_confirm if decision == "SUCCESS" else client.credits_rollback
            if await operation(user_id=int(data["user"]), quota_type=data["quota"], task_id=data["run"]):
                await self.redis.eval(_DELETE, 2, *keys[:2], data["run"])


async def run_recovery_worker(renew_only=False):
    from app.api.deps import get_java_client
    from app.services.agent_service import get_agent_service

    while True:
        try:
            recovery = (await get_agent_service()).recovery
            if renew_only:
                await recovery.renew()
            else:
                await recovery.reconcile(await get_java_client())
        except Exception:
            logger.exception("搭配生成任务恢复暂时失败")
        await asyncio.sleep(10)
