import base64
import io
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from PIL import Image

from app.services.wardrobe_garments import garment_bytes, matching_catalog, own_garment_photo
from app.tools.nodes import build_wardrobe_outfit
from app.tools.recommendation_policy import item_id, owned


def garment():
    file = io.BytesIO()
    Image.new("RGB", (8, 8), "blue").save(file, format="PNG")
    return {"id": 3, "itemType": 2, "category": "上衣",
            "photoUrl": "data:image/png;base64," + base64.b64encode(file.getvalue()).decode()}


class WardrobeGarmentTest(unittest.IsolatedAsyncioTestCase):
    async def test_private_photo_passes_identity_and_never_loads_external_url(self):
        entry = garment()
        java = SimpleNamespace(get_wardrobe_items_by_ids=AsyncMock(return_value=[entry]))
        with patch("app.services.wardrobe_garments.get_java_client", AsyncMock(return_value=java)):
            self.assertTrue(await own_garment_photo(77, 3))
            java.get_wardrobe_items_by_ids.assert_awaited_once_with([3], 77)
        self.assertIsNone(garment_bytes({**entry, "photoUrl": "https://example.test/photo.png"}))
        self.assertIsNone(garment_bytes({**entry, "itemType": 3}))

    async def test_semantic_results_keep_rank_and_filter_sold_out_items(self):
        item = {"id": 9, "category": "上衣", "status": 1, "stock": 2, "image": "/uploads/item.jpg"}
        java = SimpleNamespace(get_items_by_ids=AsyncMock(return_value=[item, {**item, "id": 8, "stock": 0}]))
        model = SimpleNamespace(analyze_garment=AsyncMock(return_value={"color": "蓝色", "style": "休闲"}))
        embed = SimpleNamespace(encode_text=AsyncMock(return_value=[1.0, 0.0]))
        search = SimpleNamespace(search_complementary_items=Mock(return_value=[{"item_id": 8}, {"item_id": 9}]))
        with patch.multiple("app.services.wardrobe_garments",
                            get_java_client=AsyncMock(return_value=java), get_llm_client=AsyncMock(return_value=model),
                            get_embed_client=AsyncMock(return_value=embed), get_qdrant_searcher=AsyncMock(return_value=search)):
            result = await matching_catalog(garment(), b"photo")
        self.assertEqual([item], result["items"])
        embed.encode_text.assert_awaited_once_with("上衣 蓝色 休闲")
        search.search_complementary_items.assert_called_once_with([1.0, 0.0], category="tops", limit=12)

    async def test_own_garment_can_be_the_only_selected_item(self):
        java = SimpleNamespace(get_items_by_ids=AsyncMock(), get_wardrobe_items_by_ids=AsyncMock(return_value=[garment()]))
        with patch("app.tools.nodes.get_java_client", AsyncMock(return_value=java)):
            result = await build_wardrobe_outfit({"user_id": 77, "wardrobe_item_ids": [-3],
                                                "wardrobe_item_sources": {-3: "wardrobe"}})
        item = result["outfit_candidates"][0]["items"][0]
        self.assertEqual(-3, item_id(item))
        self.assertTrue(owned(item))
        self.assertEqual(0, item["price"])
        self.assertFalse(item["image"])
        java.get_items_by_ids.assert_not_awaited()
