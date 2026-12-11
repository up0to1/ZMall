import json
import unittest
from unittest.mock import AsyncMock, Mock, patch

from app.services.profile_service import (
    ProfileService, _ERASED_CACHE, _READ_PROFILE, _WRITE_PROFILE,
)


class Redis:
    def __init__(self):
        self.values = {}

    async def exists(self, key):
        return int(key in self.values)

    async def get(self, key):
        return self.values.get(key)

    async def eval(self, script, count, cache, tombstone, policy, *args):
        if script == _READ_PROFILE:
            return _ERASED_CACHE if tombstone in self.values or (self.values.get(policy) or "") != args[1] else self.values.get(cache)
        if script == _WRITE_PROFILE:
            if tombstone in self.values or (self.values.get(policy) or "") != args[2]:
                return 0
            self.values[cache] = args[0]
            return 1
        raise AssertionError("Unexpected script")


class ProfileErasureRaceTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.redis = Redis()
        self.service = ProfileService.__new__(ProfileService)
        self.service._redis = self.redis
        self.profile = {"profile_confidence": 1, "top_styles": ["commute"], "sources": {"style": {}}}
        self.cache = "ai:profile:user:42"
        self.tombstone = "account:erased:42"

    async def test_erased_identity_cannot_read_legacy_cached_profile(self):
        self.redis.values[self.cache] = json.dumps(self.profile)
        self.redis.values[self.tombstone] = "1"
        self.assertEqual(await self.service.get_or_load_profile(42), self.service._empty_profile())

    async def test_erasure_during_aggregation_cannot_recreate_profile_or_return_it(self):
        async def erased_during_read(*args):
            self.redis.values[self.tombstone] = "1"
            return self.profile

        with patch("app.services.profile_service.asyncio.to_thread", side_effect=erased_during_read):
            self.service._aggregate_profile = Mock()
            result = await self.service._aggregate_and_cache(self.cache, 42)
        self.assertEqual(result, self.service._empty_profile())
        self.assertNotIn(self.cache, self.redis.values)

    async def test_erased_identity_does_not_read_personal_sources(self):
        self.redis.values[self.tombstone] = "1"
        with patch("app.services.profile_service.asyncio.to_thread", new_callable=AsyncMock) as aggregate:
            result = await self.service._aggregate_and_cache(self.cache, 42)
        self.assertEqual(result, self.service._empty_profile())
        aggregate.assert_not_awaited()

    async def test_legacy_inferences_are_rebuilt_on_next_read(self):
        self.redis.values[self.cache] = json.dumps({"profile_confidence": 1, "top_styles": ["commute"]})
        self.assertIsNone(await self.service._read_cached_profile(self.cache, 42))

    async def test_active_identity_still_caches_and_reuses_profile(self):
        self.service._aggregate_profile = Mock(return_value=self.profile)
        self.assertEqual(await self.service._aggregate_and_cache(self.cache, 42), self.profile)
        self.assertEqual(await self.service._read_cached_profile(self.cache, 42), self.profile)

    async def test_personalization_mutation_during_aggregation_discards_stale_cache(self):
        from app.services.memory_management import policy_key
        async def disabled_during_read(*args):
            self.redis.values[policy_key(42)] = json.dumps({"enabled":False})
            return self.profile
        self.service._aggregate_profile = Mock()
        with patch("app.services.profile_service.asyncio.to_thread", side_effect=disabled_during_read):
            self.assertEqual(await self.service._aggregate_and_cache(self.cache, 42), self.service._empty_profile())
        self.assertNotIn(self.cache, self.redis.values)

    async def test_unavailable_identity_store_returns_empty_profile(self):
        self.service._redis = AsyncMock()
        self.service._redis.exists.side_effect = ConnectionError("unavailable")
        with patch("app.services.profile_service.asyncio.to_thread", new_callable=AsyncMock) as aggregate:
            result = await self.service._aggregate_and_cache(self.cache, 42)
        self.assertEqual(result, self.service._empty_profile())
        aggregate.assert_not_awaited()

    async def test_write_failure_does_not_return_unverified_personal_profile(self):
        self.service._redis = AsyncMock()
        self.service._redis.exists.return_value = False
        self.service._redis.get.return_value = None
        self.service._redis.eval.side_effect = ConnectionError("unavailable")
        self.service._aggregate_profile = Mock(return_value=self.profile)
        with self.assertLogs("app.services.profile_service", level="WARNING"):
            result = await self.service._aggregate_and_cache(self.cache, 42)
        self.assertEqual(result, self.service._empty_profile())
