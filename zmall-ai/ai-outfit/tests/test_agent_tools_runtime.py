import json
import unittest
from unittest.mock import AsyncMock, patch

from app.services.agent_tool_runtime import GovernedTools
from shared.model_client.llm_client import LlmClient


class Pipeline:
    def __init__(self, redis): self.redis, self.operations = redis, []
    async def __aenter__(self): return self
    async def __aexit__(self, *args): pass
    def __getattr__(self, name):
        def command(*args): self.operations.append((name, args)); return self
        return command
    async def execute(self): self.redis.calls.extend(self.operations)


class Redis:
    def __init__(self): self.cache, self.calls = {}, []
    def pipeline(self, **kw): return Pipeline(self)
    async def eval(self, script, count, *args):
        if args[1] in self.cache:
            return None if "return redis.call('get'" in script else 0
        if "return redis.call('get'" in script:
            return self.cache.get(args[0])
        if "rpush" in script:
            self.calls.append(("trace", args[2]))
            return 1
        if "redis.call('set'" in script:
            self.cache[args[0]] = args[2]
            return 1
        raise AssertionError("Unexpected Redis script")
    async def exists(self, key): return int(key in self.cache)
    async def get(self, key): return self.cache.get(key)
    async def set(self, key, value, **kw): self.cache[key] = value


class GovernanceTest(unittest.IsolatedAsyncioTestCase):
    async def test_empty_result_and_reported_usage_only_once(self):
        tools = self.tools()
        tools.executor.execute.return_value = {"items": []}
        for _ in range(2):
            await tools.execute("get_item_details", {"item_ids": [1]})
        await tools.after_round(True, .2, {"prompt_tokens": 10, "completion_tokens": 7})
        await tools.after_round(True, .2, None)
        counts = [args[1:] for op, args in tools.redis.calls if op == "hincrby"]
        self.assertEqual(counts.count(("select:get_item_details:empty", 1)), 1)
        self.assertEqual(counts.count(("tokens", 17)), 1)
        self.assertEqual(counts.count(("tokenSamples", 1)), 1)
        self.assertEqual(counts.count(("select:model:success", 1)), 2)

    def tools(self, redis=None, user=1, task="task"):
        return GovernedTools(redis or Redis(), AsyncMock(), user, task, "select")

    async def test_erased_account_denies_before_external_tool(self):
        r=Redis(); r.cache["account:erased:1"]="1"; tools=self.tools(r)
        self.assertIn("error", await tools.execute("get_item_details", {}))
        tools.executor.execute.assert_not_called()

    async def test_calls_above_old_daily_limit_ignore_legacy_counters(self):
        r=Redis(); r.cache["ai:tools:budget:1:20261207"]="100000"
        tools=self.tools(r); tools.executor.execute.return_value={"price":10}
        for _ in range(301):
            self.assertTrue(await tools.before_round())
            self.assertEqual(await tools.execute("call_price_balance", {}), {"price":10})
        self.assertEqual(tools.executor.execute.await_count,301)
        self.assertEqual(r.cache,{"ai:tools:budget:1:20261207":"100000"})

    async def test_erasure_blocks_previously_cached_tool_result(self):
        tools=self.tools(); tools.executor.execute.return_value={"hint":"casual"}
        await tools.execute("call_trending_styles", {})
        tools.redis.cache["account:erased:1"]="1"
        self.assertFalse(await tools.before_round())
        self.assertIn("error",await tools.execute("call_trending_styles", {}))
        self.assertEqual(tools.executor.execute.await_count,1)

    async def test_task_memory_reuses_trend_only(self):
        tools=self.tools(); tools.executor.execute.return_value={"hint":"casual"}
        self.assertEqual(await tools.execute("call_trending_styles", {}), {"hint":"casual"})
        await tools.execute("call_trending_styles", {})
        self.assertEqual(tools.executor.execute.await_count,1)

    async def test_mutable_price_is_never_cached(self):
        tools=self.tools(); tools.executor.execute.return_value={"price":10}
        await tools.execute("call_price_balance", {})
        await tools.execute("call_price_balance", {})
        self.assertEqual(tools.executor.execute.await_count,2)

    async def test_error_not_cached_and_trace_has_no_payload(self):
        tools=self.tools(); tools.executor.execute.return_value={"error":"SECRET"}
        await tools.execute("search_fashion_trend", {"query":"PRIVATE"})
        self.assertEqual(tools.redis.cache,{})
        self.assertNotIn("SECRET",json.dumps(tools.redis.calls))
        self.assertNotIn("PRIVATE",json.dumps(tools.redis.calls))

    async def test_cache_is_user_and_task_scoped(self):
        self.assertNotEqual(self.tools(user=1).prefix,self.tools(user=2).prefix)
        self.assertNotEqual(self.tools(task="one").prefix,self.tools(task="two").prefix)

    async def test_tool_exception_returns_safe_failure(self):
        tools=self.tools();tools.executor.execute.side_effect=RuntimeError("SECRET")
        result=await tools.execute("get_item_details",{})
        self.assertIn("error",result);self.assertNotIn("SECRET",json.dumps(result))


class LoopResultTest(unittest.IsolatedAsyncioTestCase):
    async def test_history_influences_actual_request_and_usage_is_recorded(self):
        from types import SimpleNamespace
        executor = GovernedTools(Redis(), AsyncMock(), 2, "new-task", "select")
        from datetime import date
        async def history(day, fields):
            counts = {"select:get_item_details:empty": 8, "select:call_price_balance:success": 5}
            return [counts.get(name) if day.endswith(str(date.today())) else None for name in fields]
        executor.redis.hmget = history
        http = AsyncMock()
        http.__aenter__.return_value = http
        http.post.return_value = SimpleNamespace(status_code=200, json=lambda: {
            "choices": [{"message": {"content": '{"choices":[{"outfit_idx":0}]}'}}],
            "usage": {"total_tokens": 127}})
        with patch("shared.model_client.llm_client.httpx.AsyncClient", return_value=http):
            await self.client().react_select_outfits([{"items": []}], {}, executor)
        payload = http.post.call_args.kwargs["json"]
        self.assertEqual(payload["tools"][0]["function"]["name"], "call_price_balance")
        self.assertEqual(payload["tools"][-1]["function"]["name"], "final_answer")
        self.assertIn("近一周", payload["messages"][0]["content"])
        self.assertIn(("tokens", 127), [a[1:] for op, a in executor.redis.calls if op == "hincrby"])

    def client(self): return LlmClient(api_url="https://example.invalid/v1", api_key="test")

    async def test_selector_rejects_invalid_duplicate_and_boolean_indexes(self):
        client=self.client()
        with patch.object(client,"_outfit_tool_loop",new=AsyncMock(return_value={"choices":[
            {"outfit_idx":99},{"outfit_idx":True},{"outfit_idx":1},{"outfit_idx":1}]})):
            result=await client.react_select_outfits([{},{}],{},None)
        self.assertEqual([r["outfit_idx"] for r in result],[1])

    async def test_reflection_requires_complete_valid_reviews(self):
        client=self.client()
        with patch.object(client,"_outfit_tool_loop",new=AsyncMock(return_value={"reviews":[
            {"outfit_idx":0,"pass":True,"issues":[]}]})):
            rows=await client.react_reflect_outfits([{},{}],{},None,None)
        self.assertTrue(rows[0]["pass"]);self.assertFalse(rows[1]["pass"])


    async def test_last_round_forces_final_and_disables_qwen_thinking(self):
        from types import SimpleNamespace
        from unittest.mock import MagicMock
        client = self.client()
        client.text_model = "qwen3.5-flash"
        executor = AsyncMock()
        executor.before_round.return_value = True
        executor.execute.return_value = {"hint": "available"}
        http = AsyncMock()
        http.__aenter__.return_value = http
        answers = [
            {"tool_calls": [{"id": "t1", "function": {"name": "call_trending_styles", "arguments": "{}"}}]},
            {"tool_calls": [{"id": "t2", "function": {"name": "call_trending_styles", "arguments": "{}"}}]},
            {"tool_calls": [{"id": "t3", "function": {"name": "final_answer", "arguments": '{"choices":[{"outfit_idx":0,"reason":"fits"}]}'}}]},
        ]
        http.post.side_effect = [SimpleNamespace(status_code=200, json=lambda a=a: {"choices":[{"message":a}]}) for a in answers]
        with patch("shared.model_client.llm_client.httpx.AsyncClient", return_value=http):
            result = await client.react_select_outfits([{"items":[]}],{},executor)
        self.assertEqual(result[0]["outfit_idx"],0)
        self.assertEqual(http.post.call_args_list[-1].kwargs["json"]["tool_choice"]["function"]["name"],"final_answer")
        self.assertFalse(http.post.call_args_list[-1].kwargs["json"]["enable_thinking"])

    async def test_unavailable_reflection_does_not_trigger_quality_repairs(self):
        client=self.client()
        # Unavailable model returns the exact provided technical fallback.
        async def unavailable(**kwargs): return kwargs["fallback_result"]
        with patch.object(client,"_react_loop_with_tools",side_effect=unavailable):
            self.assertEqual(await client.react_reflect_outfits([{}],{},None,None),[])


    async def test_decision_price_tool_passes_product_objects(self):
        from app.tools.decision_tool_executor import DecisionToolExecutor
        from app.core.config import settings
        async def run_tool(name, coroutine, **kwargs):
            return await coroutine
        with patch.object(settings,"price_tool_enabled",True), patch(
                "app.tools.decision_tool_executor.call_with_check",side_effect=run_tool):
            result=await DecisionToolExecutor().execute("call_price_balance",
                             {"items":[{"price":10000},{"price":20000}]})
        self.assertEqual(result["ratio"],2.0)
        invalid=await DecisionToolExecutor().execute("call_price_balance",{"items":[[100,200]]})
        self.assertIn("error",invalid)
        invalid=await DecisionToolExecutor().execute("call_price_balance",[])
        self.assertIn("error",invalid)
