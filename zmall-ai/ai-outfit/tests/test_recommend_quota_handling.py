import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

from fastapi import HTTPException

from app.api.outfit_agent import (
    AgentFeedbackRequest,
    AgentRecommendRequest,
    AgentSelectRequest,
    feedback,
    recommend,
    select,
)
from app.services.agent_service import AgentService


class _AcquiredLock:
    async def __aenter__(self):
        return True

    async def __aexit__(self, *_args):
        return None


class RecommendQuotaHandlingTests(unittest.IsolatedAsyncioTestCase):
    async def _select_with_credits_result(self, credits_result):
        service = AgentService(redis=AsyncMock())
        service._load_state = AsyncMock(return_value={"outfit_candidates": [{"items": []}]})
        java_client = SimpleNamespace(credits_deduct=AsyncMock(return_value=credits_result))

        with (
            patch("app.services.agent_service.DistributedLock", return_value=_AcquiredLock()),
            patch("app.services.agent_service.get_java_client", new=AsyncMock(return_value=java_client)),
            patch("app.services.agent_service.record_quota_check"),
        ):
            return await service.select(
                parent_task_id="parent-task",
                user_id=7,
                selected_outfit_indexes=[0],
            )

    async def _feedback_with_credits_result(self, credits_result):
        service = AgentService(redis=AsyncMock())
        service.acceptance_outbox.receipt = AsyncMock(return_value=None)
        service._load_state = AsyncMock(return_value={"round": 1, "finished": False})
        java_client = SimpleNamespace(credits_deduct=AsyncMock(return_value=credits_result))

        with (
            patch("app.services.agent_service.DistributedLock", return_value=_AcquiredLock()),
            patch("app.services.agent_service.get_java_client", new=AsyncMock(return_value=java_client)),
        ):
            return await service.feedback(
                task_id="550e8400-e29b-41d4-a716-446655440000",
                user_id=7,
                feedback="换一件裤子",
            )

    async def _assert_api_error_status(self, endpoint, service_method, request_body, result, expected_status):
        service = SimpleNamespace(**{
            service_method: AsyncMock(return_value=result),
        })
        request = SimpleNamespace(state=SimpleNamespace(user_id=7))

        with patch("app.api.outfit_agent.get_agent_service", new=AsyncMock(return_value=service)):
            with self.assertRaises(HTTPException) as raised:
                await endpoint(request_body, request)

        self.assertEqual(raised.exception.status_code, expected_status)

    async def test_quota_client_unavailable_has_a_distinct_error_code(self):
        service = AgentService(redis=AsyncMock())
        java_client = SimpleNamespace(credits_deduct=AsyncMock(return_value=None))

        with (
            patch("app.services.agent_service.DistributedLock", return_value=_AcquiredLock()),
            patch("app.services.agent_service.incr_and_get_old_count", new=AsyncMock(return_value=0)),
            patch("app.services.agent_service.get_java_client", new=AsyncMock(return_value=java_client)),
            patch("app.services.agent_service.decr_session_count", new=AsyncMock()),
            patch("app.services.agent_service.record_quota_check"),
        ):
            _task_id, _message, error_code = await service.recommend(
                user_id=7,
                style_tags=["休闲"],
                scene_desc=None,
                photo_session_key=None,
            )

        self.assertEqual(error_code, "QUOTA_UNAVAILABLE")

    async def test_actual_credit_shortage_has_a_distinct_error_code(self):
        service = AgentService(redis=AsyncMock())
        java_client = SimpleNamespace(credits_deduct=AsyncMock(return_value={
            "success": False,
            "msg": "AI credits 余额不足",
        }))

        with (
            patch("app.services.agent_service.DistributedLock", return_value=_AcquiredLock()),
            patch("app.services.agent_service.incr_and_get_old_count", new=AsyncMock(return_value=0)),
            patch("app.services.agent_service.get_java_client", new=AsyncMock(return_value=java_client)),
            patch("app.services.agent_service.decr_session_count", new=AsyncMock()),
            patch("app.services.agent_service.record_quota_check"),
        ):
            _task_id, _message, error_code = await service.recommend(
                user_id=7,
                style_tags=["休闲"],
                scene_desc=None,
                photo_session_key=None,
            )

        self.assertEqual(error_code, "INSUFFICIENT_CREDITS")

    async def test_select_distinguishes_quota_outage_from_credit_shortage(self):
        _task_id, _message, outage_code = await self._select_with_credits_result(None)
        _task_id, _message, shortage_code = await self._select_with_credits_result({
            "success": False,
            "msg": "AI credits 余额不足",
        })

        self.assertEqual(outage_code, "QUOTA_UNAVAILABLE")
        self.assertEqual(shortage_code, "INSUFFICIENT_CREDITS")

    async def test_feedback_distinguishes_quota_outage_from_credit_shortage(self):
        _task_id, _message, outage_code = await self._feedback_with_credits_result(None)
        _task_id, _message, shortage_code = await self._feedback_with_credits_result({
            "success": False,
            "msg": "AI credits 余额不足",
        })

        self.assertEqual(outage_code, "QUOTA_UNAVAILABLE")
        self.assertEqual(shortage_code, "INSUFFICIENT_CREDITS")

    async def test_quota_unavailable_maps_to_service_unavailable_not_forbidden(self):
        service = SimpleNamespace(
            recommend=AsyncMock(return_value=(
                "task-1",
                "配额服务不可用，请稍后重试",
                "QUOTA_UNAVAILABLE",
            ))
        )
        request = SimpleNamespace(state=SimpleNamespace(user_id=7))

        with patch("app.api.outfit_agent.get_agent_service", new=AsyncMock(return_value=service)):
            with self.assertRaises(HTTPException) as raised:
                await recommend(AgentRecommendRequest(styleTags=["休闲"]), request)

        self.assertEqual(raised.exception.status_code, 503)
        self.assertEqual(raised.exception.detail, "配额服务不可用，请稍后重试")

    async def test_actual_credit_shortage_remains_forbidden(self):
        service = SimpleNamespace(
            recommend=AsyncMock(return_value=("task-1", "AI credits 余额不足", "INSUFFICIENT_CREDITS"))
        )
        request = SimpleNamespace(state=SimpleNamespace(user_id=7))

        with patch("app.api.outfit_agent.get_agent_service", new=AsyncMock(return_value=service)):
            with self.assertRaises(HTTPException) as raised:
                await recommend(AgentRecommendRequest(styleTags=["休闲"]), request)

        self.assertEqual(raised.exception.status_code, 403)
        self.assertEqual(raised.exception.detail, "AI credits 余额不足")

    async def test_feedback_maps_quota_outage_to_503_and_credit_shortage_to_403(self):
        request_body = AgentFeedbackRequest(
            taskId="550e8400-e29b-41d4-a716-446655440000",
            feedback="换一件裤子",
        )
        await self._assert_api_error_status(
            feedback,
            "feedback",
            request_body,
            (request_body.taskId, "配额服务不可用，请稍后重试", "QUOTA_UNAVAILABLE"),
            503,
        )
        await self._assert_api_error_status(
            feedback,
            "feedback",
            request_body,
            (request_body.taskId, "AI credits 余额不足", "INSUFFICIENT_CREDITS"),
            403,
        )

    async def test_select_maps_quota_outage_to_503_and_credit_shortage_to_403(self):
        request_body = AgentSelectRequest(
            parentTaskId="550e8400-e29b-41d4-a716-446655440000",
            selectedOutfitIndexes=[0],
        )
        await self._assert_api_error_status(
            select,
            "select",
            request_body,
            ("task-1", "配额服务不可用，请稍后重试", "QUOTA_UNAVAILABLE"),
            503,
        )
        await self._assert_api_error_status(
            select,
            "select",
            request_body,
            ("task-1", "AI credits 余额不足", "INSUFFICIENT_CREDITS"),
            403,
        )


if __name__ == "__main__":
    unittest.main()
