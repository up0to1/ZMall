import json
import unittest
from datetime import datetime, timedelta
from unittest.mock import Mock, patch, AsyncMock
from types import SimpleNamespace

from qdrant_client import QdrantClient
from app.services.memory_management import (
    MemoryManagementService, MemoryNotFound, MemoryUnavailable,
    behavior_corrected, get_personalization_enabled, history_event_allowed,
    read_policy, policy_key, epoch,
)
from app.services.profile_service import ProfileService
from shared.qdrant_client.user_preference import UserPreferenceUpdater, UserPreferenceReader
from shared.qdrant_client.user_behavior import UserBehaviorIndexer
from shared.qdrant_client.user_episode import UserEpisodeStore


class LocalRedis:
    def __init__(self):
        self.values = {}

    async def exists(self, key):
        return key in self.values

    async def get(self, key):
        return self.values.get(key)

    async def set(self, key, value, nx=False, **kwargs):
        if nx and key in self.values:
            return False
        self.values[key] = value
        return True

    async def delete(self, *keys):
        for key in keys:
            self.values.pop(key, None)

    async def eval(self, script, count, *args):
        if count == 1:  # DistributedLock release
            if self.values.get(args[0]) == args[1]:
                await self.delete(args[0])
                return 1
            return 0
        if count == 4:
            policy, cache, seen, tombstone, payload = args
            if tombstone in self.values:
                return 0
            self.values[policy] = payload
            await self.delete(cache, seen)
            return 1
        raise AssertionError(script)


def iso(seconds=0):
    return (datetime.now() + timedelta(seconds=seconds)).isoformat()


class MemoryManagementTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.redis = LocalRedis()
        self.client = QdrantClient(':memory:')
        self.addCleanup(self.client.close)
        self.wrapper = Mock()
        self.wrapper.get_client.return_value = self.client
        self.updater = UserPreferenceUpdater(self.wrapper, self.redis)
        self.behavior = UserBehaviorIndexer(self.wrapper)
        self.episodes = UserEpisodeStore(self.wrapper)
        for store in (self.updater, self.behavior, self.episodes):
            store.ensure_collection()
        self.profile = ProfileService(self.redis, self.wrapper, Mock())
        self.service = MemoryManagementService(self.redis, self.updater, self.episodes, self.profile)

    def seed_behavior(self, user=7, color='black', item=1):
        self.assertTrue(self.behavior.index_behavior(user, item, 'CART_ADD', iso(-60), category='上衣',
            color=color, style_tags=['通勤'], price=23000, vector=[1.0]+[0.0]*1023))

    async def test_default_and_switch_replay_fence(self):
        old = iso(-60)
        self.assertTrue(await get_personalization_enabled(self.redis, 7))
        self.assertTrue(await history_event_allowed(self.redis, 7, old))
        await self.service.set_enabled(7, False)
        self.assertFalse(await get_personalization_enabled(self.redis, 7))
        self.assertFalse(await history_event_allowed(self.redis, 7, iso(1)))
        self.assertTrue(await history_event_allowed(self.redis, 8, old))
        await self.service.set_enabled(7, True)
        self.assertFalse(await history_event_allowed(self.redis, 7, old))
        self.assertTrue(await history_event_allowed(self.redis, 7, iso(2)))

    async def test_clear_leaves_explicit_preferences_and_other_users(self):
        self.seed_behavior()
        self.seed_behavior(user=8)
        for uid in (7, 8):
            self.assertTrue(self.episodes.add_episode(uid, 'task-1', [{'itemId':1}], accepted_at=iso(-60)))
        await self.service.add_preference(7, 'op', iso(-30), {'like_styles':['通勤']})
        self.redis.values['ai:profile:user:7'] = 'stale'
        self.redis.values['ai:outfit:seen:7'] = 'stale'
        await self.service.clear_history(7)
        self.assertNotIn('ai:profile:user:7', self.redis.values)
        self.assertNotIn('ai:outfit:seen:7', self.redis.values)
        data = await self.service.overview(7)
        self.assertEqual(data['preferences'][0]['value'], '通勤')
        self.assertEqual(data['episodes'], [])
        self.assertEqual(data['behavior']['signal_count'], 0)
        other = await self.service.overview(8)
        self.assertEqual(other['behavior']['signal_count'], 1)
        self.assertEqual(len(other['episodes']), 1)
        self.assertFalse(await history_event_allowed(self.redis, 7, iso(-60), task_id='task-1'))
        self.assertTrue(await history_event_allowed(self.redis, 7, iso(5)))

    async def test_partial_clear_failure_blocks_history_until_retry(self):
        with patch('app.services.memory_management.delete_user_history', side_effect=IOError):
            with self.assertRaises(IOError):
                await self.service.clear_history(7)
        self.assertFalse(await get_personalization_enabled(self.redis, 7))
        with self.assertRaises(MemoryUnavailable):
            await self.service.set_enabled(7, True)
        self.assertTrue((await self.service.overview(7))['clearPending'])
        await self.service.clear_history(7)
        self.assertTrue(await get_personalization_enabled(self.redis, 7))

    async def test_correct_and_undo_behavior_keeps_delayed_fence(self):
        self.seed_behavior()
        old = iso(-60)
        data = await self.service.overview(7)
        self.assertEqual(data['behavior']['top_colors'], ['黑色'])
        self.assertEqual(data['behavior']['top_categories'], ['上衣'])
        self.assertEqual(data['behavior']['price_distribution']['median'], 23000)
        await self.service.correct_behavior(7, 'color', '黑色')
        data = await self.service.overview(7)
        self.assertEqual(data['behavior']['signal_count'], 0)
        self.assertEqual(data['preferences'], [])
        self.assertFalse(await history_event_allowed(self.redis, 7, old, color='black'))
        self.assertFalse(await history_event_allowed(self.redis, 7, iso(5), color='黑色'))
        self.assertTrue(await history_event_allowed(self.redis, 8, old, color='black'))
        self.assertTrue(await history_event_allowed(self.redis, 7, old, color='blue'))
        await self.service.undo_behavior_correction(7, 'color', '黑色')
        self.assertEqual((await self.service.overview(7))['behavior']['signal_count'], 1)
        self.assertFalse(await history_event_allowed(self.redis, 7, old, color='black'))
        self.assertTrue(await history_event_allowed(self.redis, 7, iso(5), color='black'))

    async def test_preference_correction_prevents_delayed_alias_replay(self):
        await self.service.add_preference(7, 'op', iso(-20), {'dislike_colors':['red']})
        row = (await self.service.overview(7))['preferences'][0]
        with self.assertRaises(MemoryNotFound):
            await self.service.change_preference(8, row['memory_id'], None)
        await self.service.change_preference(7, row['memory_id'], {'kind':'like_color','value':'黑色'})
        await self.service.add_preference(7, 'old', iso(-10), {'dislike_colors':['红色']})
        pref = UserPreferenceReader(self.wrapper).get_preference(7)
        self.assertEqual(pref['dislike_colors'], [])
        self.assertEqual(pref['like_colors'], ['黑色'])
        row = pref['memory_records'][0]
        await self.service.change_preference(7, row['memory_id'], None)
        await self.service.add_preference(7, 'old2', iso(-5), {'like_colors':['black']})
        self.assertEqual((await self.service.overview(7))['preferences'], [])

    async def test_closed_profile_does_not_read_personal_sources(self):
        await self.service.set_enabled(7, False)
        with patch.object(self.profile, '_aggregate_profile') as aggregate:
            result = await self.profile.get_or_load_profile(7)
            self.assertEqual(result['profile_confidence'], 0)
            aggregate.assert_not_called()

    async def test_erasure_blocks_all_memory_control_and_event_writes(self):
        self.redis.values['account:erased:7'] = '1'
        self.assertFalse(await get_personalization_enabled(self.redis, 7))
        self.assertFalse(await history_event_allowed(self.redis, 7, iso(5)))
        with self.assertRaises(MemoryNotFound):
            await self.service.overview(7)
        with self.assertRaises(MemoryNotFound):
            await self.service.set_enabled(7, True)

    async def test_policy_unavailable_fails_closed_without_silent_ack(self):
        with patch.object(self.redis, 'get', AsyncMock(side_effect=ConnectionError)):
            self.assertFalse(await get_personalization_enabled(self.redis, 7))
            with self.assertRaises(ConnectionError):
                await history_event_allowed(self.redis, 7, iso(5))
