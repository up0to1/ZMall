import asyncio
import os
import time
import unittest
from types import SimpleNamespace

from fastapi import FastAPI
from fastapi.testclient import TestClient
from qdrant_client import QdrantClient
from qdrant_client.http.models import Distance, FieldCondition, Filter, MatchValue, PointStruct, VectorParams
from redis import Redis

from app.api.internal_account import router
from app.core.config import settings
from app.core.security import AuthMiddleware
from shared.qdrant_client.user_behavior import COLLECTION_USER_BEHAVIOR, UserBehaviorIndexer
from shared.qdrant_client.user_memory import COLLECTION_USER_MEMORIES
from shared.qdrant_client.user_preference import COLLECTION_USER_PREFERENCE, UserPreferenceUpdater


@unittest.skipUnless(os.getenv("ZMALL_TEST_ERASURE_STORAGE") == "1", "requires isolated Redis and Qdrant")
class UserMemoryErasureStorageTest(unittest.TestCase):
    def test_erasure_removes_only_target_memory_and_can_be_retried(self):
        self.assertEqual(settings.redis_host, "erasure-redis")
        self.assertEqual(settings.qdrant_host, "erasure-qdrant")
        with Redis(host=settings.redis_host, port=settings.redis_port, db=settings.redis_db,
                   socket_timeout=2) as redis:
            qdrant = QdrantClient(host=settings.qdrant_host, port=settings.qdrant_port, timeout=2)
            self.addCleanup(qdrant.close)
            deadline = time.monotonic() + 20
            while True:
                try:
                    redis.ping()
                    existing = qdrant.get_collections().collections
                    break
                except Exception:
                    if time.monotonic() >= deadline:
                        raise
                    time.sleep(0.25)
            self.assertFalse(existing, "expected a fresh, disposable Qdrant instance")
            self.assertEqual(redis.dbsize(), 0, "expected a fresh, disposable Redis instance")

            for name in (*COLLECTION_USER_MEMORIES, "item_style"):
                actual_writer = name in (COLLECTION_USER_PREFERENCE, COLLECTION_USER_BEHAVIOR)
                size = 1024 if actual_writer else 2
                qdrant.create_collection(name, vectors_config=VectorParams(size=size, distance=Distance.COSINE))
                qdrant.upsert(name, points=[
                    PointStruct(id=user, vector=[1.0] + [0.0] * (size - 1), payload={"user_id": user})
                    for user in ((99,) if actual_writer else (42, 99))
                ], wait=True)
            wrapper = SimpleNamespace(get_client=lambda: qdrant)
            preferences = UserPreferenceUpdater(wrapper)
            self.assertTrue(asyncio.run(preferences.upsert_preference(42, dislike_colors=["red"])))
            behavior = UserBehaviorIndexer(wrapper)
            for _ in range(2):
                self.assertTrue(behavior.index_behavior(42, 1, "CART_ADD", "2026-11-09T10:00:00"))
            target = Filter(must=[FieldCondition(key="user_id", match=MatchValue(value=42))])
            self.assertEqual(qdrant.count(COLLECTION_USER_BEHAVIOR, count_filter=target).count, 1)
            redis.set("ai:profile:user:42", "test profile")
            redis.set("ai:profile:user:99", "other profile")

            app = FastAPI()
            app.add_middleware(AuthMiddleware)
            app.include_router(router)
            with TestClient(app) as client:
                path = "/internal/users/42/memory"
                self.assertEqual(client.delete(path).status_code, 401)
                self.assertEqual(client.delete(path, headers={"user-info": "99"}).status_code, 403)
                self.assertEqual(redis.exists("account:erased:42"), 0)
                for _ in range(2):
                    response = client.delete(path, headers={"user-info": "42"})
                    self.assertEqual(response.status_code, 200, response.text)
                    self.assertEqual(response.json(), {"deleted": True})

            for name in COLLECTION_USER_MEMORIES:
                self.assertEqual(qdrant.count(name, count_filter=target).count, 0)
                self.assertEqual([point.id for point in qdrant.retrieve(name, ids=[99])], [99])
            self.assertEqual({point.id for point in qdrant.retrieve("item_style", ids=[42, 99])}, {42, 99})
            self.assertEqual(redis.get("account:erased:42"), b"1")
            self.assertEqual(redis.ttl("account:erased:42"), -1)
            self.assertIsNone(redis.get("ai:profile:user:42"))
            self.assertEqual(redis.get("ai:profile:user:99"), b"other profile")
