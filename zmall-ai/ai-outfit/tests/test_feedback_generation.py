import unittest
from unittest.mock import AsyncMock, patch
from app.services.agent_service import AgentService


class FeedbackGenerationTest(unittest.IsolatedAsyncioTestCase):
    async def test_feedback_runs_inference_then_images_despite_old_recommend_checkpoint(self):
        service=AgentService.__new__(AgentService)
        initial={"task_id":"task","user_id":42,"stage":"recommend","checkpoint_version":7,
                 "categories":["上衣","下装"],"feedback_parsed":{"action":"regenerate_all"}}
        recommend=AsyncMock(return_value={**initial,"final_outfits":[{"items":[]}],"stage":"recommend"})
        generated={"stage":"vton","final_outfits":[{"resultUrl":"/uploads/new.png"}]}
        vton=AsyncMock(return_value=generated)
        with patch("app.services.agent_service.OutfitGraphRunner.run",new=recommend), patch(
                "app.services.agent_service.OutfitGraphRunner.run_vton_only",new=vton):
            result=await service._run_feedback_workflow(initial)
        self.assertEqual(result,generated)
        sent=vton.call_args.args[0]
        self.assertEqual(sent["stage"],"vton")
        self.assertEqual(sent["selected_outfit_indexes"],[0])
        self.assertEqual(sent["checkpoint_version"],7)
        self.assertEqual(initial["stage"],"recommend")

    async def test_inference_failure_never_requests_image_generation(self):
        service=AgentService.__new__(AgentService)
        with patch("app.services.agent_service.OutfitGraphRunner.run",
                   new=AsyncMock(return_value={"error":"no candidates"})), patch(
                "app.services.agent_service.OutfitGraphRunner.run_vton_only",new=AsyncMock()) as vton:
            result=await service._run_feedback_workflow({"task_id":"task","user_id":42})
        self.assertEqual(result["error"],"no candidates")
        vton.assert_not_awaited()


    async def test_product_feedback_preserves_main_item_and_mode(self):
        service=AgentService.__new__(AgentService)
        initial={"task_id":"task","user_id":42,"mode":"product","main_item_ids":[9],
                 "_main_item_bytes":b"main","checkpoint_version":8,"category_constraints":["全身套装"]}
        recommend=AsyncMock(return_value={**initial,"stage":"recommend","final_outfits":[{"items":[{"itemId":9}]}]})
        vton=AsyncMock(return_value={"final_outfits":[{"resultUrl":"/uploads/new.png"}]})
        with patch("app.services.agent_service.OutfitGraphRunner.run",new=recommend), patch(
                "app.services.agent_service.OutfitGraphRunner.run_vton_only",new=vton):
            await service._run_feedback_workflow(initial)
        state=vton.call_args.args[0]
        self.assertEqual(state["mode"],"product")
        self.assertEqual(state["main_item_ids"],[9])
        self.assertEqual(state["_main_item_bytes"],b"main")
