import unittest
from unittest.mock import AsyncMock, patch
from app.services.agent_service import AgentService
from shared.java_client.client import JavaClient


class AcceptedCartRetryTest(unittest.IsolatedAsyncioTestCase):
    async def test_repeated_cart_accept_confirms_same_record_only(self):
        service=AgentService.__new__(AgentService)
        service.acceptance_outbox=AsyncMock()
        client=AsyncMock()
        client.get_outfit_record_by_task.return_value={"id":"88","accepted":1}
        client.ensure_outfit_record_cart.return_value=True
        with patch("app.services.agent_service.get_java_client",new=AsyncMock(return_value=client)):
            for _ in range(2):
                result=await service._retry_accepted_cart("task",42,0,"cart",
                    {"acceptedAction":"cart","outfitIndex":0})
                self.assertEqual(result,("task",None,None))
        self.assertEqual(client.ensure_outfit_record_cart.await_count,2)
        client.ensure_outfit_record_cart.assert_awaited_with(42,88)
        service.acceptance_outbox.set_cart_sync_status.assert_awaited_with(42,"task","synced")
        client.create_outfit_record.assert_not_awaited()

    async def test_cart_failure_returns_retryable_error(self):
        service=AgentService.__new__(AgentService)
        service.acceptance_outbox=AsyncMock()
        client=AsyncMock();client.get_outfit_record_by_task.return_value={"id":88,"accepted":1}
        client.ensure_outfit_record_cart.return_value=False
        with patch("app.services.agent_service.get_java_client",new=AsyncMock(return_value=client)):
            result=await service._retry_accepted_cart("task",42,0,"cart",
                    {"acceptedAction":"cart","outfitIndex":0})
        self.assertEqual(result[2],"CART_PENDING")
        service.acceptance_outbox.set_cart_sync_status.assert_not_awaited()

    async def test_different_choice_cannot_replay_accepted_record(self):
        service=AgentService.__new__(AgentService)
        service.acceptance_outbox=AsyncMock()
        with patch("app.services.agent_service.get_java_client",new=AsyncMock()) as get_client:
            result=await service._retry_accepted_cart("task",42,1,"cart",
                    {"acceptedAction":"cart","outfitIndex":0})
        self.assertEqual(result[2],"FINISHED");get_client.assert_not_awaited()

    async def test_early_receipt_recovers_existing_unaccepted_record(self):
        service=AgentService.__new__(AgentService)
        service.acceptance_outbox=AsyncMock()
        client=AsyncMock();client.get_outfit_record_by_task.return_value={
            "id":88,"accepted":0,"vtonResultUrl":"/uploads/result.jpg",
            "outfitJson":'{"items":[{"itemId":9}]}',"round":1}
        client.create_outfit_record.return_value={"id":88,"accepted":1}
        client.ensure_outfit_record_cart.return_value=True
        with patch("app.services.agent_service.get_java_client",new=AsyncMock(return_value=client)):
            result=await service._retry_accepted_cart("task",42,0,"cart",
                    {"acceptedAction":"cart","outfitIndex":0,"cartSizeMap":{"9":{"skuId":99}}})
        self.assertEqual(result,("task",None,None))
        import json
        saved=json.loads(client.create_outfit_record.call_args.args[1]["outfitJson"])
        self.assertEqual(saved["sizeMap"],{"9":{"skuId":99}})
        self.assertEqual(client.create_outfit_record.call_args.args[1]["taskId"],"task")
        client.ensure_outfit_record_cart.assert_awaited_once_with(42,88)

    async def test_client_uses_record_id_and_user_identity_without_cart_items(self):
        client=JavaClient(AsyncMock())
        try:
            client._call=AsyncMock(return_value=type("Response",(),{"status_code":200})())
            self.assertTrue(await client.ensure_outfit_record_cart(42,88))
            client._call.assert_awaited_once_with("cart-service","POST",
                     "/carts/internal/outfit-records/88",user_id=42)
        finally: await client.close()


    async def test_cart_receipt_state_is_independent_of_memory_delivery(self):
        import json
        from app.services.acceptance_outbox import AcceptanceOutbox
        redis=AsyncMock()
        outbox=AcceptanceOutbox(redis,AsyncMock())
        for cart_status in ["pending","synced"]:
            redis.hget.return_value=json.dumps({"receipt":{"acceptedAction":"cart",
                "cartSyncStatus":cart_status},"status":"failed"})
            receipt=await outbox.receipt(42,"task")
            self.assertEqual(receipt["cartSyncStatus"],cart_status)
            self.assertEqual(receipt["memorySyncStatus"],"failed")
        redis.eval.return_value=1
        self.assertTrue(await outbox.set_cart_sync_status(42,"task","synced"))
        arguments=redis.eval.call_args.args
        self.assertEqual(arguments[1:],(2,"outfit:memory:user:42","account:erased:42","task","synced"))


    async def test_legacy_cart_receipt_is_pending_until_idempotently_confirmed(self):
        import json
        from app.services.acceptance_outbox import _receipt
        for memory_status in ("pending","synced","failed"):
            result=_receipt(json.dumps({"receipt":{"accepted":True,"acceptedAction":"cart",
                "outfitIndex":0},"status":memory_status}))
            self.assertEqual(result["cartSyncStatus"],"pending")
            self.assertEqual(result["memorySyncStatus"],memory_status)
        other=_receipt(json.dumps({"receipt":{"acceptedAction":"order"},"status":"synced"}))
        self.assertNotIn("cartSyncStatus",other)
        synced=_receipt(json.dumps({"receipt":{"acceptedAction":"cart","cartSyncStatus":"synced"},"status":"pending"}))
        self.assertEqual(synced["cartSyncStatus"],"synced")
