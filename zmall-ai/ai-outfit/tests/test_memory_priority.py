import unittest
from unittest.mock import AsyncMock, Mock, patch

from app.services.agent_service import AgentService
from app.tools.nodes import _enforce_explicit_color_selection
from shared.memory_policy import within_purchase_budget


class MemoryPriorityTest(unittest.IsolatedAsyncioTestCase):
    async def test_first_round_note_overrides_saved_style_for_this_task_only(self):
        service = AgentService(Mock())
        service._persist_user_preference = AsyncMock()
        preference = {"like_styles": ["街头"], "dislike_styles": ["通勤风格"]}
        styles, blocked = await service._initial_styles(7, preference, [], "这次想穿通勤，今天不要街头")
        self.assertEqual(styles, ["通勤风格"])
        self.assertEqual(blocked, ["街头"])
        service._persist_user_preference.assert_not_awaited()
        self.assertEqual(await service._initial_styles(7, preference, [], "面试"), (["街头"], ["通勤风格"]))

    async def test_mixed_feedback_changes_only_long_term_budget(self):
        service = AgentService(Mock())
        service._persist_user_preference = AsyncMock()
        budget = await service._apply_feedback_preferences(
            7, {"dislike_colors": ["red"]}, "今天不要红色，以后整套预算控制在300元以内", None,
        )
        self.assertEqual(budget.maximum, 30000)
        service._persist_user_preference.assert_awaited_once_with(
            user_id=7, dislike_colors=None, like_styles=None, dislike_styles=None, preferred_price_range=[0, 30000],
        )

    async def test_adoption_preserves_scene_and_only_remembers_on_request(self):
        outfit = {"items": [{"itemId": 5, "styleTags": ["商务"]}]}
        state = {"scene_desc": "面试", "style_tags": ["推断标签"]}
        for feedback, expected in (("采纳", []), ("采纳，记住这种风格", ["商务"]),
                                   ("采纳，不要记住这种风格", []),
                                   ("采纳，以后不喜欢商务，记住这种风格", [])):
            payload = AgentService._accepted_memory_payload(outfit, state, "2026-01-01", feedback)
            self.assertEqual(payload["remembered"], expected)
            self.assertEqual(payload["scene"], "面试")
            self.assertEqual(payload["items"], [{"itemId": 5}])
            self.assertEqual(payload["styles"], ["商务"])

    async def test_direct_accept_stops_when_feedback_or_erasure_wins(self):
        lock = AsyncMock()
        lock.__aenter__.return_value = True
        for existing, code in (({"accepted": True}, "FINISHED"), (None, "ACCOUNT_ERASED")):
            service = AgentService(Mock())
            service.acceptance_outbox = AsyncMock()
            service.acceptance_outbox.receipt.side_effect = [None, existing]
            service.acceptance_outbox.enqueue.return_value = None
            service._load_state = AsyncMock(return_value={"final_outfits": [{"resultUrl": "selected.png"}]})
            service._save_state = AsyncMock()
            with patch("app.services.agent_service.DistributedLock", return_value=lock), \
                    patch("app.services.agent_service.get_java_client", new_callable=AsyncMock) as java:
                _, _, actual = await service.accept("task", 7, 0, "cart")
            self.assertEqual(actual, code)
            java.assert_not_awaited()
            service._save_state.assert_not_awaited()

    def test_budget_counts_cart_even_when_preselected(self):
        items = [{"source": "wardrobe", "price": 20000}, {"source": "cart", "isWardrobePicked": True, "price": 25000}]
        self.assertTrue(within_purchase_budget(items, 30000))
        self.assertFalse(within_purchase_budget(items, 24999))
        self.assertFalse(within_purchase_budget([{"source": "cart"}], 30000))

    def test_no_color_match_returns_no_selection(self):
        result = _enforce_explicit_color_selection(
            [{"outfit_idx": 0}], [{"items": [{"color": "蓝色"}]}], ["red"],
        )
        self.assertEqual(result, [])
