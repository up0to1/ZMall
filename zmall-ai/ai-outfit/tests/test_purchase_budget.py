import unittest
from unittest.mock import AsyncMock, Mock, patch

from app.services.agent_service import AgentService
from app.services.task_checkpoint import build_task_checkpoint, hydrate_task_checkpoint
from app.tools.nodes import outfit_combination
from shared.memory_policy import (PurchaseBudget, durable_field, feedback_budget, rank_purchase_candidates,
                                  should_persist_preference, within_purchase_budget)
from shared.qdrant_client.user_preference import UserPreferenceReader, UserPreferenceUpdater
from test_long_term_memory_metadata import _FakeQdrant, _FakeWrapper


class PurchaseBudgetTest(unittest.IsolatedAsyncioTestCase):
    async def test_denial_override_withdrawal_and_recall(self):
        store = _FakeWrapper(_FakeQdrant())
        updater = UserPreferenceUpdater(store)
        reader = UserPreferenceReader(store)
        service = AgentService(Mock())
        service.preference_outbox = AsyncMock()
        async def apply_queued_change(user_id, operation_id, changes, created_at):
            await updater.apply_preference_event(user_id, operation_id, created_at, changes)
            return {"operationId": operation_id}
        service.preference_outbox.enqueue_change.side_effect = apply_queued_change
        with patch("app.services.agent_service.get_user_preference_updater", AsyncMock(return_value=updater)):
            async def start(text):
                return await service._initial_budget(7, reader.get_preference(7) or {}, text)

            ceiling = PurchaseBudget(maximum=50000)
            self.assertEqual(await start("以后预算500元"), ceiling)
            self.assertEqual(await start("不要记住预算300元"), ceiling)
            self.assertEqual(await start(None), ceiling)
            self.assertEqual(await start("不要记住预算300元，这次按300元"), PurchaseBudget(maximum=30000))
            self.assertEqual(await start(None), ceiling)
            self.assertEqual(await start("忘掉原预算"), PurchaseBudget())
            self.assertEqual(await start(None), PurchaseBudget())
            self.assertEqual(reader.get_preference(7)["preferred_price_range"], [])

    async def test_durable_floor_range_target_survive_reload_and_checkpoint(self):
        store = _FakeWrapper(_FakeQdrant())
        updater = UserPreferenceUpdater(store)
        reader = UserPreferenceReader(store)
        service = AgentService(Mock())
        service.preference_outbox = AsyncMock()
        async def apply_queued_change(user_id, operation_id, changes, created_at):
            await updater.apply_preference_event(user_id, operation_id, created_at, changes)
            return {"operationId": operation_id}
        service.preference_outbox.enqueue_change.side_effect = apply_queued_change
        with patch("app.services.agent_service.get_user_preference_updater", AsyncMock(return_value=updater)):
            for text, expected in [
                ("以后预算300元以上", PurchaseBudget(minimum=30000)),
                ("以后预算300到500元", PurchaseBudget(30000, 50000)),
                ("以后预算约300元", PurchaseBudget(target=30000)),
            ]:
                self.assertEqual(await service._apply_feedback_preferences(7, {}, text, None), expected)
                self.assertEqual(await service._initial_budget(7, reader.get_preference(7)), expected)
                saved = build_task_checkpoint(expected.state_fields())
                self.assertEqual(PurchaseBudget.from_state(hydrate_task_checkpoint(saved)), expected)

    def test_denied_memory_scope(self):
        for text in ("不想记住这种风格", "不要帮我记住这种风格", "别记住这种风格"):
            self.assertFalse(should_persist_preference(text))
            self.assertFalse(durable_field(("记住这种风格",), text))
        self.assertEqual(feedback_budget("不用记住以后预算300元"), (None, None))
        self.assertEqual(feedback_budget("不要记住这次预算300元"), (None, None))
        self.assertEqual(feedback_budget("以后预算500元，这次按300元"),
                         (PurchaseBudget(maximum=30000), PurchaseBudget(maximum=50000)))

    def test_cart_and_wardrobe_totals_at_inclusive_bounds(self):
        for price, valid in [(29999, False), (30000, True), (50000, True), (50001, False), (None, False)]:
            items = [{"price": 99900, "source": "wardrobe"}, {"price": price, "source": "cart",
                                                           "isWardrobePicked": True}]
            self.assertEqual(within_purchase_budget(items, PurchaseBudget(30000, 50000)), valid)
        soft = PurchaseBudget(target=30000)
        candidates = [{"items": [{"price": p}]} for p in (None, 10000, 32000, 27000)]
        self.assertTrue(all(within_purchase_budget(c["items"], soft) for c in candidates))
        self.assertEqual([c["items"][0]["price"] for c in rank_purchase_candidates(candidates, soft)],
                         [32000, 27000, 10000, None])

    async def test_product_filters_or_ranks_purchase_total_including_main_item(self):
        for budget, expected in [(PurchaseBudget(30000, 35000), [31000]),
                                 (PurchaseBudget(minimum=35000), [43000]),
                                 (PurchaseBudget(target=30000), [31000, 21000, 43000])]:
            state = {"mode": "product", **budget.state_fields(),
                     "_main_item_info": {"id": 1, "price": 20000}, "category_constraints": ["鞋"],
                     "candidate_items_by_category": {"鞋": [{"item_id": i, "price": p}
                                                            for i, p in [(2, 1000), (3, 23000), (4, 11000)]]}}
            with patch("app.tools.nodes.get_java_client", AsyncMock(return_value=AsyncMock())), patch(
                "app.tools.nodes.get_llm_client", AsyncMock(side_effect=RuntimeError("offline"))
            ):
                result = await outfit_combination(state)
            self.assertEqual([sum(it["price"] for it in c["items"]) for c in result["outfit_candidates"]], expected)

    async def test_normal_finds_affordable_combination_beyond_first_fifteen(self):
        categories = ["上衣", "下装"]
        state = {"budget_max": 20000, "category_constraints": categories, "candidate_items_by_category": {}}
        details = []
        for index, category in enumerate(categories):
            items = [{"item_id": 10 * index + n, "category": category, "score": 1 - n / 10} for n in range(1, 6)]
            state["candidate_items_by_category"][category] = items
            details.extend({"id": it["item_id"], "price": 10000 if it is items[-1] else 18000} for it in items)
        java = AsyncMock()
        java.get_items_by_ids.return_value = details
        with patch("app.tools.nodes.get_java_client", AsyncMock(return_value=java)), patch(
            "app.tools.nodes.get_llm_client", AsyncMock(side_effect=RuntimeError("offline"))
        ), patch("app.tools.nodes.settings.price_tool_enabled", False), patch(
            "app.tools.nodes.settings.fashion_trend_tool_enabled", False
        ), patch(
            "app.tools.nodes.settings.trend_tool_enabled", False
        ):
            result = await outfit_combination(state)
        self.assertEqual([it["itemId"] for it in result["outfit_candidates"][0]["items"]], [5, 15])
        self.assertEqual(len(result["outfit_candidates"]), 1)
