"""User-owned memory controls. All mutations serialize with preference/history writes."""
import asyncio
import json
import math
from datetime import datetime

from shared.distributed_lock import DistributedLock
from shared.memory_policy import style_key
from shared.qdrant_client.color_mapping import normalize_color_values
from shared.qdrant_client.user_memory import ERASED_USER_KEY_PREFIX, delete_user_history

POLICY_PREFIX = "ai:memory:policy:"
PROFILE_PREFIX = "ai:profile:user:"
SEEN_PREFIX = "ai:outfit:seen:"


def policy_key(user_id):
    return f"{POLICY_PREFIX}{user_id}"


def empty_policy():
    return {"enabled": True, "revision": 0, "history_floor": 0, "clear_pending": False,
            "corrections": []}


def epoch(value):
    """Java and Python producers send local ISO time, optionally with an offset."""
    try:
        return int(datetime.fromisoformat(value.replace("Z", "+00:00")).timestamp() * 1_000_000)
    except (AttributeError, TypeError, ValueError, OverflowError):
        return 0


def now_epoch():
    return int(datetime.now().timestamp() * 1_000_000)


async def read_policy(redis, user_id):
    """Read the raw policy too, for cache compare-and-set across mutations."""
    if await redis.exists(f"{ERASED_USER_KEY_PREFIX}{user_id}"):
        return {**empty_policy(), "enabled": False, "erased": True}, None
    raw = await redis.get(policy_key(user_id))
    return ({**empty_policy(), **json.loads(raw)} if raw else empty_policy()), raw


def policy_enabled(policy):
    return policy["enabled"] and not policy["clear_pending"] and not policy.get("erased")


async def get_personalization_enabled(redis, user_id):
    """Recommendation history read gate; fail closed when policy is unavailable."""
    try:
        policy, _ = await read_policy(redis, user_id)
        return bool(policy_enabled(policy))
    except Exception:
        return False


def feature_values(dimension, value):
    if dimension == "color":
        return normalize_color_values(value)
    if dimension == "style":
        values = value if isinstance(value, list) else [value]
        return [style_key(v) for v in values if isinstance(v, str) and style_key(v)]
    if dimension == "price":
        return ["all"] if isinstance(value, (int, float)) and math.isfinite(value) and value > 0 else []
    return [str(value).strip()] if value is not None and str(value).strip() else []


def behavior_corrected(policy, payload, *, ingestion=False):
    """Exclude the whole contributing event/vector, not just its displayed label."""
    timestamp = epoch(payload.get("timestamp"))
    fields = {"color": "color", "category": "category", "style": "style_tags",
              "price": "price", "item": "item_id", "task": "task_id"}
    for correction in policy["corrections"]:
        dimension = correction["dimension"]
        if correction.get("revoked"):
            if not ingestion or timestamp > correction["through"]:
                continue
        elif dimension == "item" and timestamp > correction["through"]:
            continue
        if correction["value"] in feature_values(dimension, payload.get(fields[dimension])):
            return True
    return False


async def history_event_allowed(redis, user_id, timestamp, item_id=None, *, task_id=None,
                                category=None, color=None, style_tags=None, price=None):
    """Ingestion gate, to be checked again inside the common user write lock.

    Redis failures propagate for ingestion retries, rather than silently losing events.
    An invalid/missing source time cannot bypass an existing history fence.
    """
    policy, _ = await read_policy(redis, user_id)
    if not policy_enabled(policy):
        return False
    if policy["history_floor"] and epoch(timestamp) <= policy["history_floor"]:
        return False
    return not behavior_corrected(policy, {"timestamp": timestamp, "item_id": item_id,
        "task_id": task_id, "category": category, "color": color, "style_tags": style_tags,
        "price": price}, ingestion=True)


class MemoryUnavailable(RuntimeError):
    pass


class MemoryNotFound(ValueError):
    pass


async def mark_item_correction(redis, user_id, item_id):
    """Explicit rejected item: mask past evidence and fence delayed MQ events."""
    service = MemoryManagementService(redis, None, None, None)
    async with service.lock(user_id) as acquired:
        if not acquired:
            raise MemoryUnavailable("记忆正在更新，请稍后重试")
        policy = await service._active_policy(user_id)
        value = str(int(item_id))
        policy["corrections"] = [c for c in policy["corrections"]
            if (c["dimension"], c["value"]) != ("item", value)]
        policy["corrections"].append({"dimension": "item", "value": value, "through": now_epoch()})
        await service._save_policy(user_id, policy)
    return True


class MemoryManagementService:
    def __init__(self, redis, updater, episode_store, profile_service):
        self.redis = redis
        self.updater = updater
        self.episode_store = episode_store
        self.profile_service = profile_service

    def lock(self, user_id):
        return DistributedLock(self.redis, f"lock:user_preference:{user_id}",
                               wait_timeout=5, lease_timeout=-1)

    async def _active_policy(self, user_id):
        policy, _ = await read_policy(self.redis, user_id)
        if policy.get("erased"):
            raise MemoryNotFound("账号不存在")
        return policy

    async def _save_policy(self, user_id, policy):
        # A raw revision comparison makes stale concurrent cache fills unusable.
        policy["revision"] += 1
        saved = await self.redis.eval("""
            if redis.call('exists', KEYS[4]) == 1 then return 0 end
            redis.call('set', KEYS[1], ARGV[1])
            redis.call('del', KEYS[2], KEYS[3])
            return 1
        """, 4, policy_key(user_id), f"{PROFILE_PREFIX}{user_id}", f"{SEEN_PREFIX}{user_id}",
            f"{ERASED_USER_KEY_PREFIX}{user_id}", json.dumps(policy, ensure_ascii=False))
        if not saved:
            raise MemoryNotFound("账号不存在")

    async def overview(self, user_id):
        async with self.lock(user_id) as acquired:
            if not acquired:
                raise MemoryUnavailable("记忆正在更新，请稍后重试")
            policy = await self._active_policy(user_id)
            preferences = await asyncio.to_thread(self.updater.list_active_preferences, user_id)
            profile = await asyncio.to_thread(self.profile_service.behavior_summary, user_id, policy)
            episodes = [] if policy["clear_pending"] else await asyncio.to_thread(
                self.episode_store.list_active_episodes, user_id)
            await self._active_policy(user_id)
        return {"enabled": bool(policy_enabled(policy)), "clearPending": policy["clear_pending"],
                "preferences": preferences, "behavior": profile, "episodes": episodes,
                "corrections": [c for c in policy["corrections"] if not c.get("revoked")
                                and c["dimension"] in ("color", "style", "category", "price")]}

    async def add_preference(self, user_id, operation_id, created_at, changes):
        async with self.lock(user_id) as acquired:
            if not acquired:
                raise MemoryUnavailable("记忆正在更新，请稍后重试")
            policy = await self._active_policy(user_id)
            if not await self.updater.apply_preference_event_locked(user_id, operation_id, created_at, changes):
                raise MemoryUnavailable("偏好保存未完成，请稍后重试")
            await self._save_policy(user_id, policy)
        return {"saved": True}

    async def change_preference(self, user_id, memory_id, replacement):
        # Strict read and correction in one common lock; distinguish absent from service errors.
        async with self.lock(user_id) as acquired:
            if not acquired:
                raise MemoryUnavailable("记忆正在更新，请稍后重试")
            await self._active_policy(user_id)
            preferences = await asyncio.to_thread(self.updater.list_active_preferences, user_id)
            if not any(row.get("memory_id") == memory_id for row in preferences):
                raise MemoryNotFound("未找到有效偏好")
            corrected = await self.updater.correct_preference_locked(user_id, memory_id, replacement)
            if not corrected:
                raise MemoryUnavailable("偏好修改未完成，请稍后重试")
            policy = await self._active_policy(user_id)
            await self._save_policy(user_id, policy)
        return {"saved": True}

    async def set_enabled(self, user_id, enabled):
        async with self.lock(user_id) as acquired:
            if not acquired:
                raise MemoryUnavailable("记忆正在更新，请稍后重试")
            policy = await self._active_policy(user_id)
            if policy["clear_pending"]:
                raise MemoryUnavailable("上次清除未完成，请先重试清除")
            if policy["enabled"] != enabled:
                policy["enabled"] = enabled
                # On re-enable, reject any messages produced while disabled, including delayed deliveries.
                if enabled:
                    policy["history_floor"] = now_epoch()
                await self._save_policy(user_id, policy)
        return {"enabled": enabled}

    async def clear_history(self, user_id):
        async with self.lock(user_id) as acquired:
            if not acquired:
                raise MemoryUnavailable("记忆正在更新，请稍后重试")
            policy = await self._active_policy(user_id)
            # Disable all history while either collection deletion is in progress. A failed
            # deletion leaves the pending marker durable and cannot be re-enabled accidentally.
            policy["clear_pending"] = True
            policy["history_floor"] = now_epoch()
            await self._save_policy(user_id, policy)
            await asyncio.to_thread(delete_user_history, self.updater.client, user_id)
            policy["history_floor"] = now_epoch()
            policy["clear_pending"] = False
            policy["corrections"] = []
            await self._save_policy(user_id, policy)
            await self._active_policy(user_id)
        return {"cleared": True, "enabled": policy["enabled"]}

    async def correct_behavior(self, user_id, dimension, value):
        async with self.lock(user_id) as acquired:
            if not acquired:
                raise MemoryUnavailable("记忆正在更新，请稍后重试")
            policy = await self._active_policy(user_id)
            if policy["clear_pending"]:
                raise MemoryUnavailable("上次清除未完成，请先重试清除")
            summary = await asyncio.to_thread(self.profile_service.behavior_summary, user_id, policy)
            displayed = {"color": "top_colors", "category": "top_categories", "style": "top_styles"}
            allowed = value in summary.get(displayed.get(dimension), []) if dimension in displayed else (
                dimension == "price" and value == "all" and bool(summary.get("price_distribution")))
            if not allowed:
                raise MemoryNotFound("没有该行为推断项，请刷新后重试")
            normalized = ["all"] if dimension == "price" else feature_values(dimension, value)
            for feature in normalized:
                policy["corrections"] = [c for c in policy["corrections"]
                    if (c["dimension"], c["value"]) != (dimension, feature)]
                policy["corrections"].append({"dimension": dimension, "value": feature, "label": value,
                                              "through": now_epoch()})
            await self._save_policy(user_id, policy)
        return {"corrected": True}

    async def undo_behavior_correction(self, user_id, dimension, value):
        async with self.lock(user_id) as acquired:
            if not acquired:
                raise MemoryUnavailable("记忆正在更新，请稍后重试")
            policy = await self._active_policy(user_id)
            matches = [c for c in policy["corrections"] if c["dimension"] == dimension
                       and c["value"] == value and not c.get("revoked")]
            if not matches:
                raise MemoryNotFound("未找到有效纠错项")
            for correction in matches:
                # Restore already stored evidence; do not accept delayed events
                # generated before the user explicitly revoked the correction.
                correction.update(revoked=True, through=now_epoch())
            await self._save_policy(user_id, policy)
        return {"corrected": False}

    async def correct_episode(self, user_id, task_id):
        async with self.lock(user_id) as acquired:
            if not acquired:
                raise MemoryUnavailable("记忆正在更新，请稍后重试")
            policy = await self._active_policy(user_id)
            if policy["clear_pending"]:
                raise MemoryUnavailable("上次清除未完成，请先重试清除")
            if not await asyncio.to_thread(self.episode_store.supersede_by_task, user_id, task_id,
                                           "user memory management"):
                raise MemoryNotFound("未找到有效采纳记忆")
            policy["corrections"].append({"dimension": "task", "value": task_id, "through": now_epoch()})
            await self._save_policy(user_id, policy)
        return {"corrected": True}
