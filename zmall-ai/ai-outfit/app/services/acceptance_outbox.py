"""Persistent delivery of user-approved outfit memories, independent of task expiry."""
import asyncio
import json
import logging
import time
from uuid import uuid4

from app.services.generation_recovery import GenerationRecovery, active_run
from shared.qdrant_client.user_memory import ERASED_USER_KEY_PREFIX

logger = logging.getLogger(__name__)

_DUE = "outfit:memory:due"
_PREFIX = "outfit:memory:user:"
_MAX_ATTEMPTS = 4
_LEASE = 90

# A receipt and its queue entry are created together. A terminal task can be
# published in the same operation, before any external memory write is tried.
_ENQUEUE = """
if redis.call('EXISTS', KEYS[3]) == 1 then return nil end
if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 1 then return nil end
if ARGV[7] then
  if redis.call('GET', KEYS[6]) ~= ARGV[7] then return nil end
  redis.call('HSET', KEYS[5], 'decision', 'SUCCESS')
  redis.call('DEL', KEYS[6])
end
redis.call('HSET', KEYS[1], ARGV[1], ARGV[3])
redis.call('ZADD', KEYS[2], ARGV[4], ARGV[2])
if ARGV[5] ~= '' then redis.call('SET', KEYS[4], ARGV[5], 'EX', ARGV[6]) end
return ARGV[3]
"""

_CLAIM = """
local raw = redis.call('HGET', KEYS[1], ARGV[1])
if not raw or redis.call('EXISTS', KEYS[3]) == 1 then return nil end
local job = cjson.decode(raw)
local due = tonumber(redis.call('ZSCORE', KEYS[2], ARGV[2]))
if job.status ~= 'pending' or not due or due > tonumber(ARGV[3]) then return nil end
if job.attempts >= tonumber(ARGV[6]) then
  job.status = 'failed'
  redis.call('HSET', KEYS[1], ARGV[1], cjson.encode(job))
  redis.call('ZREM', KEYS[2], ARGV[2])
  return nil
end
job.attempts = job.attempts + 1
job.token = ARGV[5]
redis.call('ZADD', KEYS[2], ARGV[4], ARGV[2])
redis.call('HSET', KEYS[1], ARGV[1], cjson.encode(job))
return cjson.encode(job)
"""

_FINISH = """
local raw = redis.call('HGET', KEYS[1], ARGV[1])
if not raw or redis.call('EXISTS', KEYS[3]) == 1 then return end
local job = cjson.decode(raw)
if job.token ~= ARGV[3] then return end
job.token = nil
job.status = ARGV[4]
if job.status == 'synced' then job.payload = nil end
redis.call('HSET', KEYS[1], ARGV[1], cjson.encode(job))
if job.status == 'pending' then
  redis.call('ZADD', KEYS[2], ARGV[5], ARGV[2])
else
  redis.call('ZREM', KEYS[2], ARGV[2])
end
"""

_RETRY = """
local raw = redis.call('HGET', KEYS[1], ARGV[1])
if not raw or redis.call('EXISTS', KEYS[3]) == 1 then return nil end
local job = cjson.decode(raw)
if job.status == 'failed' then
  job.status = 'pending'
  job.attempts = 0
  job.token = nil
  raw = cjson.encode(job)
  redis.call('HSET', KEYS[1], ARGV[1], raw)
  redis.call('ZADD', KEYS[2], ARGV[3], ARGV[2])
end
return raw
"""

_ERASE = """
for _,task in ipairs(redis.call('HKEYS', KEYS[1])) do
  redis.call('ZREM', KEYS[2], ARGV[1] .. ':' .. task)
end
return redis.call('DEL', KEYS[1])
"""


def _keys(user_id, namespace="outfit:memory"):
    return (namespace + ":user:" + str(user_id), namespace + ":due", ERASED_USER_KEY_PREFIX + str(user_id))


def _receipt(raw):
    if not raw:
        return None
    job = json.loads(raw)
    receipt = {**job["receipt"], "memorySyncStatus": job["status"]}
    # Legacy cart receipts recorded acceptance before cart completion was tracked.
    # Require an idempotent confirmation instead of declaring the old request synced.
    if receipt.get("acceptedAction") == "cart":
        receipt.setdefault("cartSyncStatus", "pending")
    return receipt


async def erase_receipts(redis, user_id):
    for namespace in ("outfit:memory", "preference:memory"):
        await redis.eval(_ERASE, 2, *_keys(user_id, namespace)[:2], user_id)
    await redis.delete(f"preference:memory:index:{user_id}")


_CART_STATUS = """
if redis.call('exists', KEYS[2]) == 1 then return 0 end
local raw = redis.call('hget', KEYS[1], ARGV[1])
if not raw then return 0 end
local job = cjson.decode(raw)
if job.receipt.acceptedAction ~= 'cart' then return 0 end
job.receipt.cartSyncStatus = ARGV[2]
redis.call('hset', KEYS[1], ARGV[1], cjson.encode(job))
return 1
"""


class AcceptanceOutbox:
    def __init__(self, redis, write, namespace="outfit:memory"):
        self.redis = redis
        self.write = write
        self.namespace = namespace

    def keys(self, user_id):
        return _keys(user_id, self.namespace)

    async def enqueue(self, user_id, task_id, payload, receipt, status_key, status_json, ttl):
        # Keep payload as a JSON string: Redis Lua cjson turns empty arrays into objects.
        job = dict(payload=json.dumps(payload, ensure_ascii=False), receipt=receipt,
                   status="pending", attempts=0)
        keys = (*self.keys(user_id), status_key)
        args = (task_id, f"{user_id}:{task_id}", json.dumps(job), time.time(), status_json, ttl)
        if self.namespace == "outfit:memory" and active_run.get():
            keys += GenerationRecovery.keys(task_id)[:2]
            args += (active_run.get(),)
        raw = await self.redis.eval(_ENQUEUE, len(keys), *keys, *args)
        return _receipt(raw)

    async def receipt(self, user_id, task_id):
        return _receipt(await self.redis.hget(self.keys(user_id)[0], task_id))

    async def set_cart_sync_status(self, user_id, task_id, status):
        if status not in ("pending", "synced"):
            raise ValueError("Invalid cart synchronization status")
        keys = self.keys(user_id)
        return bool(await self.redis.eval(_CART_STATUS, 2, keys[0], keys[2], task_id, status))

    async def retry(self, user_id, task_id):
        return _receipt(await self.redis.eval(_RETRY, 3, *self.keys(user_id), task_id,
                                              f"{user_id}:{task_id}", time.time()))

    async def drain(self, member=None):
        members = [member] if member is not None else await self.redis.zrangebyscore(
            self.namespace + ":due", "-inf", time.time(), start=0, num=32)
        for member in members:
            user, task = member.split(":", 1)
            keys = self.keys(user)
            now = time.time()
            token = uuid4().hex
            raw = await self.redis.eval(_CLAIM, 3, *keys, task, member, now, now + _LEASE,
                                        token, _MAX_ATTEMPTS)
            if not raw:
                continue
            job = json.loads(raw)
            try:
                success = await self.write(int(user), task, json.loads(job["payload"]))
            except Exception:
                logger.exception("Accepted outfit memory write failed for task %s", task)
                success = False
            attempts = job["attempts"]
            status = "synced" if success else "failed" if attempts >= _MAX_ATTEMPTS else "pending"
            await self.redis.eval(_FINISH, 3, *keys, task, member, token, status,
                                  time.time() + 2 ** attempts)

async def run_acceptance_worker():
    from app.services.agent_service import get_agent_service

    while True:
        try:
            service = await get_agent_service()
            await service.acceptance_outbox.drain()
            await service.preference_outbox.drain()
        except Exception:
            logger.exception("Could not process outfit memory queue")
        await asyncio.sleep(2)


_PREFERENCE_ENQUEUE = """
if redis.call('EXISTS', KEYS[3]) == 1 then return nil end
if redis.call('HEXISTS', KEYS[1], ARGV[1]) == 1 then return nil end
redis.call('HSET', KEYS[1], ARGV[1], ARGV[3])
redis.call('ZADD', KEYS[2], ARGV[4], ARGV[2])
redis.call('ZADD', KEYS[4], ARGV[4], ARGV[1])
return ARGV[3]
"""


class PreferenceOutbox(AcceptanceOutbox):
    def __init__(self, redis, write):
        super().__init__(redis, write, namespace="preference:memory")

    async def enqueue_change(self, user_id, operation_id, changes, created_at):
        payload = dict(changes=changes, createdAt=created_at)
        receipt = dict(operationId=operation_id, createdAt=created_at,
                       fields=[name for name, value in changes.items() if value is not None])
        job = dict(payload=json.dumps(payload, ensure_ascii=False), receipt=receipt,
                   status="pending", attempts=0)
        raw = await self.redis.eval(_PREFERENCE_ENQUEUE, 4, *self.keys(user_id),
                                    f"preference:memory:index:{user_id}", operation_id,
                                    f"{user_id}:{operation_id}", json.dumps(job), time.time())
        return _receipt(raw)

    async def receipts(self, user_id, offset=0):
        if await self.redis.exists(ERASED_USER_KEY_PREFIX + str(user_id)):
            return {"items": [], "nextOffset": None}
        ids = await self.redis.zrevrange(f"preference:memory:index:{user_id}", offset, offset + 20)
        items = []
        for operation_id in ids[:20]:
            receipt = await self.receipt(user_id, operation_id)
            if receipt:
                items.append(receipt)
        return {"items": items, "nextOffset": offset + 20 if len(ids) > 20 else None}
