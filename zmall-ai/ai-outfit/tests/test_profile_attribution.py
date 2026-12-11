import json
import unittest
from datetime import datetime, timedelta
from types import SimpleNamespace
from unittest.mock import Mock

from app.schemas.outfit import RecommendationExplanation
from app.services.memory_management import empty_policy
from app.services.profile_service import COLLECTION_USER_BEHAVIOR, ProfileService
from app.tools.recommendation_policy import explain


class ProfileAttributionTests(unittest.TestCase):
    def setUp(self):
        self.service = ProfileService.__new__(ProfileService)
        client = self.service._qdrant = Mock()
        client.get_collections.return_value.collections = [SimpleNamespace(name=COLLECTION_USER_BEHAVIOR)]
        now = datetime.now()

        def point(kind, **fields):
            return SimpleNamespace(vector=None, payload={
                "type": kind, "timestamp": now.isoformat(), "item_id": 555777, **fields,
            })

        client.scroll.return_value = ([
            point("CART_ADD", color=["black", "黑色"], style_tags=["通勤", "通勤"], category="鞋", price=3200),
            point("ORDER_PLACE", color="白色", category="鞋", price=4900),
            point("ITEM_VIEW", color="黑色", price=0),
            point("OUTFIT_ACCEPT", style_tags=["通勤"], category="上衣"),
            point("ITEM_VIEW", color="黑色", timestamp=(now - timedelta(days=35)).isoformat()),
            point("ORDER_PLACE", color="黑色", status="superseded"),
            point("ITEM_VIEW", color="黑色", confidence=0),
            point(None, color="红色"),
        ], None)

    def test_effective_events_count_once_per_value_and_only_valid_prices(self):
        summary = self.service.behavior_summary(7, empty_policy())
        self.assertEqual(summary["signal_count"], 4)
        self.assertEqual(summary["sources"], {
            "style": {"通勤": {"CART_ADD": 1, "OUTFIT_ACCEPT": 1}},
            "color": {"黑色": {"CART_ADD": 1, "ITEM_VIEW": 1}, "白色": {"ORDER_PLACE": 1}},
            "category": {"鞋": {"CART_ADD": 1, "ORDER_PLACE": 1}, "上衣": {"OUTFIT_ACCEPT": 1}},
            "price": {"all": {"CART_ADD": 1, "ORDER_PLACE": 1}},
        })
        self.assertNotIn("555777", json.dumps(summary))

    def test_corrections_remove_the_full_event_from_all_sources(self):
        policy = {**empty_policy(), "corrections": [{"dimension": "color", "value": "黑色"}]}
        sources = self.service.behavior_summary(7, policy)["sources"]
        self.assertNotIn("黑色", sources["color"])
        self.assertEqual(sources["style"]["通勤"], {"OUTFIT_ACCEPT": 1})
        self.assertEqual(sources["price"]["all"], {"ORDER_PLACE": 1})
        self.assertFalse(self.service.behavior_summary(7, {"clear_pending": True})["sources"])

    def test_explanation_survives_schema_and_distinguishes_history_from_explicit_likes(self):
        data = self.service._aggregate_from_qdrant_behavior(7)
        profile = self.service._merge_profile_sources(data, {"like_styles": ["休闲"]}, {"browse_count": 0})
        item = {"category": "鞋", "styleTags": ["通勤", "休闲风"], "color": "black", "price": 3200}
        state = {"user_profile": profile, "style_tags": ["通勤风", "休闲"], "user_like_colors": ["黑色"]}
        result = RecommendationExplanation(**explain([item], state))
        self.assertEqual(result.preferenceMatches, ["鞋 · 黑色", "鞋 · 休闲风"])
        self.assertEqual(result.behaviorMatches, [
            "鞋 · 黑色（同色记录：浏览 1 条、加购 1 条）",
            "鞋 · 通勤（同风格记录：加购 1 条、采纳 1 条）",
        ])
        for extra in ({"isMain": True}, {"source": "wardrobe"}):
            fixed = explain([{**item, **extra}], state)
            self.assertFalse(fixed["preferenceMatches"] or fixed["behaviorMatches"])
        self.assertFalse(explain([item], {**state, "keep_categories": ["鞋"]})["behaviorMatches"])
        self.assertFalse(explain([item], {**state, "user_profile": {}})["behaviorMatches"])
        profile.pop("sources")
        self.assertFalse(explain([item], state)["behaviorMatches"])
