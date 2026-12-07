import fnmatch
import unittest
from app.services.agent_tool_runtime import erase_tool_memory


class Redis:
    def __init__(self, keys):
        self.keys = set(keys)
        self.deleted = []
        self.patterns = []

    async def scan_iter(self, *, match, count):
        self.patterns.append(match)
        for key in list(self.keys):
            if fnmatch.fnmatchcase(key, match):
                yield key

    async def delete(self, *keys):
        self.deleted.append(keys)
        self.keys.difference_update(keys)


class ToolMemoryErasureTest(unittest.IsolatedAsyncioTestCase):
    async def test_removes_only_exact_user_tool_keys_and_daily_budget(self):
        target = {"ai:tools:42:task:trace", "ai:tools:42:task:cache:abc",
                  "ai:tools:budget:42:20261207"}
        others = {"ai:tools:420:task:trace", "ai:tools:budget:420:20261207",
                  "ai:tools:99:task:cache:abc", "ai:tools:budget:99:20261207",
                  "account:erased:42", "ai:task:status:other"}
        redis = Redis(target | others)
        await erase_tool_memory(redis, 42)
        self.assertEqual(redis.keys, others)
        self.assertEqual(redis.patterns, ["ai:tools:42:*", "ai:tools:budget:42:*"])
        await erase_tool_memory(redis, 42)
        self.assertEqual(redis.keys, others)

    async def test_batches_deletes_for_large_task_history(self):
        redis = Redis({f"ai:tools:42:task-{i}:trace" for i in range(205)})
        await erase_tool_memory(redis, 42)
        self.assertEqual([len(batch) for batch in redis.deleted], [100, 100, 5])
        self.assertEqual(redis.keys, set())

    async def test_rejects_glob_characters_and_reserved_ids(self):
        for invalid in ("42*", "42", True, 0, -1):
            redis = Redis({"ai:tools:42:task:trace"})
            with self.assertRaises(ValueError):
                await erase_tool_memory(redis, invalid)
            self.assertEqual(redis.patterns, [])
