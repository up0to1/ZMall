import asyncio
import importlib.util
import json
import sys
import unittest
from datetime import date, timedelta
from pathlib import Path
from unittest.mock import AsyncMock, patch

# Load pure modules without app.services.__init__ eager-loading paid runtime
# clients. This suite runs even with no service dependencies or credentials.
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT.parent))


def load_module(name):
    spec = importlib.util.spec_from_file_location(name, ROOT / "app" / "services" / (name + ".py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


stats = load_module("platform_stats")
evaluation = load_module("platform_evaluation")


class FakeRedis:
    def __init__(self):
        self.tasks = {}
        self.traces = {}
        self.receipts = {}
        self.terminal = {}

    async def scan_iter(self, match, count):
        source = self.tasks if match.startswith(stats.TASK_PREFIX) else self.receipts
        for key in source:
            yield key
            yield key  # SCAN may duplicate entries

    async def get(self, key):
        return self.tasks.get(key)

    async def lrange(self, key, start, end):
        return self.traces.get(key, [])[-200:]

    async def hscan_iter(self, key, count):
        for field, value in self.receipts[key].items():
            yield field, value
            yield field, value

    async def hmget(self, key, fields):
        return [self.terminal.get(key, {}).get(field) for field in fields]

    def add_task(self, id, timestamp, status="SUCCESS", kind="OUTFIT_AGENT", **extra):
        self.tasks[stats.TASK_PREFIX + id] = json.dumps(dict(
            taskId=id, userId=42, status=status, taskType=kind,
            **({"finishedAt": timestamp} if status in stats.TERMINAL_STATUSES else {"createdAt": timestamp}),
            **extra))


class PlatformStatsTest(unittest.IsolatedAsyncioTestCase):
    async def test_retained_model_usage_excludes_tools_and_invalid_counts(self):
        redis = FakeRedis()
        day = date.today()
        redis.add_task("sample", f"{day}T12:00:00")
        redis.traces["ai:tools:42:sample:trace"] = [
            json.dumps(dict(action=action, status="success", tokenUsage=count))
            for action, count in (("model", 24), ("model", -1), ("model", True), ("tool", 34))]
        data = await stats.collect_platform_stats(redis, day, day)
        self.assertEqual(data["retainedTasks"]["tokenUsage"], 24)
        self.assertIsNone(data["calls"]["tokenUsage"])

    async def test_seven_day_ranking_and_ninety_day_counter_scope(self):
        redis = FakeRedis()
        day = date.today()
        redis.terminal[stats.CALL_PREFIX + str(day)] = {
            "select:get_item_details:success": "5", "select:get_item_details:milliseconds": "100",
            "select:call_price_balance:success": "5", "select:call_price_balance:milliseconds": "30000",
            "select:call_trending_styles:empty": "4", "select:call_trending_styles:failed": "1",
            "tokens": "1234", "tokenSamples": "2"}
        redis.terminal[stats.CALL_PREFIX + str(day - timedelta(days=7))] = {
            "select:get_item_details:failed": "200", "tokens": "50", "tokenSamples": "1"}
        names = ["call_trending_styles", "call_price_balance", "get_item_details", "final_answer"]
        self.assertEqual(await stats.preferred_tools(redis, "select", names),
                         ["get_item_details", "call_price_balance", "call_trending_styles"])
        self.assertEqual(await stats.preferred_tools(redis, "repair", names), [])
        old = await stats.call_summary(redis, day - timedelta(days=7), day)
        self.assertEqual((old["tokenUsage"], old["tokenSamples"]), (1284, 3))
        rows = {row["action"]: row for row in old["rows"]}
        self.assertEqual(rows["get_item_details"]["failed"], 200)
        self.assertEqual(rows["call_trending_styles"]["empty"], 4)
        self.assertEqual(rows["call_trending_styles"]["success"]["rate"], 0)

    async def test_failures_classified_without_storing_messages(self):
        redis = AsyncMock()
        day = date.today()
        await stats.record_terminal(redis, "id", "OUTFIT_AGENT", "FAILED",
                                    f"{day}T12:00:00", "照片加载失败 /secret")
        self.assertIn("照片或商品图片不可用", redis.eval.await_args.args)
        self.assertNotIn("secret", str(redis.eval.await_args))
        r = FakeRedis()
        r.terminal[stats.TERMINAL_PREFIX + str(day)] = {"count:FAILED": "1", "reason:库存不足": "1"}
        self.assertEqual((await stats.collect_platform_stats(r, day, day))["failureReasons"], {"库存不足": 1})

    async def test_retained_actual_counts_and_scope(self):
        redis = FakeRedis()
        day = date.today() - timedelta(days=1)
        earlier = day - timedelta(days=1)
        redis.add_task("a", f"{day}T00:00:00", createdAt=f"{earlier}T23:59:58", errorMsg="secret")
        redis.add_task("b", f"{day}T23:59:59", status="FAILED", kind="OUTFIT_PRODUCT")
        redis.add_task("c", f"{day}T12:00:00", status="PROCESSING")
        redis.add_task("d", f"{earlier}T23:59:59")
        redis.add_task("e", f"{day}T12:00:00", kind="MODEL")
        redis.add_task("f", None, status="FAILED")
        redis.traces["ai:tools:42:a:trace"] = [json.dumps(row) for row in [
            {"action": "model", "status": "success", "milliseconds": 700, "prompt": "private"},
            {"action": "weather", "status": "success", "milliseconds": 10, "arguments": "private"},
            {"action": "weather", "status": "failed", "milliseconds": 20},
            {"action": "weather", "status": "task_memory", "milliseconds": 0},
            {"action": "weather", "status": "duplicate", "milliseconds": 0},
            {"action": "model", "status": "failed", "milliseconds": None},
        ]]
        redis.receipts[stats.RECEIPT_PREFIX + "42"] = {
            "a": json.dumps({"receipt": {"accepted": True, "acceptedAction": "cart", "cartSyncStatus": "synced",
                                                "finishedAt": f"{day}T00:00:00"}, "payload": "private"}),
            "b": json.dumps({"receipt": {"accepted": True, "acceptedAction": "cart", "finishedAt": f"{day}T23:59:59"}}),
            "old": json.dumps({"receipt": {"accepted": True, "finishedAt": f"{earlier}T23:59:59"}}),
            "feedback": json.dumps({"receipt": {"accepted": True, "finishedAt": f"{day}T12:00:00"}}),
        }
        redis.terminal[stats.TERMINAL_PREFIX + str(day)] = {"count:SUCCESS": "2", "count:FAILED": "1"}
        result = await stats.collect_platform_stats(redis, day, day)
        retained = result["retainedTasks"]
        self.assertEqual(retained["observed"], 3)
        self.assertEqual(retained["undatedExcluded"], 1)
        self.assertEqual(retained["success"], {"numerator": 1, "denominator": 2, "rate": .5})
        self.assertEqual(retained["failuresByTaskType"]["OUTFIT_PRODUCT"]["FAILED"], 1)
        self.assertEqual(retained["traceTasks"], 1)
        self.assertEqual(retained["toolSuccess"]["denominator"], 2)
        self.assertEqual(retained["trace"]["tool"]["duplicate"], 1)
        self.assertEqual(retained["latency"]["tool"], {"samples": 2, "totalMilliseconds": 30, "averageMilliseconds": 15})
        self.assertEqual(retained["latency"]["model"]["samples"], 1)
        self.assertEqual(retained["latency"]["generation"]["averageMilliseconds"], 2000)
        self.assertIsNone(retained["tokenUsage"])
        self.assertEqual(result["acceptanceReceipts"]["observed"], 3)
        self.assertEqual(result["acceptanceReceipts"]["actions"]["other"], 1)
        self.assertEqual(result["acceptanceReceipts"]["cartSynced"]["rate"], .5)
        self.assertEqual(result["acceptanceReceipts"]["cartConversion"]["rate"], 1 / 3)
        self.assertEqual(result["terminalDays"][0]["observed"], 3)
        self.assertEqual(result["terminalSummary"]["daysWithEvidence"], 1)
        self.assertEqual(result["terminalSummary"]["success"]["denominator"], 3)
        self.assertFalse(result["scope"]["completeHistory"])
        serialized = json.dumps(result)
        for forbidden in ("private", "secret", "userId", "taskId", "arguments", "prompt"):
            self.assertNotIn(forbidden, serialized)

    async def test_empty_and_range(self):
        day = date.today()
        result = await stats.collect_platform_stats(FakeRedis(), day, day)
        self.assertEqual(result["terminalDays"], [])
        self.assertIsNone(result["retainedTasks"]["success"]["rate"])
        self.assertIsNone(result["retainedTasks"]["latency"]["generation"]["averageMilliseconds"])
        self.assertIsNone(result["acceptanceReceipts"]["cartSynced"]["rate"])
        for start, end in [(day, day - timedelta(days=1)), (day - timedelta(days=90), day),
                           (day, day + timedelta(days=1))]:
            with self.assertRaises(ValueError):
                await stats.collect_platform_stats(FakeRedis(), start, end)

    async def test_terminal_hook_minimal_payload_and_failure_is_nonfatal(self):
        redis = AsyncMock()
        stamp = f"{date.today()}T12:00:00"
        await stats.record_terminal(redis, "private-task", "OUTFIT_AGENT", "SUCCESS", stamp)
        args = redis.eval.await_args.args
        self.assertEqual(args[2], stats.TERMINAL_PREFIX + str(date.today()))
        self.assertTrue(args[3].startswith("task:"))
        self.assertNotIn("private-task", str(args))
        self.assertEqual(args[-1], 90 * 86400)
        await stats.record_terminal(redis, "private-task", "MODEL", "SUCCESS", stamp)
        self.assertEqual(redis.eval.await_count, 1)
        redis.eval.side_effect = RuntimeError("offline")
        await stats.record_terminal(redis, "private-task", "OUTFIT_AGENT", "FAILED", stamp)

    async def test_scan_failure_not_zero(self):
        redis = FakeRedis()
        redis.tasks[stats.TASK_PREFIX + "a"] = "{}"
        with patch.object(stats, "MAX_SCAN_ROWS", 0):
            with self.assertRaises(RuntimeError):
                await stats.collect_platform_stats(redis, date.today(), date.today())


class FixedEvaluationTest(unittest.TestCase):
    def test_fixed_dataset_actual_policy_results(self):
        result = evaluation.run_fixed_evaluation()
        self.assertEqual(result["dataset"], "mall-policy-v2")
        self.assertFalse(result["modelEvaluated"])
        self.assertEqual(result["total"], 16)
        self.assertEqual([(m["numerator"], m["denominator"]) for m in result["metrics"]],
                         [(0, 6), (6, 6), (0, 6), (6, 6)])
        self.assertEqual(result["passed"], result["total"], result["cases"])
        self.assertEqual(result, evaluation.run_fixed_evaluation())

    def test_failures_are_not_hardcoded_to_pass(self):
        with patch.object(evaluation, "within_purchase_budget", return_value=False):
            result = evaluation.run_fixed_evaluation()
        self.assertLess(result["passed"], result["total"])
        self.assertFalse(result["cases"][0]["passed"])


if __name__ == "__main__":
    unittest.main()
