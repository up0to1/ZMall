import asyncio
import importlib.util
import os
from pathlib import Path
import sys
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from shared.nacos_register import NacosRegistrar
from shared.nacos_discovery import NacosDiscovery


def response(status=200, body="ok", data=None):
    return SimpleNamespace(status_code=status, text=body, json=lambda: data or {})


class RegistrationTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.r = NacosRegistrar(server_addr="nacos:8848", register_ip="10.1.2.3", retry_interval=0.01)
        await self.r._client.aclose()
        self.r._client = AsyncMock()
        self.r._client.delete.return_value = response()

    async def asyncTearDown(self):
        await self.r.deregister()

    async def test_initial_failure_recovers_and_stop_cancels_retry(self):
        self.r._client.post.side_effect = [response(503), response()]
        self.assertFalse(await self.r.register())
        self.assertFalse(self.r.registered)
        for _ in range(50):
            if self.r.registered:
                break
            await asyncio.sleep(0.01)
        self.assertTrue(self.r.registered)
        self.assertEqual("10.1.2.3", self.r._client.post.call_args.kwargs["params"]["ip"])
        await self.r.deregister()
        calls = self.r._client.post.call_count
        await asyncio.sleep(0.03)
        self.assertEqual(calls, self.r._client.post.call_count)
        self.assertFalse(self.r.registered)

    async def test_expired_token_refresh_and_lost_instance_reregister(self):
        self.r.username, self.r.password = "test", "test-only"
        self.r._client.post.side_effect = [response(data={"accessToken": "old"}), response(),
                                         response(data={"accessToken": "new"}), response(), response()]
        self.assertTrue(await self.r.register())
        self.r._client.put.return_value = response(403)
        await self.r._heartbeat_once()
        self.assertFalse(self.r.registered)
        self.assertTrue(await self.r._register_once())
        self.assertEqual("new", self.r._access_token)
        self.r._client.put.return_value = response(data={"code": 20404})
        await self.r._heartbeat_once()
        self.assertFalse(self.r.registered)
        self.assertTrue(await self.r._register_once())

    async def test_stop_after_initial_failure_cancels_recovery(self):
        self.r._client.post.return_value = response(503)
        self.assertFalse(await self.r.register())
        await self.r.deregister()
        calls = self.r._client.post.call_count
        await asyncio.sleep(0.03)
        self.assertEqual(calls, self.r._client.post.call_count)
        self.assertIsNone(self.r._heartbeat_task)

    async def test_heartbeat_network_failure_removes_readiness(self):
        self.r.registered = True
        self.r._client.put.side_effect = OSError("unavailable")
        await self.r._heartbeat_once()
        self.assertFalse(self.r.registered)

    async def test_discovery_refreshes_expired_token(self):
        d = NacosDiscovery("nacos:8848", "test", "test-only")
        await d._client.aclose()
        d._client = AsyncMock()
        d._access_token = "expired"
        d._client.get.side_effect = [response(403), response(data={"hosts": [{"ip": "item-service", "port": 8081}]})]
        d._client.post.return_value = response(data={"accessToken": "fresh"})
        self.assertEqual("http://item-service:8081", await d.get_service_url("item-service"))
        self.assertEqual("fresh", d._client.get.call_args.kwargs["params"]["accessToken"])
        await d.close()


class ProxyTests(unittest.TestCase):
    def test_registration_address_follows_route_to_nacos_without_internet(self):
        module = "shared.nacos_register.register.socket"
        with patch(module + ".socket") as socket_factory:
            socket = socket_factory.return_value.__enter__.return_value
            socket.getsockname.return_value = ("172.22.0.5", 39871)
            self.assertEqual("172.22.0.5", NacosRegistrar._get_local_ip("nacos:8848"))
            socket.connect.assert_called_once_with(("nacos", 8848))

    def test_qdrant_preserves_bypass_and_adds_container_names(self):
        path = Path(__file__).resolve().parents[1] / "shared/qdrant_client/client.py"
        spec = importlib.util.spec_from_file_location("qdrant_runtime_test", path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with patch.object(module.os, "environ", {"NO_PROXY": "custom.internal", "no_proxy": "another.internal"}), patch.object(module, "QdrantClient"):
            module.QdrantClientWrapper(host="qdrant", proxy_url="http://proxy:8080").get_client()
            for name in ("custom.internal", "another.internal", "qdrant", "nacos", "item-service", "host.docker.internal"):
                self.assertIn(name, os.environ["NO_PROXY"].split(","))
            self.assertEqual(os.environ["NO_PROXY"], os.environ["no_proxy"])


if __name__ == "__main__":
    unittest.main()
