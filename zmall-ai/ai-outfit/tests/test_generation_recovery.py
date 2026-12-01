import json
import os
import unittest
from unittest.mock import AsyncMock
from uuid import uuid4

from redis.asyncio import Redis

from app.services.generation_recovery import GenerationRecovery


@unittest.skipUnless(os.getenv("OUTFIT_RECOVERY_TEST_REDIS"), "requires isolated Redis")
class GenerationRecoveryTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.redis = Redis.from_url(os.environ["OUTFIT_RECOVERY_TEST_REDIS"], decode_responses=True)
        self.addAsyncCleanup(self.redis.aclose)
        self.task = str(uuid4())
        self.owner = GenerationRecovery(self.redis)
        self.client = AsyncMock()
        self.client.credits_deduct.return_value = {"success": True}
        self.client.credits_rollback.return_value = True
        self.client.credits_confirm.return_value = True
        self.keys = self.owner.keys(self.task)
        self.addAsyncCleanup(self.cleanup_keys)

    async def cleanup_keys(self):
        await self.redis.delete(*self.keys)

    async def deduct(self):
        return await self.owner.deduct(self.client, user_id=7, task_id=self.task,
                                       quota_type="OUTFIT_DIRECT", credits=17, task_type="OUTFIT_DIRECT")

    async def test_crash_before_processing_retries_refund_without_replaying_debit(self):
        await self.deduct()
        restart = GenerationRecovery(self.redis)
        await restart.reconcile(self.client)
        self.client.credits_rollback.assert_not_awaited()
        await self.redis.delete(self.keys[1])
        self.client.credits_rollback.side_effect = [False, True]
        await restart.reconcile(self.client)
        self.assertEqual(json.loads(await self.redis.get(self.keys[2]))["status"], "FAILED")
        self.assertFalse(await self.owner.finish(self.task, "SUCCESS", "{}"))
        self.assertFalse((await self.deduct())["success"])
        await restart.reconcile(self.client)
        await restart.reconcile(self.client)
        self.assertEqual(self.client.credits_rollback.await_count, 2)
        self.assertEqual(self.client.credits_rollback.await_args.kwargs["task_id"],
                         self.client.credits_deduct.await_args.kwargs["task_id"])
        self.client.credits_deduct.assert_awaited_once()
        self.assertFalse(await self.redis.exists(self.keys[0]))

    async def test_restart_confirms_committed_result_and_round_has_distinct_billing_id(self):
        await self.deduct()
        first = self.client.credits_deduct.await_args.kwargs["task_id"]
        await self.owner.processing(self.task, '{"status":"PROCESSING"}')
        self.assertTrue(await self.owner.finish(self.task, "SUCCESS", '{"status":"SUCCESS"}'))
        await GenerationRecovery(self.redis).reconcile(self.client)
        self.client.credits_confirm.assert_awaited_once_with(user_id=7, quota_type="OUTFIT_DIRECT", task_id=first)
        self.client.credits_rollback.assert_not_awaited()
        await self.deduct()
        self.assertNotEqual(first, self.client.credits_deduct.await_args.kwargs["task_id"])

    async def test_accept_commits_credit_decision_with_memory_receipt(self):
        from app.services.acceptance_outbox import AcceptanceOutbox

        await self.deduct()
        outbox = AcceptanceOutbox(self.redis, AsyncMock())
        self.assertIsNotNone(await outbox.enqueue(7, self.task, {}, {"accepted": True},
                                                  self.keys[2], '{"status":"SUCCESS"}', 3600))
        self.assertEqual(await self.redis.hget(self.keys[0], "decision"), "SUCCESS")
        await GenerationRecovery(self.redis).reconcile(self.client)
        self.client.credits_confirm.assert_awaited_once()
        self.client.credits_rollback.assert_not_awaited()
        await self.redis.hdel("outfit:memory:user:7", self.task)
        await self.redis.zrem("outfit:memory:due", "7:" + self.task)
