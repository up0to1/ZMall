import copy
import json
import unittest
from unittest.mock import AsyncMock

from app.services.acceptance_outbox import PreferenceOutbox
from app.services.generation_recovery import active_run
from shared.qdrant_client.user_preference import UserPreferenceUpdater, _preference_fields


class PreferenceEventTest(unittest.TestCase):
    def setUp(self):
        self.payload = {}
        self.updater = UserPreferenceUpdater.__new__(UserPreferenceUpdater)
        self.updater._read_existing = lambda user: copy.deepcopy(self.payload)

        def save(user, records):
            self.payload = {"memory_records": copy.deepcopy(records), **_preference_fields(records)}

        self.updater._write_records = save

    def apply(self, operation, time, **changes):
        self.assertTrue(self.updater._apply_preference_event_inner(42, operation, time, changes))

    def test_delayed_budget_cannot_replace_newer_budget(self):
        self.apply("new", "2026-12-07T12:00:00", preferred_price_range=[0, 50000])
        self.apply("old", "2026-12-07T11:00:00", preferred_price_range=[0, 30000])
        self.assertEqual(self.payload["preferred_price_range"], [0, 50000])
        self.apply("new", "2026-12-07T12:00:00", preferred_price_range=[0, 50000])
        self.assertEqual(len(self.payload["memory_records"]), 1)

    def test_withdrawal_prevents_old_budget_resurrection(self):
        self.apply("old", "2026-12-07T11:00:00", preferred_price_range=[0, 30000])
        self.apply("forget", "2026-12-07T12:00:00", preferred_price_range=[])
        self.apply("old", "2026-12-07T11:00:00", preferred_price_range=[0, 30000])
        self.assertEqual(self.payload["preferred_price_range"], [])
        self.assertEqual(len(self.payload["memory_records"]), 2)

    def test_delayed_style_cannot_reverse_newer_explicit_choice(self):
        self.apply("new", "2026-12-07T12:00:00", dislike_styles=["通勤风"])
        self.apply("old", "2026-12-07T11:00:00", like_styles=["通勤"])
        self.assertEqual(self.payload["like_styles"], [])
        self.assertEqual(self.payload["dislike_styles"], ["通勤风"])

    def test_distinct_fields_from_older_event_can_still_be_saved(self):
        self.apply("new", "2026-12-07T12:00:00", like_styles=["通勤"])
        self.apply("old", "2026-12-07T11:00:00", dislike_colors=["red"])
        self.assertEqual(self.payload["dislike_colors"], ["red"])
        self.assertEqual(self.payload["like_styles"], ["通勤"])


class PreferenceQueueTest(unittest.IsolatedAsyncioTestCase):
    async def test_preference_enqueue_cannot_finish_active_generation(self):
        redis = AsyncMock()
        redis.eval.return_value = json.dumps({"receipt": {"operationId": "operation"}, "status": "pending"})
        queue = PreferenceOutbox(redis, AsyncMock())
        token = active_run.set("generation-run")
        try:
            receipt = await queue.enqueue_change(42, "operation", {"preferred_price_range": []}, "2026-12-07")
        finally:
            active_run.reset(token)
        self.assertEqual(receipt["memorySyncStatus"], "pending")
        arguments = redis.eval.call_args.args
        self.assertEqual(arguments[1:6], (4, "preference:memory:user:42", "preference:memory:due",
                                        "account:erased:42", "preference:memory:index:42"))
        self.assertNotIn("generation-run", arguments)

    async def test_immediate_attempt_processes_only_requested_operation(self):
        redis = AsyncMock()
        redis.eval.side_effect = [json.dumps({"payload": json.dumps({"changes": {}}),
                                             "attempts": 1}), None]
        write = AsyncMock(return_value=False)
        queue = PreferenceOutbox(redis, write)
        await queue.drain(member="42:operation")
        redis.zrangebyscore.assert_not_awaited()
        write.assert_awaited_once_with(42, "operation", {"changes": {}})
        self.assertEqual(redis.eval.call_args.args[-2], "pending")
