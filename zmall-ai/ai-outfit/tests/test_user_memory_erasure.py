import asyncio
import unittest
from types import SimpleNamespace
from unittest.mock import ANY, AsyncMock, Mock, call, patch

from fastapi import HTTPException

from app.api import internal_account
from shared.qdrant_client.user_preference import UserPreferenceUpdater

from shared.qdrant_client.user_memory import (
    COLLECTION_USER_MEMORIES,
    delete_user_memories,
)


class UserMemoryErasureTest(unittest.TestCase):
    def test_deletes_only_the_three_personal_memory_collections_for_user(self):
        client = Mock()
        client.get_collections.return_value.collections = [
            SimpleNamespace(name=name)
            for name in (*COLLECTION_USER_MEMORIES, "item_style")
        ]

        deleted = delete_user_memories(client, 42)

        self.assertEqual(deleted, 3)
        self.assertEqual(
            [call.kwargs["collection_name"] for call in client.delete.call_args_list],
            list(COLLECTION_USER_MEMORIES),
        )
        for call in client.delete.call_args_list:
            self.assertTrue(call.kwargs["wait"])
            self.assertEqual(call.kwargs["points_selector"].filter.must[0].key, "user_id")
            self.assertEqual(
                call.kwargs["points_selector"].filter.must[0].match.value,
                42,
            )

    def test_missing_memory_collections_are_idempotently_skipped(self):
        client = Mock()
        client.get_collections.return_value.collections = [SimpleNamespace(name="item_style")]

        self.assertEqual(delete_user_memories(client, 42), 0)
        client.delete.assert_not_called()

    def test_refuses_reserved_or_invalid_user_ids(self):
        client = Mock()

        with self.assertRaises(ValueError):
            delete_user_memories(client, 0)
        client.get_collections.assert_not_called()

    def test_preference_write_is_blocked_for_erased_account(self):
        client = Mock()
        redis = AsyncMock()
        redis.exists.return_value = 1
        updater = UserPreferenceUpdater(SimpleNamespace(get_client=lambda: client), redis=redis)

        self.assertFalse(
            asyncio.run(updater.upsert_preference(42, dislike_colors=["red"]))
        )
        client.upsert.assert_not_called()

    def test_racing_preference_write_purges_after_tombstone_appears(self):
        client = Mock()
        redis = AsyncMock()
        redis.exists.side_effect = [0, 1]
        updater = UserPreferenceUpdater(SimpleNamespace(get_client=lambda: client), redis=redis)
        write = Mock(return_value=True)

        with patch("shared.qdrant_client.user_preference.delete_user_memories") as purge:
            result = asyncio.run(updater._write_if_account_active(42, write))

        self.assertFalse(result)
        write.assert_called_once_with()
        purge.assert_called_once_with(client, 42)

    def test_internal_erasure_requires_matching_user_identity_and_sets_tombstone(self):
        redis = AsyncMock()
        redis.set.return_value = True
        async def empty_keys(**kwargs):
            if False:
                yield None
        redis.scan_iter = Mock(side_effect=empty_keys)
        searcher = SimpleNamespace(client=Mock())
        request = SimpleNamespace(state=SimpleNamespace(user_id=42))

        with patch.object(internal_account, "get_redis", new=AsyncMock(return_value=redis)), \
                patch.object(internal_account, "get_qdrant_searcher", new=AsyncMock(return_value=searcher)), \
                patch.object(internal_account, "PhotoSessionService") as photo_service, \
                patch.object(internal_account, "delete_user_memories") as purge:
            photo_service.return_value.clear_photo = AsyncMock()
            result = asyncio.run(internal_account.erase_user_memory(42, request))

        photo_service.assert_called_once_with(redis)
        photo_service.return_value.clear_photo.assert_awaited_once_with(42)
        self.assertEqual(result, {"deleted": True})
        self.assertEqual(redis.set.await_args_list, [
            call("account:erased:42", "1"),
            call("lock:user_preference:42", ANY, nx=True, px=30000),
        ])
        redis.delete.assert_any_await("ai:profile:user:42", "ai:outfit:seen:42")
        purge.assert_called_once_with(searcher.client, 42)

    def test_internal_erasure_rejects_a_different_user_identity(self):
        request = SimpleNamespace(state=SimpleNamespace(user_id=99))

        with self.assertRaises(HTTPException) as caught:
            asyncio.run(internal_account.erase_user_memory(42, request))

        self.assertEqual(caught.exception.status_code, 403)

    def test_internal_erasure_returns_503_when_redis_is_unavailable(self):
        redis = AsyncMock()
        redis.set.side_effect = ConnectionError("Redis unavailable")
        request = SimpleNamespace(state=SimpleNamespace(user_id=42))

        with patch.object(internal_account, "get_redis", new=AsyncMock(return_value=redis)), \
                patch.object(internal_account, "get_qdrant_searcher", new=AsyncMock()) as get_searcher, \
                self.assertLogs(internal_account.logger, level="ERROR"), \
                self.assertRaises(HTTPException) as caught:
            asyncio.run(internal_account.erase_user_memory(42, request))

        self.assertEqual(caught.exception.status_code, 503)
        get_searcher.assert_not_awaited()


if __name__ == "__main__":
    unittest.main()
