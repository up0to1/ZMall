"""Exercise both acceptance workflows against disposable Redis and Qdrant."""
import json
import os
import unittest
from unittest.mock import AsyncMock, patch
from uuid import uuid4

from app.api.deps import get_redis, get_user_episode_store, get_user_preference_reader, get_user_preference_updater
from app.core.config import settings
from app.services.agent_service import AgentService, TASK_STATUS_PREFIX


@unittest.skipUnless(os.getenv("ZMALL_TEST_ACCEPT_STORAGE") == "1", "requires disposable stores")
class AcceptanceStorageTest(unittest.IsolatedAsyncioTestCase):
    async def test_both_entry_points_record_the_selected_outfit(self):
        self.assertEqual((settings.redis_host, settings.qdrant_host), ("erasure-redis", "erasure-qdrant"))
        redis = await get_redis()
        self.addAsyncCleanup(redis.aclose)
        episodes = await get_user_episode_store()
        updater = await get_user_preference_updater()
        reader = await get_user_preference_reader()
        episodes.ensure_collection()
        updater.ensure_collection()
        service = AgentService(redis)
        for product, remember in ((True, False), (False, False), (True, True), (False, True)):
            user = 800 + int(product) + 2 * int(remember)
            task = str(uuid4())
            state = {"scene_desc": "面试", "final_outfits": [
                {"items": [{"itemId": 101}]},
                {"items": [{"itemId": 202, "styleTags": ["简约"]}]},
            ]}
            parser = AsyncMock()
            parser.parse_feedback.return_value = {"action": "accept"}
            kwargs = dict(task_id=task, user_id=user, prev_state=state, outfit_index=1,
                          feedback="采纳，记住这种风格" if remember else "采纳",
                          item_index=None, dislike_colors=None, dislike_item_ids=None,
                          retry_vton_item_ids=None, note=None, new_round=2)
            with patch("app.services.agent_service.get_llm_client", AsyncMock(return_value=parser)):
                if product:
                    await service._async_feedback_product(**kwargs)
                else:
                    await service._async_feedback(**kwargs, want_style_tags=None)
            self.assertTrue(json.loads(await redis.get(TASK_STATUS_PREFIX + task))["accepted"])
            result = await service.get_task_result(task, user)
            self.assertEqual(result["memorySyncStatus"], "pending")
            self.assertEqual(result["outfits"][result["outfitIndex"]]["items"][0]["itemId"], 202)
            # A fresh service instance simulates loss of all in-process state.
            await AgentService(redis).acceptance_outbox.drain()
            self.assertEqual((await service.get_task_result(task, user))["memorySyncStatus"], "synced")
            history = episodes.get_recent_episodes(user)
            self.assertEqual(len(history), 1)
            self.assertEqual((history[0]["scene_desc"], history[0]["accepted_items"][0]["itemId"]), ("面试", 202))
            self.assertEqual((reader.get_preference(user) or {}).get("like_styles", []), ["简约"] if remember else [])

        # Leave a partial write (episode succeeded, preference failed), replay
        # four attempts across fresh workers, then retry manually after recovery.
        from app.services.acceptance_outbox import _DUE, erase_receipts
        user = 810
        task = str(uuid4())
        receipt = dict(taskId=task, userId=user, accepted=True, finished=True, status="SUCCESS", outfitIndex=1)
        payload = service._accepted_memory_payload(
            state["final_outfits"][1], state, "2026-01-01T10:00:00", "采纳，记住这种风格",
        )
        member = f"{user}:{task}"
        outbox = service.acceptance_outbox
        await outbox.enqueue(user, task, payload, receipt, TASK_STATUS_PREFIX + task, json.dumps(receipt), 3600)
        self.assertIsNone(await outbox.enqueue(user, task, {}, {**receipt, "outfitIndex": 0},
                                               TASK_STATUS_PREFIX + task, "", 3600))
        self.assertIsNone(await outbox.retry(user + 1, task))
        with patch.object(updater, "remember_accepted_styles", AsyncMock(return_value=False)) as write:
            for _ in range(4):
                await redis.zadd(_DUE, {member: 0})
                await AgentService(redis).acceptance_outbox.drain()
            await outbox.drain()
            self.assertEqual(write.await_count, 4)
        result = await service.get_task_result(task, user)
        self.assertTrue(result["accepted"])
        self.assertEqual((result["memorySyncStatus"], result["outfitIndex"]), ("failed", 1))
        self.assertTrue(await updater.upsert_preference(user, dislike_styles=["简约"]))
        self.assertEqual((await outbox.retry(user, task))["memorySyncStatus"], "pending")
        await outbox.drain()
        self.assertEqual((await outbox.retry(user, task))["memorySyncStatus"], "synced")
        self.assertEqual(len(episodes.get_recent_episodes(user)), 1)
        self.assertEqual(reader.get_preference(user)["like_styles"], [])
        self.assertEqual(reader.get_preference(user)["dislike_styles"], ["简约"])
        # A negative instruction attached to acceptance is durable too, including after replay.
        later = service._accepted_memory_payload(
            state["final_outfits"][1], state, "2026-02-01T10:00:00", "采纳，以后不喜欢通勤风",
        )
        other_task = str(uuid4())
        self.assertTrue(await service._write_accepted_memory(user, other_task, later))
        self.assertTrue(await service._write_accepted_memory(user, other_task, later))
        self.assertCountEqual(reader.get_preference(user)["dislike_styles"], ["简约", "通勤"])
        await redis.set(f"account:erased:{user}", "1")
        await erase_receipts(redis, user)
        self.assertIsNone(await outbox.retry(user, task))
        self.assertIsNone(await outbox.enqueue(user, task, payload, receipt, TASK_STATUS_PREFIX + task, json.dumps(receipt), 3600))
