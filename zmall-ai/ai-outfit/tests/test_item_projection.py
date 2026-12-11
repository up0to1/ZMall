import unittest
from unittest.mock import AsyncMock, MagicMock, patch
from shared.model_client.embed_client import EmbedClient, EmbeddingAccountError
from contextlib import contextmanager
from types import SimpleNamespace

from app.mq.item_projection import ItemProjection, fingerprint, refresh_message
from app.mq.item_sync_consumer import ItemSyncMqConsumer
from app.mq.item_sync_dlq_consumer import ItemSyncDlqConsumer, ITEM_SYNC_FAILED_KEY
from scripts.reconcile_mysql_qdrant import reconcile, repair
from shared.qdrant_client.indexer import QdrantIndexer


class MemorySource:
    def __init__(self):
        self.item = dict(id=7, name="synthetic", category="上衣", color="blue", season="all",
                         style_tags='["casual"]', price=100, stock=5, status=1, creater=4)
        self.revision = 1

    @contextmanager
    def locked_snapshot(self, item_id):
        assert item_id == 7
        yield self.item, self.revision


class MemoryIndex:
    def __init__(self):
        self.point = None
        self.upserts = 0
        self.payload_updates = 0

    def get_payload(self, item_id):
        return self.point

    def upsert_item(self, item_id, vector, **attrs):
        self.point = attrs
        self.upserts += 1

    def update_payload(self, item_id, **attrs):
        assert self.point is not None
        self.point.update(attrs)
        self.payload_updates += 1

    def set_item_inactive(self, item_id):
        self.point["is_active"] = False

    def delete_item(self, item_id):
        self.point = None


class ItemProjectionTests(unittest.TestCase):
    def setUp(self):
        self.source = MemorySource()
        self.index = MemoryIndex()
        self.encode = MagicMock(return_value=[0.1] * 1024)
        self.projection = ItemProjection(self.source, self.index, self.encode)

    def refresh(self, **event):
        return refresh_message(self.projection, {"itemId": 7, "eventId":"event-1", "revision":1, **event})

    def test_lifecycle_ignores_stale_payloads(self):
        self.assertEqual("rebuilt", self.refresh())
        self.source.item["category"] = "食品"
        self.assertEqual("deleted", self.refresh(category="上衣", revision=1))
        self.assertEqual("unchanged", self.refresh(isActive=True, revision=1))
        self.source.item["category"] = "下装"
        self.assertEqual("rebuilt", self.refresh(isActive=False, revision=2))
        self.assertEqual("bottoms", self.index.point["category"])
        self.source.item["status"] = 2  # merchant governance unlists normal products
        self.assertEqual("inactive", self.refresh())
        self.assertEqual("unchanged", self.refresh(isActive=True))
        self.source.item["status"] = 1
        self.assertEqual("payload_only", self.refresh(isActive=False))
        self.source.item = None
        self.assertEqual("deleted", self.refresh(isActive=True))
        self.assertEqual("unchanged", self.refresh())
        self.assertEqual(2, self.encode.call_count)

    def test_stock_price_only_no_embedding_and_missing_rebuild(self):
        self.assertEqual("rebuilt", self.refresh(fieldsChanged=["stock"]))
        self.source.item.update(price=150, stock=0)
        self.assertEqual("payload_only", self.refresh(fieldsChanged=["price", "stock"]))
        self.assertEqual("unchanged", self.refresh())
        self.assertTrue(self.index.point["is_active"])  # listing and stock are independent
        self.assertEqual(0, self.index.point["stock"])
        self.assertEqual(1, self.encode.call_count)
        self.index.point = None
        self.assertEqual("rebuilt", self.refresh(fieldsChanged=["stock"]))
        self.assertEqual(2, self.encode.call_count)

    def test_edit_while_unlisted_reembeds_on_relist(self):
        self.refresh()
        self.source.item.update(status=2, name="different", color=None, season=None)
        self.refresh()
        self.source.item["status"] = 1
        self.assertEqual("rebuilt", self.refresh())
        self.assertIsNone(self.index.point["color"])
        self.assertEqual(2, self.encode.call_count)

    def test_java_decimal_string_revision_is_recognized(self):
        self.assertEqual("rebuilt", refresh_message(self.projection, {"itemId": "7", "eventId": "event-1", "revision": "1"}))
        self.assertEqual(1, self.encode.call_count)

    def test_legacy_backlog_never_triggers_paid_rebuild(self):
        with self.assertRaises(RuntimeError):
            refresh_message(self.projection, {"itemId":7, "isActive":True})
        self.encode.assert_not_called()
        self.assertIsNone(self.index.point)

    def test_legacy_unversioned_point_rebuilt_once(self):
        self.index.point = {"is_active": True}
        self.assertEqual("rebuilt", self.refresh())
        self.assertEqual("unchanged", self.refresh())
        self.assertEqual(1, self.encode.call_count)

    def test_main_and_dlq_share_refresh_and_ack_only_after_completion(self):
        primary = ItemSyncMqConsumer(None)
        primary._projection = self.projection
        channel = MagicMock()
        method = SimpleNamespace(routing_key="item.upsert", delivery_tag=1)
        body = b'{"itemId":7,"eventId":"event-1","revision":1}'
        primary._on_message(channel, method, None, body)
        channel.basic_ack.assert_called_once_with(delivery_tag=1)
        channel.reset_mock()
        dlq = ItemSyncDlqConsumer(None)
        dlq._projection = self.projection
        properties = SimpleNamespace(headers={"x-death":[{"routing-keys":["item.delete"]}]})
        self.source.item["name"] = "updated"
        dlq._on_message(channel, method, properties, body)
        channel.basic_ack.assert_called_once_with(delivery_tag=1)
        self.assertEqual(fingerprint(self.source.item), self.index.point["text_fingerprint"])

    def test_dlq_retains_failed_delivery(self):
        dlq = ItemSyncDlqConsumer(None)
        dlq._projection = self.projection
        self.encode.side_effect = RuntimeError("synthetic outage")
        properties = SimpleNamespace(headers={"x-death":[{"routing-keys":["item.upsert"]}]})
        method = SimpleNamespace(delivery_tag=1)
        channel = MagicMock()
        dlq._on_message(channel, method, properties, b'{"itemId":7}')
        self.assertEqual(ITEM_SYNC_FAILED_KEY, channel.basic_publish.call_args.kwargs["routing_key"])
        channel.basic_ack.assert_called_once()
        channel.reset_mock()
        channel.basic_publish.side_effect = RuntimeError("synthetic unroutable")
        with patch("time.sleep"):
            dlq._on_message(channel, method, properties, b'{"itemId":7}')
        channel.basic_ack.assert_not_called()
        channel.basic_nack.assert_called_once_with(delivery_tag=1, requeue=True)

    def test_reconcile_distinguishes_inactive_and_text_drift(self):
        self.refresh()
        self.source.item["name"] = "changed"
        unlisted = dict(self.source.item, id=8, status=2)
        report = reconcile({7: self.source.item, 8: unlisted}, {7: self.index.point, 9: {}})
        self.assertEqual([], report["missing_ids"])
        self.assertEqual([9], report["stale_ids"])
        self.assertIn("text_fingerprint", report["inconsistent"][0]["diffs"])


class ReconciliationRepairTests(unittest.IsolatedAsyncioTestCase):
    async def test_billing_failure_stops_batch_before_next_item(self):
        client = EmbedClient(api_key="mock")
        self.addAsyncCleanup(client.close)
        client._post_with_retry = AsyncMock(return_value=SimpleNamespace(status_code=400, text='{"code":"Arrearage"}'))
        with self.assertRaises(EmbeddingAccountError):
            await client.encode_text("shirt", fail_on_account_error=True)
        projection = MagicMock()
        projection.refresh.side_effect = EmbeddingAccountError("Arrearage")
        with self.assertRaises(EmbeddingAccountError):
            await repair({"missing_ids": [7, 8]}, projection, missing=True, stale=False, inconsistent=False)
        projection.refresh.assert_called_once_with(7, allow_embed=True)

    async def test_repair_reloads_truth_after_scan(self):
        source = MemorySource()
        index = MemoryIndex()
        encode = MagicMock(return_value=[0.5] * 1024)
        projection = ItemProjection(source, index, encode)
        report = reconcile({7: source.item}, {})
        self.assertEqual([7], report["missing_ids"])
        source.item["status"] = 2  # changed after scan, before repair
        result = await repair(report, projection, missing=True, stale=False, inconsistent=False)
        self.assertEqual("unchanged", result["missing"]["items"][0]["result"])
        encode.assert_not_called()


class IndexerTests(unittest.TestCase):
    def test_missing_payload_update_raises_and_explicit_nulls_are_written(self):
        client = MagicMock()
        wrapper = MagicMock()
        wrapper.get_client.return_value = client
        index = QdrantIndexer(wrapper)
        fields = dict(item_id=7, shop_id=4, category="tops", style_tags=[], price=100, stock=0)
        client.retrieve.return_value = []
        with self.assertRaises(LookupError):
            index.update_payload(**fields)
        client.set_payload.assert_not_called()
        client.retrieve.return_value = [SimpleNamespace(payload={"color":"red"})]
        index.update_payload(**fields)
        update = client.set_payload.call_args.kwargs
        self.assertIsNone(update["payload"]["color"])
        self.assertIsNone(update["payload"]["target_gender"])
        self.assertTrue(update["wait"])


if __name__ == "__main__":
    unittest.main()
