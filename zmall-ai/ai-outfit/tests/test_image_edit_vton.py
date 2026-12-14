import base64
import io
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch
from PIL import Image
from shared.model_client.image_edit_vton import edit_outfit
from shared.model_client.vton_client import QwenVtonClient


def photo():
    out=io.BytesIO()
    Image.new("RGB",(512,768),"white").save(out,format="PNG")
    return out.getvalue()


def success():
    image="data:image/png;base64,"+base64.b64encode(photo()).decode()
    return SimpleNamespace(status_code=200,json=lambda:{"output":{"choices":[{"message":{"content":[{"image":image}]}}]}})


class VtonConfigurationTest(unittest.TestCase):
    def test_gateway_credentials_are_kept_together(self):
        settings = SimpleNamespace(
            qwen_api_url="https://native.example/api/v1", qwen_api_key="native",
            llm_api_key="chat", qwen_vton_model="qwen-image-3.0",
            qwen_vton_api_url="https://images.example/ali/api/v1", qwen_vton_api_key="media",
        )
        with patch.object(QwenVtonClient, "__init__", return_value=None) as constructor:
            QwenVtonClient.from_settings(settings)
            self.assertEqual(constructor.call_args.kwargs["api_key"], "media")
            self.assertEqual(constructor.call_args.kwargs["api_url"], settings.qwen_vton_api_url)
            settings.qwen_vton_api_key = ""
            with self.assertRaisesRegex(ValueError, "configured together"):
                QwenVtonClient.from_settings(settings)
            settings.qwen_vton_api_url = ""
            QwenVtonClient.from_settings(settings)
            self.assertEqual(constructor.call_args.kwargs["api_key"], "native")
            settings.qwen_api_key = ""
            QwenVtonClient.from_settings(settings)
            self.assertEqual(constructor.call_args.kwargs["api_key"], "chat")


class ImageEditingTest(unittest.IsolatedAsyncioTestCase):
    async def test_documented_payload_and_reference_limit(self):
        client=AsyncMock();client.post.return_value=success()
        result=await edit_outfit(client,"https://dashscope.aliyuncs.com/api/v1","test",
                                  "qwen-image-3.0",photo(),[photo()]*3,["上衣","下装","鞋"])
        self.assertEqual(result,photo())
        self.assertEqual(client.post.await_count,2)
        request=client.post.call_args_list[0]
        self.assertTrue(request.args[0].endswith("/services/aigc/multimodal-generation/generation"))
        content=request.kwargs["json"]["input"]["messages"][0]["content"]
        self.assertEqual(len([r for r in content if "image" in r]),3)
        self.assertIn("下装",content[-1]["text"])

    async def test_partial_failure_never_returns_previous_success(self):
        client=AsyncMock();client.post.side_effect=[success(),SimpleNamespace(status_code=503)]
        result=await edit_outfit(client,"https://example.invalid","test","qwen-image-3.0",
                                  photo(),[photo()]*3,["上衣","下装","鞋"])
        self.assertIsNone(result)

    async def test_non_image_provider_response_is_failure(self):
        client=AsyncMock();client.post.return_value=SimpleNamespace(
            status_code=200,json=lambda:{"output":{"choices":[{"message":{"content":[{"image":"data:image/png;base64,bm90YW5pbWFnZQ=="}]}}]}})
        self.assertIsNone(await edit_outfit(client,"https://example.invalid","test",
                                           "qwen-image-3.0",photo(),[photo()],["上衣"]))

    async def test_missing_required_garments_does_not_call_provider(self):
        client=AsyncMock()
        self.assertIsNone(await edit_outfit(client,"https://example.invalid","test",
                                           "qwen-image-3.0",photo(),[],[]))
        client.post.assert_not_called()


    async def test_product_dispatches_all_items_to_modern_adapter(self):
        from unittest.mock import patch
        from app.tools.nodes import _vton_generation_product
        client=SimpleNamespace(model="qwen-image-3.0",try_on_chain=AsyncMock(return_value=photo()))
        outfit={"items":[{"category":"上衣","image":"/shirt"},{"category":"鞋","image":"/shoes"}]}
        with patch("app.tools.nodes.get_vton_client",new=AsyncMock(return_value=client)), patch(
                "app.tools.nodes._download_image",new=AsyncMock(return_value=photo())):
            result=await _vton_generation_product({"_main_item_bytes":photo()},outfit,photo(),"task")
        self.assertEqual(result["generated_images"],[photo()])
        self.assertEqual(client.try_on_chain.call_args.kwargs["categories"],["上衣","鞋"])

    async def test_provider_failure_has_no_pil_or_input_photo_fallback(self):
        from unittest.mock import patch
        from app.tools.nodes import _generate_single_outfit
        client=SimpleNamespace(model="qwen-image-3.0",try_on_chain=AsyncMock(return_value=None))
        with patch("app.tools.nodes._download_image",new=AsyncMock(return_value=photo())):
            result=await _generate_single_outfit(0,{"items":[{"category":"上衣","image":"/shirt"}]},photo(),client)
        self.assertIsNone(result)


    async def test_provider_429_retry_after_and_attempt_bound(self):
        from unittest.mock import patch
        from shared.model_client.image_edit_vton import post_edit
        client=AsyncMock()
        client.post.side_effect=[SimpleNamespace(status_code=429,headers={"Retry-After":"2"}),success()]
        with patch("shared.model_client.image_edit_vton.asyncio.sleep",new=AsyncMock()) as sleep:
            response=await post_edit(client,"https://example.invalid",{}, {})
        self.assertEqual(response.status_code,200);sleep.assert_awaited_once_with(2.0)
        client.post.side_effect=[SimpleNamespace(status_code=429,headers={})]*3
        with patch("shared.model_client.image_edit_vton.asyncio.sleep",new=AsyncMock()):
            self.assertIsNone(await post_edit(client,"https://example.invalid",{}, {}))

    async def test_provider_single_shared_concurrent_lane(self):
        import asyncio
        from unittest.mock import patch
        from shared.model_client.image_edit_vton import post_edit
        active,peak=0,0
        async def request(*args,**kwargs):
            nonlocal active,peak
            active+=1;peak=max(peak,active)
            await asyncio.sleep(0)
            active-=1
            return success()
        client=AsyncMock();client.post.side_effect=request
        with patch("shared.model_client.image_edit_vton._IMAGE_LANE",asyncio.Semaphore(1)):
            await asyncio.gather(*[post_edit(client,"https://example.invalid",{}, {}) for _ in range(3)])
        self.assertEqual(peak,1)

    async def test_provider_5xx_is_not_replayed(self):
        from shared.model_client.image_edit_vton import post_edit
        client=AsyncMock();client.post.return_value=SimpleNamespace(status_code=503)
        self.assertEqual((await post_edit(client,"https://example.invalid",{},{})).status_code,503)
        self.assertEqual(client.post.await_count,1)


    async def test_no_generated_image_is_failure_even_when_rows_exist(self):
        from unittest.mock import patch
        from app.tools.nodes import oss_upload
        uploader=SimpleNamespace(upload_image=lambda *args: None)
        with patch("app.tools.nodes.get_oss_uploader",new=AsyncMock(return_value=uploader)):
            result=await oss_upload({"task_id":"test","stage":"vton","selected_outfit_indexes":[0],
                     "outfit_candidates":[{"items":[]}],"generated_images":[None]})
        self.assertIn("error",result)
        self.assertIsNone(result["final_outfits"][0]["resultUrl"])
        self.assertFalse(result["final_outfits"][0]["isVtonGenerated"])
        self.assertEqual(result["partial_failures"],[0])

    async def test_success_handler_rejects_rows_with_no_viewable_image(self):
        from app.services.agent_service import AgentService
        service=AgentService.__new__(AgentService)
        with self.assertRaisesRegex(RuntimeError,"结果图片"):
            await service._on_success("test",1,[{"resultUrl":None}],stage="vton")


    async def test_real_generated_image_is_viewable_inline_when_storage_fails(self):
        from unittest.mock import patch
        from app.tools.nodes import oss_upload
        uploader=SimpleNamespace(upload_image=lambda *args: None)
        with patch("app.tools.nodes.get_oss_uploader",new=AsyncMock(return_value=uploader)):
            result=await oss_upload({"task_id":"test","stage":"vton","selected_outfit_indexes":[0],
                     "outfit_candidates":[{"items":[]}],"generated_images":[photo()]})
        self.assertNotIn("error",result)
        self.assertTrue(result["final_outfits"][0]["resultUrl"].startswith("data:image/"))
        self.assertTrue(result["final_outfits"][0]["isVtonGenerated"])
