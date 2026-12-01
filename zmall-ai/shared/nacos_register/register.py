"""Nacos ephemeral registration with retry and observable readiness."""
import asyncio
import json
import socket
import logging
from urllib.parse import urlsplit
import httpx

logger = logging.getLogger(__name__)


class NacosRegistrar:
    def __init__(self, server_addr="192.168.59.128:8848", service_name="ai-models",
                 port=9000, group_name="DEFAULT_GROUP", cluster_name="DEFAULT",
                 username="", password="", register_ip="", retry_interval=5.0):
        self.server_addr = server_addr
        self.base_url = f"http://{server_addr}/nacos/v1/ns/instance"
        self.service_name, self.port = service_name, port
        self.group_name, self.cluster_name = group_name, cluster_name
        self.username, self.password = username, password
        self.ip = register_ip.strip() or self._get_local_ip(server_addr)
        self.retry_interval = retry_interval
        self.registered = False
        self._access_token = None
        self._heartbeat_task = None
        self._stopping = False
        self._client = httpx.AsyncClient(timeout=5.0, trust_env=False)

    @staticmethod
    def _get_local_ip(server_addr):
        # Use the same interface as Nacos, including on Docker networks without internet egress.
        try:
            endpoint = urlsplit(f"//{server_addr}")
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
                sock.connect((endpoint.hostname, endpoint.port or 8848))
                return sock.getsockname()[0]
        except (OSError, TypeError, ValueError):
            try:
                return socket.gethostbyname(socket.gethostname())
            except OSError:
                return "127.0.0.1"

    async def _login(self):
        if not self.username or not self.password:
            return True
        self._access_token = None
        resp = await self._client.post(
            f"http://{self.server_addr}/nacos/v1/auth/login",
            data={"username": self.username, "password": self.password})
        if resp.status_code == 200:
            self._access_token = resp.json().get("accessToken")
        return bool(self._access_token)

    def _auth_params(self):
        return {"accessToken": self._access_token} if self._access_token else {}

    def _instance_params(self):
        return {"serviceName": self.service_name, "ip": self.ip, "port": self.port,
                "groupName": self.group_name, "clusterName": self.cluster_name,
                "ephemeral": "true", **self._auth_params()}

    async def _register_once(self):
        self.registered = False
        try:
            if not self._access_token and not await self._login():
                return False
            resp = await self._client.post(self.base_url, params={
                **self._instance_params(), "weight": 1.0, "enabled": "true", "healthy": "true",
                "metadata": json.dumps({"preserved.register.source": "PYTHON"})})
            self.registered = resp.status_code == 200 and resp.text.strip() == "ok"
            if resp.status_code in (401, 403):
                self._access_token = None
            if not self.registered:
                logger.warning("Nacos registration failed: status=%s", resp.status_code)
        except Exception as exc:
            logger.warning("Nacos registration failed: %s", type(exc).__name__)
        return self.registered

    async def register(self):
        """Attempt now and keep retrying even when the first attempt fails."""
        if self._stopping:
            return False
        result = await self._register_once()
        if self._heartbeat_task is None or self._heartbeat_task.done():
            self._heartbeat_task = asyncio.create_task(self._heartbeat_loop())
        return result

    async def _heartbeat_once(self):
        try:
            resp = await self._client.put(self.base_url + "/beat", params={
                **self._instance_params(),
                "beat": json.dumps({"ip": self.ip, "port": self.port,
                                    "serviceName": self.service_name,
                                    "cluster": self.cluster_name, "weight": 1.0})})
            if resp.status_code in (401, 403):
                self._access_token = None
            # Nacos v1 returns code=20404 when this ephemeral instance was lost.
            self.registered = resp.status_code == 200 and resp.json().get("code", 10200) == 10200
        except Exception as exc:
            self.registered = False
            logger.warning("Nacos heartbeat failed: %s", type(exc).__name__)

    async def _heartbeat_loop(self):
        try:
            while not self._stopping:
                await asyncio.sleep(self.retry_interval)
                if self.registered:
                    await self._heartbeat_once()
                else:
                    await self._register_once()
        except asyncio.CancelledError:
            raise

    async def deregister(self):
        self._stopping = True
        self.registered = False
        if self._heartbeat_task:
            self._heartbeat_task.cancel()
            try:
                await self._heartbeat_task
            except asyncio.CancelledError:
                pass
            self._heartbeat_task = None
        try:
            await self._client.delete(self.base_url, params=self._instance_params())
        except Exception as exc:
            logger.warning("Nacos deregistration failed: %s", type(exc).__name__)
        finally:
            await self._client.aclose()
