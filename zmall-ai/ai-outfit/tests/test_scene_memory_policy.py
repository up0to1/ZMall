import unittest
from types import SimpleNamespace
from unittest.mock import Mock

from qdrant_client import QdrantClient

from shared.memory_policy import positive_scene_tags, feedback_budget, should_persist_preference
from shared.qdrant_client.user_episode import UserEpisodeStore


class SceneMemoryPolicyTest(unittest.TestCase):
    def test_refusal_variants_do_not_change_budget_or_style_memory(self):
        for denial in ("不需要", "不希望", "不愿意", "不想让你帮我", "不要"):
            with self.subTest(denial=denial):
                self.assertEqual(feedback_budget(denial + "记住预算300元"), (None, None))
                self.assertFalse(should_persist_preference(denial + "记住这种风格"))
        task, durable = feedback_budget("不需要记住预算300元，这次按200元")
        self.assertEqual(task.maximum, 20000)
        self.assertIsNone(durable)

    def test_only_affirmative_occasions_match(self):
        self.assertEqual(positive_scene_tags("不要通勤，去面试"), ["interview"])
        self.assertEqual(positive_scene_tags("not for work but interview"), ["interview"])
        self.assertEqual(positive_scene_tags("今天不想去海边，参加婚礼"), ["wedding"])
        self.assertEqual(positive_scene_tags("不是去面试而是通勤"), ["work"])
        self.assertEqual(positive_scene_tags("want a weekend outfit"), ["daily"])
        self.assertEqual(positive_scene_tags("want an interview outfit"), ["interview"])

    def test_scene_query_finds_older_match_before_limiting_recent_candidates(self):
        client = QdrantClient(":memory:")
        self.addCleanup(client.close)
        store = UserEpisodeStore(SimpleNamespace(get_client=lambda: client))
        store.ensure_collection()
        self.assertTrue(store.add_episode(7, "interview-old", [], scene_desc="面试",
                                          accepted_at="2026-01-01T00:00:00+00:00"))
        for index in range(140):
            self.assertTrue(store.add_episode(7, "weekend-" + str(index), [], scene_desc="周末",
                                              accepted_at="2026-02-01T00:00:00+00:00"))
        rows = store.get_recent_episodes(7, scene_desc="不要通勤，去面试")
        self.assertEqual([row["task_id"] for row in rows], ["interview-old"])
        self.assertEqual(rows[0]["scene_tags"], ["interview"])

    def test_legacy_fallback_has_fixed_read_bound(self):
        client = Mock()
        client.scroll.side_effect = [RuntimeError("index unavailable"), ([], 128), ([], 256)]
        store = UserEpisodeStore(SimpleNamespace(get_client=lambda: client))
        self.assertEqual(store.get_recent_episodes(7, scene_desc="面试"), [])
        self.assertEqual(client.scroll.call_count, 3)


if __name__ == "__main__":
    unittest.main()
