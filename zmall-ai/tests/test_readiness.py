import sys
import ast
import asyncio
import json
import unittest
from pathlib import Path
from types import SimpleNamespace as NS
from unittest.mock import AsyncMock, Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))


class ReadinessTests(unittest.IsolatedAsyncioTestCase):
    async def test_collection_initialization_recovers_after_initial_outage(self):
        from shared.readiness import CollectionInitializer, readiness_status
        names = {"item_style"}
        attempts = 0
        def initialize():
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                raise OSError("startup outage")
            names.add("zmall_user_preference")
        initializer = CollectionInitializer(initialize, retry_interval=0)
        client = NS(get_collections=lambda: NS(collections=[NS(name=name) for name in names]))
        redis = AsyncMock(return_value=NS(ping=AsyncMock(return_value=True)))
        args = (NS(registered=True), {}, redis, client)
        kwargs = dict(required_collections=("item_style", "zmall_user_preference"),
                      initialize_collections=initializer.ensure)
        ready, _ = await readiness_status(*args, **kwargs)
        self.assertFalse(ready)
        ready, _ = await readiness_status(*args, **kwargs)
        self.assertTrue(ready)
        ready, _ = await readiness_status(*args, **kwargs)
        self.assertTrue(ready)
        self.assertEqual(2, attempts)

    async def test_timed_out_initialization_retains_single_gate(self):
        from shared.readiness import CollectionInitializer
        import threading
        released = threading.Event()
        started = threading.Event()
        calls = []
        def initialize():
            calls.append(True)
            started.set()
            released.wait(2)
        initializer = CollectionInitializer(initialize, retry_interval=0)
        try:
            with self.assertRaises(asyncio.TimeoutError):
                await asyncio.wait_for(initializer.ensure(), timeout=0.05)
            self.assertTrue(started.is_set())
            waiting = asyncio.create_task(initializer.ensure())
            await asyncio.sleep(0.02)
            self.assertEqual(1, len(calls))
            released.set()
            await waiting
        finally:
            released.set()

    async def call_ready_endpoint(self, service, probe, behavior_enabled=True):
        # Compile the actual endpoint body, avoiding imports of paid model clients.
        from fastapi.responses import JSONResponse
        path = Path(__file__).resolve().parents[1] / service / "app/main.py"
        source = ast.parse(path.read_text(encoding="utf-8"))
        function = next(node for node in source.body if isinstance(node, ast.AsyncFunctionDef) and node.name == "ready")
        function.decorator_list = []
        module = ast.Module(body=[function], type_ignores=[])
        deps = NS(get_redis=AsyncMock(), get_qdrant_searcher=AsyncMock(return_value=NS(client=Mock())))
        namespace = {"JSONResponse": JSONResponse, "readiness_status": probe, "_registrar": NS(registered=True),
                     "_collection_initializer": NS(ensure=AsyncMock()), "_model_mq_consumer": None, "_item_sync_consumer": None,
                     "_item_sync_dlq_consumer": None, "_user_behavior_consumer": None,
                     "settings": NS(user_behavior_consumer_enabled=behavior_enabled)}
        with patch.dict(sys.modules, {"app.api.deps": deps}):
            exec(compile(module, str(path), "exec"), namespace)
            return await namespace["ready"]()

    async def test_both_service_endpoints_return_503_when_dependency_unready(self):
        for service in ("ai-models", "ai-outfit"):
            probe = AsyncMock(return_value=(False, {"redis": "DOWN", "nacos": "UP"}))
            result = await self.call_ready_endpoint(service, probe)
            self.assertEqual(503, result.status_code)
            self.assertEqual(service, json.loads(result.body)["service"])
            self.assertEqual("DOWN", json.loads(result.body)["checks"]["redis"])
            self.assertIn("item_style", probe.call_args.kwargs["required_collections"])

    async def test_outfit_reports_paused_behavior_without_hiding_other_consumer_failures(self):
        for healthy in (True, False):
            checks = {"consumer_item_sync": "UP" if healthy else "DOWN", "consumer_item_sync_dlq": "UP"}
            probe = AsyncMock(return_value=(healthy, checks))
            result = await self.call_ready_endpoint("ai-outfit", probe, behavior_enabled=False)

            self.assertEqual(200 if healthy else 503, result.status_code)
            self.assertEqual("PAUSED", json.loads(result.body)["checks"]["consumer_user_behavior"])
            self.assertEqual({"item_sync", "item_sync_dlq"}, set(probe.call_args.args[1]))

    async def test_thread_alive_without_broker_is_not_ready(self):
        from shared.readiness import consumer_ready
        consumer = NS(_running=True, _thread=NS(is_alive=lambda: True), _consumer=None)
        self.assertFalse(consumer_ready(consumer))
        consumer._consumer = NS(_running=True, _connection=NS(is_open=True), _channel=NS(is_open=True))
        self.assertTrue(consumer_ready(consumer))
        consumer._consumer._channel.is_open = False
        self.assertFalse(consumer_ready(consumer))

    async def test_dependency_failure_and_registration_propagate(self):
        from shared.readiness import readiness_status
        consumer = NS(_running=True, _thread=NS(is_alive=lambda: True),
                      _consumer=NS(_running=True, _connection=NS(is_open=True), _channel=NS(is_open=True)))
        redis = NS(ping=AsyncMock(return_value=True))
        qdrant = NS(get_collections=Mock(return_value=NS(collections=[])))
        get_redis = AsyncMock(return_value=redis)
        ready, checks = await readiness_status(NS(registered=True), {"model": consumer}, get_redis, qdrant)
        self.assertTrue(ready)
        self.assertEqual("UP", checks["redis"])
        redis.ping.side_effect = OSError("do not expose credentials")
        ready, checks = await readiness_status(NS(registered=False), {"model": consumer}, get_redis, qdrant)
        self.assertFalse(ready)
        self.assertEqual("DOWN", checks["redis"])
        self.assertEqual("DOWN", checks["nacos"])
        self.assertNotIn("credentials", str(checks))

    async def test_missing_collections_are_unready(self):
        from shared.readiness import readiness_status
        ready, checks = await readiness_status(NS(registered=True), {},
            AsyncMock(return_value=NS(ping=AsyncMock(return_value=True))),
            NS(get_collections=Mock(return_value=NS(collections=[]))), required_collections=("item_style",))
        self.assertFalse(ready)
        self.assertEqual("DOWN", checks["qdrant"])
