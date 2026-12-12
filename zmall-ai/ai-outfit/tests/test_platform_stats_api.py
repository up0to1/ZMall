"""API boundary tests: every data source is mocked; no service startup required."""
import unittest
from datetime import date
from unittest.mock import AsyncMock, Mock, patch

from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from app.api import platform_stats


class PlatformStatsApiTest(unittest.TestCase):
    def setUp(self):
        self.app = FastAPI()

        @self.app.middleware("http")
        async def identity(request: Request, call_next):
            request.state.user_id = 42
            request.state.user_role = int(request.headers.get("test-role", "1"))
            return await call_next(request)

        self.app.include_router(platform_stats.router)
        self.client = TestClient(self.app)
        self.url = "/api/v1/outfit/agent/platform-stats"
        self.today = date.today().isoformat()
        self.params = {"start": self.today, "end": self.today}
        self.java = AsyncMock()
        self.get_java = patch.object(platform_stats, "get_java_client", AsyncMock(return_value=self.java))
        self.collect = patch.object(platform_stats, "collect_platform_stats", AsyncMock(return_value={"retainedTasks": {}}))
        self.redis = patch.object(platform_stats, "get_redis", AsyncMock())
        self.get_java.start()
        self.collect_mock = self.collect.start()
        self.redis.start()
        self.addCleanup(self.get_java.stop)
        self.addCleanup(self.collect.stop)
        self.addCleanup(self.redis.stop)
        self.addCleanup(self.client.close)

    @staticmethod
    def response(value, status=200):
        return Mock(status_code=status, json=Mock(return_value=value))

    def test_role_gate_and_authority_failure(self):
        for role in (1, 2):
            for suffix in ("", "/evaluation"):
                response = self.client.get(self.url + suffix, params=self.params, headers={"test-role": str(role)})
                self.assertEqual(response.status_code, 403)
        self.java._call.assert_not_awaited()
        for authority in (self.response(2), self.response(3, 503), None):
            self.java._call.return_value = authority
            response = self.client.get(self.url, params=self.params, headers={"test-role": "3"})
            self.assertEqual(response.status_code, 403)
        self.collect_mock.assert_not_awaited()

    def test_admin_receives_only_aggregate(self):
        self.java._call.side_effect = [self.response(3), self.response({
            "records": "4", "accepted": "2", "notAccepted": "1", "unacted": "1",
            "orderLinked": "1", "distinctLinkedOrders": "1", "paidRecords": "1", "private": "excluded"})]
        response = self.client.get(self.url, params=self.params, headers={"test-role": "3"})
        self.assertEqual(response.status_code, 200, response.text)
        records = response.json()["outfitRecords"]
        self.assertEqual(records["acceptance"], {"numerator": 2, "denominator": 4, "rate": .5})
        self.assertEqual(records["orderLinkage"], {"numerator": 1, "denominator": 2, "rate": .5})
        self.assertEqual(records["paidConversion"], {"numerator": 1, "denominator": 2, "rate": .5})
        self.assertEqual(records["overallPaidConversion"], {"numerator": 1, "denominator": 4, "rate": .25})
        self.assertNotIn("private", response.text)

    def test_malformed_aggregate_is_not_reported_as_valid(self):
        for invalid in (True, -1, "-1", "1.5", " 2 ", "9223372036854775808", None):
            with self.subTest(invalid=invalid):
                self.java._call.side_effect = [self.response(3), self.response({
                    "records": "4", "accepted": invalid, "notAccepted": "1", "unacted": "1",
                    "orderLinked": "1", "distinctLinkedOrders": "1", "paidRecords": "1"})]
                response = self.client.get(self.url, params=self.params, headers={"test-role": "3"})
                self.assertEqual(response.status_code, 503)

    def test_evaluation_has_separate_guard_no_real_clients(self):
        self.java._call.return_value = self.response(3)
        response = self.client.get(self.url + "/evaluation", headers={"test-role": "3"})
        self.assertEqual(response.status_code, 200)
        self.assertFalse(response.json()["modelEvaluated"])
        self.collect_mock.assert_not_awaited()
        self.assertEqual(self.java._call.await_count, 1)

    def test_unavailable_source_not_converted_to_zero(self):
        self.java._call.side_effect = [self.response(3), self.response(None, 503)]
        response = self.client.get(self.url, params=self.params, headers={"test-role": "3"})
        self.assertEqual(response.status_code, 503)
