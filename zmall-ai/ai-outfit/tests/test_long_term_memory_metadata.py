import unittest
import asyncio
from datetime import datetime
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, Mock, patch
from qdrant_client import QdrantClient
from app.mq.user_behavior_consumer import UserBehaviorMqConsumer
from app.tools.agent_tools import ToolExecutor

from app.services.agent_service import AgentService
from app.services.profile_service import ProfileService
from shared.memory_policy import durable_style_changes, should_persist_preference
from shared.qdrant_client.user_behavior import UserBehaviorIndexer
from shared.qdrant_client.user_episode import UserEpisodeStore
from shared.qdrant_client.user_preference import (
    COLLECTION_USER_PREFERENCE, UserPreferenceReader, UserPreferenceUpdater,
)


class _FakeQdrant:
    def __init__(self):
        self.points = {}
        self.last_upsert = None
        self.payload_updates = []

    def retrieve(self, collection_name, ids, with_payload, with_vectors):
        point = self.points.get(str(ids[0]))
        return [point] if point else []

    def upsert(self, collection_name, points):
        self.last_upsert = points[0]
        self.points[str(points[0].id)] = SimpleNamespace(
            id=points[0].id,
            payload=points[0].payload,
            vector=points[0].vector,
        )

    def scroll(self, collection_name, scroll_filter=None, limit=100,
               offset=None, with_payload=True, with_vectors=False):
        start = offset or 0
        page = list(self.points.values())[start:start + limit]
        return page, start + limit if start + limit < len(self.points) else None

    def set_payload(self, collection_name, payload, points):
        self.payload_updates.append((collection_name, payload, points))
        for point_id in points:
            point = self.points[str(point_id)]
            point.payload.update(payload)

    def get_collections(self):
        return SimpleNamespace(collections=[SimpleNamespace(name="zmall_user_behavior")])


class _FakeWrapper:
    def __init__(self, client):
        self.client = client

    def get_client(self):
        return self.client


class LongTermMemoryMetadataTests(unittest.TestCase):
    def test_style_directions_follow_each_clause_even_without_model_tags(self):
        self.assertEqual(durable_style_changes({}, "以后喜欢简约和清新，今天不要简约，以后不太喜欢通勤"),
                         (["简约", "清新"], ["通勤"]))
        self.assertEqual(durable_style_changes({}, "以后别多推荐复古风"), ([], ["复古"]))

    def test_feedback_switches_style_polarity_across_sessions_and_keeps_history(self):
        client = QdrantClient(":memory:")
        self.addCleanup(client.close)
        wrapper = _FakeWrapper(client)
        updater = UserPreferenceUpdater(wrapper)
        updater.ensure_collection()
        reader = UserPreferenceReader(wrapper)
        with patch("app.services.agent_service.get_user_preference_updater", AsyncMock(return_value=updater)):
            def feedback(text, parsed):
                service = AgentService(Mock())
                service.preference_outbox = AsyncMock()
                async def apply_queued_change(user_id, operation_id, changes, created_at):
                    await updater.apply_preference_event(user_id, operation_id, created_at, changes)
                    return {"operationId": operation_id}
                service.preference_outbox.enqueue_change.side_effect = apply_queued_change
                asyncio.run(service._apply_feedback_preferences(7, parsed, text, None))
                return reader.get_preference(7)

            pref = feedback("以后不喜欢通勤风", {"dislike_styles": ["通勤风"]})
            self.assertEqual(pref["dislike_styles"], ["通勤风"])
            parsed = {}
            pref = feedback("这次想穿通勤", parsed)
            self.assertEqual(parsed["want_style_tags"], ["通勤"])
            self.assertEqual(pref["dislike_styles"], ["通勤风"])
            pref = feedback("以前不喜欢通勤，以后记住我喜欢通勤", {"dislike_styles": ["通勤"]})
            self.assertEqual((pref["like_styles"], pref["dislike_styles"]), (["通勤"], []))
            pref = feedback("以后不要再推荐通勤风格", {"want_style_tags": ["通勤风格"]})
            self.assertEqual((pref["like_styles"], pref["dislike_styles"]), ([], ["通勤风格"]))
            for text in ["不想记住我喜欢通勤", "这次我喜欢通勤"]:
                self.assertEqual(feedback(text, {})["dislike_styles"], ["通勤风格"])
        records = client.retrieve(COLLECTION_USER_PREFERENCE, [7])[0].payload["memory_records"]
        self.assertEqual([r["status"] for r in records], ["superseded", "superseded", "active"])
        self.assertEqual([r["supersedes"] for r in records[1:]], [r["memory_id"] for r in records[:-1]])

    def test_old_conflicting_style_records_have_one_winner_and_repair_on_write(self):
        client = _FakeQdrant()
        wrapper = _FakeWrapper(client)
        reader = UserPreferenceReader(wrapper)
        updater = UserPreferenceUpdater(wrapper)
        client.points["7"] = SimpleNamespace(payload={"like_styles": ["通勤"], "dislike_styles": ["通勤风"]})
        self.assertEqual(reader.get_preference(7)["like_styles"], [])
        client.points["7"].payload = {"memory_records": [
            {"kind": "like_style", "value": "通勤", "timestamp": "2026-02-01"},
            {"kind": "dislike_style", "value": "通勤风格", "timestamp": "2026-01-01"},
        ]}
        pref = reader.get_preference(7)
        self.assertEqual((pref["like_styles"], pref["dislike_styles"]), (["通勤"], []))
        self.assertTrue(updater._upsert_inner(7, ["黑色"], None, None, None))
        self.assertEqual(client.last_upsert.payload["memory_records"][1]["status"], "superseded")

    def test_task_scoped_feedback_does_not_become_long_term_preference(self):
        self.assertFalse(should_persist_preference("这次不要红色"))
        self.assertTrue(should_persist_preference("以后少推荐这件"))
        self.assertTrue(should_persist_preference("以后都不要红色"))
        self.assertTrue(should_persist_preference("任意文本", explicit_user_field=True))

    def test_task_feedback_cannot_trigger_model_proposed_correction(self):
        self.assertFalse(should_persist_preference("这次不要红色", explicit_user_field=True))
        result = asyncio.run(ToolExecutor(7)._update_user_preference({
            "corrections": [{"memory_type": "behavior", "item_id": 11}]
        }))
        self.assertFalse(result["persisted"])

    def test_behavior_delivery_decisions(self):
        for acquired, erased, indexed, ack in [
            (False, False, True, False), (True, False, False, False),
            (True, True, False, True), (True, False, True, True),
        ]:
            with self.subTest(acquired=acquired, erased=erased, indexed=indexed):
                consumer = UserBehaviorMqConsumer(None)
                consumer._indexer = Mock()
                consumer._indexer.index_behavior.return_value = indexed
                redis = AsyncMock()
                redis.exists.return_value = erased
                redis.get.return_value = None
                lock = MagicMock()
                lock.__aenter__.return_value = acquired
                channel = Mock()
                with patch("app.api.deps.get_redis", AsyncMock(return_value=redis)), patch(
                    "shared.distributed_lock.DistributedLock", return_value=lock
                ), patch.object(consumer, "_process_message", side_effect=lambda _: asyncio.run(
                    consumer._index_behavior_if_account_active(7, {})
                )), patch("app.mq.user_behavior_consumer.time.sleep"):
                    consumer._on_message(channel, SimpleNamespace(delivery_tag=1, routing_key="test"),
                                         None, b'{"userId":7,"itemId":11}')
                self.assertEqual(channel.basic_ack.called, ack)
                self.assertEqual(channel.basic_nack.called, not ack)
                if erased:
                    consumer._indexer.index_behavior.assert_not_called()

    def test_failed_preference_read_preserves_profile_and_retries(self):
        client = _FakeQdrant()
        updater = UserPreferenceUpdater(_FakeWrapper(client))
        self.assertTrue(updater._upsert_inner(7, ["红色"], None, None, None))
        original = client.last_upsert
        with patch.object(client, "retrieve", side_effect=TimeoutError) as read:
            self.assertFalse(updater._upsert_inner(7, None, None, ["通勤"], None))
            self.assertEqual(read.call_count, 2)
            self.assertIs(client.last_upsert, original)
        with patch.object(client, "retrieve", side_effect=[TimeoutError(), [original]]):
            self.assertTrue(updater._upsert_inner(7, None, None, ["通勤"], None))
        self.assertEqual(client.last_upsert.payload["dislike_colors"], ["红色"])

    def test_recent_episode_from_later_page_wins_for_same_task(self):
        client = _FakeQdrant()
        for n in range(132):
            client.points[n] = SimpleNamespace(id=n, payload={
                "task_id": str(n % 2), "timestamp": f"2026-11-22T00:00:00.{n:06d}"})
        recent = UserEpisodeStore(_FakeWrapper(client)).get_recent_episodes(7, 2)
        self.assertEqual([e["memory_id"] for e in recent], ["131", "130"])

    def test_event_recall_filters_irrelevant_history(self):
        episodes = [
            {
                "task_id": "old-formal",
                "style_tags": ["正式"],
                "scene_desc": "商务通勤",
                "season": "winter",
                "accepted_items": [{"category": "上衣"}],
            },
            {
                "task_id": "relevant-casual",
                "style_tags": ["休闲"],
                "scene_desc": "日常出门",
                "season": "summer",
                "accepted_items": [{"category": "下装"}],
            },
        ]

        result = AgentService._filter_relevant_episodes(
            episodes,
            style_tags=["休闲"],
            scene_desc="日常出门",
            season="summer",
            categories=["下装"],
        )

        self.assertEqual([item["task_id"] for item in result], ["relevant-casual"])

    def test_recall_ranks_before_limiting_and_allows_empty(self):
        client = _FakeQdrant()
        for day in range(1, 12):
            client.points[day] = SimpleNamespace(id=day, payload={
                "task_id": str(day), "scene_desc": "工作面试" if day <= 2 else "周末散步",
                "timestamp": f"2026-11-{day:02d}", "season": "winter"})
        store = UserEpisodeStore(_FakeWrapper(client))
        with patch("app.services.agent_service.get_user_episode_store", AsyncMock(return_value=store)), patch(
            "app.services.memory_management.get_personalization_enabled", AsyncMock(return_value=True)
        ):
            recall = AgentService(redis=AsyncMock())._load_recent_episodes
            matches = asyncio.run(recall(7, scene_desc="明天去面试", season="winter"))
            self.assertEqual([e["task_id"] for e in matches], ["2", "1"])
            self.assertEqual(asyncio.run(recall(7, scene_desc="婚礼", season="winter")), [])

    def test_behavior_memory_has_auditable_metadata(self):
        client = _FakeQdrant()
        indexer = UserBehaviorIndexer(_FakeWrapper(client))

        self.assertTrue(indexer.index_behavior(
            user_id=7,
            item_id=11,
            behavior_type="CART_ADD",
            timestamp="2026-09-18T10:00:00",
            category="下装",
            vector=[0.1, 0.2],
        ))

        payload = client.last_upsert.payload
        self.assertEqual(payload["memory_id"], client.last_upsert.id)
        self.assertEqual(payload["source"], "mq:user_behavior")
        self.assertEqual(payload["confidence"], 1.0)
        self.assertEqual(payload["status"], "active")

        self.assertTrue(indexer.supersede_memory(7, client.last_upsert.id, "用户否认该行为"))
        self.assertTrue(indexer.index_behavior(7, 11, "CART_ADD", "2026-09-18T10:00:00"))
        self.assertEqual(client.last_upsert.payload["status"], "superseded")

    def test_behavior_memories_can_be_superseded_by_item(self):
        client = _FakeQdrant()
        indexer = UserBehaviorIndexer(_FakeWrapper(client))
        client.points["behavior-1"] = SimpleNamespace(
            id="behavior-1",
            payload={"user_id": 7, "item_id": 11, "status": "active"},
            vector=[0.0],
        )

        self.assertEqual(indexer.supersede_by_item(7, 11, "用户不喜欢该商品"), 1)
        self.assertEqual(client.points["behavior-1"].payload["status"], "superseded")

    def test_superseded_preference_is_not_recalled_and_replacement_is_active(self):
        client = _FakeQdrant()
        updater = UserPreferenceUpdater(_FakeWrapper(client))
        reader = UserPreferenceReader(_FakeWrapper(client))

        self.assertTrue(updater._upsert_inner(7, ["红色"], None, None, None))
        old_memory = client.last_upsert.payload["memory_records"][0]

        self.assertTrue(
            updater._correct_inner(
                7,
                old_memory["memory_id"],
                {"kind": "dislike_color", "value": "黑色"},
                "user correction",
            )
        )

        active_payload = client.last_upsert.payload
        old = next(m for m in active_payload["memory_records"]
                   if m["memory_id"] == old_memory["memory_id"])
        replacement = next(m for m in active_payload["memory_records"]
                           if m.get("supersedes") == old_memory["memory_id"])
        self.assertEqual(old["status"], "superseded")
        self.assertEqual(replacement["status"], "active")
        self.assertEqual(reader.get_preference(7)["dislike_colors"], ["黑色"])

    def test_preference_can_be_corrected_by_old_value_without_memory_id(self):
        client = _FakeQdrant()
        updater = UserPreferenceUpdater(_FakeWrapper(client))
        reader = UserPreferenceReader(_FakeWrapper(client))

        self.assertTrue(updater._upsert_inner(7, ["红色"], None, None, None))
        self.assertTrue(asyncio.run(updater.correct_preference_by_value(
            7,
            "dislike_color",
            "红色",
            {"kind": "like_style", "value": "简约"},
            "用户更正偏好",
        )))

        preference = reader.get_preference(7)
        self.assertEqual(preference["dislike_colors"], [])
        self.assertEqual(preference["like_styles"], ["简约"])

    def test_invalid_preference_replacement_does_not_supersede_old_memory(self):
        client = _FakeQdrant()
        updater = UserPreferenceUpdater(_FakeWrapper(client))
        reader = UserPreferenceReader(_FakeWrapper(client))

        self.assertTrue(updater._upsert_inner(7, ["红色"], None, None, None))
        old_memory = client.last_upsert.payload["memory_records"][0]

        self.assertFalse(updater._correct_inner(
            7,
            old_memory["memory_id"],
            {"kind": "dislike_color"},
            "invalid replacement",
        ))

        active = reader.get_preference(7)
        self.assertEqual(active["dislike_colors"], ["红色"])
        old = next(m for m in client.last_upsert.payload["memory_records"]
                   if m["memory_id"] == old_memory["memory_id"])
        self.assertEqual(old["status"], "active")

    def test_invalid_value_replacement_does_not_supersede_old_memory(self):
        client = _FakeQdrant()
        updater = UserPreferenceUpdater(_FakeWrapper(client))
        reader = UserPreferenceReader(_FakeWrapper(client))

        self.assertTrue(updater._upsert_inner(7, ["红色"], None, None, None))
        self.assertFalse(asyncio.run(updater.correct_preference_by_value(
            7,
            "dislike_color",
            "红色",
            {"kind": "dislike_color"},
            "invalid replacement",
        )))

        self.assertEqual(reader.get_preference(7)["dislike_colors"], ["红色"])

    def test_explicit_dislike_color_is_removed_from_profile_top_colors(self):
        client = _FakeQdrant()
        client.points["active"] = SimpleNamespace(
            id="active",
            payload={
                "user_id": 7, "type": "CART_ADD", "timestamp": datetime.now().isoformat(),
                "style_tags": ["休闲"], "color": "黑色", "price": 100,
                "status": "active", "confidence": 1.0, "is_cross_gender": False,
            },
            vector=[1.0, 0.0],
        )
        client.points["7"] = SimpleNamespace(
            id="7",
            payload={
                "user_id": 7,
                "memory_records": [{
                    "memory_id": "pref-black",
                    "kind": "dislike_color",
                    "value": "黑色",
                    "status": "active",
                    "confidence": 1.0,
                }],
                "last_updated": "2026-09-18T10:00:00",
            },
            vector=[0.0],
        )
        service = ProfileService(_FakeWrapper(client), _FakeWrapper(client))

        result = service._aggregate_profile(7)

        self.assertNotIn("黑色", result["top_colors"])

    def test_profile_aggregation_ignores_superseded_behavior(self):
        client = _FakeQdrant()
        client.points["active"] = SimpleNamespace(
            id="active",
            payload={
                "user_id": 7, "type": "CART_ADD", "timestamp": datetime.now().isoformat(),
                "style_tags": ["休闲"], "color": "黑色", "price": 100,
                "status": "active", "confidence": 1.0, "is_cross_gender": False,
            },
            vector=[1.0, 0.0],
        )
        client.points["old"] = SimpleNamespace(
            id="old",
            payload={
                "user_id": 7, "type": "CART_ADD", "timestamp": datetime.now().isoformat(),
                "style_tags": ["正式"], "color": "红色", "price": 999,
                "status": "superseded", "confidence": 1.0, "is_cross_gender": False,
            },
            vector=[0.0, 1.0],
        )
        service = ProfileService(_FakeWrapper(client), _FakeWrapper(client))

        result = service._aggregate_from_qdrant_behavior(7)

        self.assertEqual(result["signal_count"], 1)
        self.assertEqual(result["color_counter"]["黑色"], 1.5)
        self.assertNotIn("红色", result["color_counter"])

    def test_episode_recall_ignores_superseded_memory(self):
        client = _FakeQdrant()
        store = UserEpisodeStore(_FakeWrapper(client))
        client.points["active"] = SimpleNamespace(
            id="active",
            payload={
                "user_id": 7, "task_id": "task-new", "accepted_items": [],
                "style_tags": ["休闲"], "timestamp": "2026-09-18T10:00:00",
                "source": "user_accept", "confidence": 1.0, "status": "active",
            },
            vector=[0.0],
        )
        client.points["old"] = SimpleNamespace(
            id="old",
            payload={
                "user_id": 7, "task_id": "task-old", "accepted_items": [],
                "style_tags": ["正式"], "timestamp": "2026-09-17T10:00:00",
                "source": "user_accept", "confidence": 1.0, "status": "superseded",
            },
            vector=[0.0],
        )

        episodes = store.get_recent_episodes(7)

        self.assertEqual([e["task_id"] for e in episodes], ["task-new"])

    def test_episode_memory_can_be_superseded_without_delete(self):
        client = _FakeQdrant()
        store = UserEpisodeStore(_FakeWrapper(client))

        self.assertTrue(store.add_episode(7, "task-1", [], ["休闲"], None, None))
        memory_id = client.last_upsert.id
        self.assertTrue(store.supersede_memory(7, memory_id, "用户撤回采纳"))
        self.assertEqual(client.points[str(memory_id)].payload["status"], "superseded")

    def test_episode_memory_can_be_superseded_by_task(self):
        client = _FakeQdrant()
        store = UserEpisodeStore(_FakeWrapper(client))

        self.assertTrue(store.add_episode(7, "task-1", [], ["休闲"], None, None))
        self.assertTrue(store.supersede_by_task(7, "task-1", "用户撤回采纳"))
        memory_id = client.last_upsert.id
        self.assertEqual(client.points[str(memory_id)].payload["status"], "superseded")


if __name__ == "__main__":
    unittest.main()
