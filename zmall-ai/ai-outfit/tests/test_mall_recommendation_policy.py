import io
import unittest
from PIL import Image
from unittest.mock import AsyncMock, patch

from app.tools.recommendation_policy import (
    authoritative_item, explain, meets_constraints, normalize_feedback, retain_feedback_constraints,
)
from app.tools.nodes import verify_recommendation
from app.services.agent_tool_runtime import GovernedTools
from test_agent_tools_runtime import Redis


class RecommendationPolicyTests(unittest.TestCase):
    def test_replan_ignores_negated_scene_and_discards_old_hints(self):
        previous = {"scene_desc": "海边", "want_style_tags": ["度假"], "style_tags": ["休闲"],
                    "budget_max": 35000, "user_dislike_styles": ["街头"]}
        plan = normalize_feedback({"action": "replace_single", "new_scene_desc": "海边"},
                                  "不去海边改去面试", None, previous)
        state = retain_feedback_constraints({"recent_episodes": ["旅行"], "query_vector": [1]}, previous, plan)
        self.assertEqual((state["scene_desc"], state["want_style_tags"], state["style_tags"]), ("面试", [], []))
        self.assertEqual(state["recent_episodes"], [])
        self.assertEqual(state["user_dislike_styles"], ["街头"])
        self.assertEqual(state["budget_max"], 35000)
        self.assertNotIn("new_scene_desc", normalize_feedback({}, "不要去海边", None, previous))
        self.assertNotIn("new_scene_desc", normalize_feedback({}, "不要改成海边度假", None, previous))

    def test_real_feedback_builders_lock_the_other_items_and_reject_reused_shoes(self):
        from app.services.agent_service import AgentService
        service = AgentService.__new__(AgentService)
        for product in (False, True):
            with self.subTest(product=product):
                top = {"itemId": 10, "category": "上衣", "isMain": product, "color": "黑色", "price": 10000}
                shoe = {"itemId": 11, "category": "鞋", "color": "黑色", "price": 9000}
                previous = {"outfit_candidates": [{"items": [top, shoe]}], "color": ["黑色"],
                            "color_is_explicit": True, "budget_max": 30000, "main_item_ids": [10] if product else []}
                plan = normalize_feedback({}, "把鞋子换成白色", None, previous)
                kwargs = dict(task_id="offline", user_id=1, prev_state=previous, parsed=plan,
                              feedback="把鞋子换成白色", new_round=2, history=[], merged_dislike_colors=[],
                              categories=["鞋"] if product else ["上衣", "鞋"])
                state, error = (service._build_replace_single_state_product(**kwargs) if product
                                else service._build_replace_single_state(**kwargs, note=None))
                self.assertIsNone(error)
                retain_feedback_constraints(state, previous, plan)
                white = {**shoe, "itemId": 12, "color": "白色"}
                self.assertTrue(meets_constraints([top, white], state))
                self.assertFalse(meets_constraints([{**top, "itemId": 13}, white], state))
                self.assertFalse(meets_constraints([top, {**white, "itemId": 11}], state))

    def test_single_color_survives_checkpoint_and_does_not_leak_to_other_items(self):
        from app.services.task_checkpoint import build_task_checkpoint, hydrate_task_checkpoint
        from app.tools.recommendation_policy import category_colors
        previous = {"color": ["黑色"], "color_is_explicit": True, "user_dislike_colors": ["白色"]}
        plan = normalize_feedback({}, "把鞋子换成白色", None, previous)
        state = retain_feedback_constraints({"user_dislike_colors": ["白色"]}, previous, plan)
        restored = hydrate_task_checkpoint(build_task_checkpoint(state))
        self.assertEqual(category_colors(restored, "shoes"), (["白色"], True, []))
        self.assertEqual(category_colors(restored, "上衣"), (["黑色"], True, ["白色"]))
        self.assertNotIn("category_colors", previous)
        self.assertNotIn("target_color", normalize_feedback({}, "只换鞋，不要白色", None, restored))
        updated = retain_feedback_constraints({}, restored, {"dislike_colors": ["白色"]})
        self.assertEqual(updated["category_colors"], {})

    def test_parser_routes_category_replacement_and_explicit_click(self):
        previous = {"outfit_candidates": [{"items": []}, {"items": []}]}
        plan = normalize_feedback({"action": "regenerate_item", "target_category": "shoes", "outfit_index": 1},
                                  "换第2套的鞋", None, previous)
        self.assertEqual((plan["action"], plan["outfit_index"], plan["target_category"]),
                         ("replace_single", 1, "鞋"))
        clicked = normalize_feedback({"action": "accept"}, "换这个", None, previous, 1, 2)
        self.assertEqual((clicked["action"], clicked["outfit_index"], clicked["item_index"]),
                         ("replace_single", 1, 2))

    def test_scene_replan_invalidates_query_but_keeps_constraints(self):
        previous = {"scene_desc": "通勤", "style_tags": ["商务"], "color": ["黑色"],
                    "color_is_explicit": True, "wardrobe_item_ids": [42], "dislike_item_ids": [3],
                    "budget_max": 30000, "query_vector": [1, 0], "season": "winter"}
        plan = normalize_feedback({"action": "regenerate_all"}, "场景改成夏季海边度假", None, previous)
        initial = {"budget_max": 30000, "shop_ids": [7], "category_constraints": ["上衣", "鞋"]}
        retain_feedback_constraints(initial, previous, plan)
        self.assertEqual(initial["scene_desc"], "夏季海边度假")
        self.assertIsNone(initial["query_vector"])
        self.assertIsNone(initial["season"])
        self.assertEqual(initial["budget_max"], 30000)
        self.assertEqual(initial["shop_ids"], [7])
        self.assertEqual(initial["color"], ["黑色"])
        self.assertEqual(initial["wardrobe_item_ids"], [42])

    def test_authoritative_product_cannot_inherit_fake_price_or_stock(self):
        original = {"itemId": 1, "price": 1, "category": "鞋"}
        detail = {"id": 1, "status": 1, "price": 10000, "name": "鞋", "category": "shoes", "color": "黑色"}
        self.assertIsNone(authoritative_item(original, detail, 0))
        self.assertIsNone(authoritative_item(original, None, 10))
        self.assertIsNone(authoritative_item(original, {**detail, "status": 2}, 10))
        result = authoritative_item(original, detail, None)
        self.assertEqual(result["price"], 10000)
        self.assertTrue(result["inventoryUnknown"])
        self.assertEqual(explain([result], {})["inventoryStatus"], "unknown")

    def test_hard_constraints_protect_fixed_items(self):
        top = {"itemId": 1, "category": "上衣", "color": "黑色", "price": 10000}
        shoe = {"itemId": 2, "category": "鞋", "color": "黑色", "price": 15000}
        constraints = {"category_constraints": ["上衣", "鞋"], "color_is_explicit": True,
                       "color": ["black"], "budget_max": 25000,
                       "feedback_parsed": {"action": "replace_single", "target_category": "鞋"},
                       "keep_categories": ["上衣"], "candidate_items_by_category": {"上衣": [top]},
                       "dislike_item_ids": [4]}
        self.assertTrue(meets_constraints([top, shoe], constraints))
        self.assertFalse(meets_constraints([{**top, "itemId": 3}, shoe], constraints))
        self.assertFalse(meets_constraints([top, {**shoe, "itemId": 4}], constraints))
        self.assertFalse(meets_constraints([top, {**shoe, "price": 15001}], constraints))
        self.assertFalse(meets_constraints([top, {**shoe, "color": "红色"}], constraints))


class VerifyRecommendationTests(unittest.IsolatedAsyncioTestCase):
    async def test_verified_alternative_replaces_sold_out_and_over_budget_items(self):
        def candidate(i):
            return {"items": [{"itemId": i, "category": "鞋", "price": 1}], "score": 0.9}

        java = AsyncMock()
        java.get_items_by_ids.return_value = [
            {"id": i, "category": "shoes", "price": price, "status": 1, "name": f"shoe {i}", "color": "黑色", "image": f"/uploads/fixture-{i}.png"}
            for i, price in [(1, 9000), (2, 30001), (3, 16000), (4, 10000)]
        ]
        state = {"task_id": "test", "category_constraints": ["鞋"], "budget_max": 30000,
                 "outfit_candidates": [candidate(1)], "top_candidates_pool": [candidate(2), candidate(4), candidate(3)]}
        image = io.BytesIO()
        Image.new("RGB", (4, 4)).save(image, format="PNG")
        with patch("app.tools.nodes.get_java_client", AsyncMock(return_value=java)), patch(
            "app.tools.nodes.batch_query_stock", AsyncMock(return_value={1: 0, 2: 10, 3: 1, 4: 2})
        ) as stock, patch("app.tools.nodes._download_image", AsyncMock(side_effect=lambda url: None if url.endswith("-4.png") else image.getvalue())):
            result = await verify_recommendation(state)
        self.assertEqual(result["outfit_candidates"][0]["items"][0]["itemId"], 3)
        e = result["outfit_candidates"][0]["recommendationExplanation"]
        self.assertEqual(e["purchaseTotal"], 16000)
        self.assertEqual(e["inventoryStatus"], "verified")
        self.assertTrue(e["fallback"])
        self.assertEqual(stock.call_args.kwargs["redis"], None)

    async def test_duplicate_failed_queries_are_not_reissued_and_erasure_still_wins(self):
        redis = Redis()
        executor = AsyncMock()
        executor.execute.return_value = {"error": "无商品"}
        tools = GovernedTools(redis, executor, 7, "fixture", "repair")
        for ids in ([4, 5], [5, 4, 4]):
            self.assertIn("error", await tools.execute("get_item_details", {"item_ids": ids}))
        self.assertEqual(executor.execute.await_count, 1)
        redis.cache["account:erased:7"] = "1"
        result = await tools.execute("get_item_details", {"item_ids": [4, 5]})
        self.assertIn("注销", result["error"])
        self.assertEqual(executor.execute.await_count, 1)
