"""Temporary, owner-scoped photo sessions. Originals never leave Redis for storage."""
import base64
import binascii
import io
import re
import time
import uuid

import redis.asyncio as aioredis
from PIL import Image, UnidentifiedImageError

from shared.qdrant_client.user_memory import ERASED_USER_KEY_PREFIX

PHOTO_SESSION_TTL = 1800
PHOTO_SESSION_PREFIX = "ai:photo:session:v2:"
_LEGACY_PREFIXES = ("ai:photo:session:", "ai:photo:session:url:")
MAX_PHOTO_SIZE = 10 * 1024 * 1024
_MAX_ENCODED = 4 * ((MAX_PHOTO_SIZE + 2) // 3)
_MAX_SESSIONS = 32
_SESSION_ID = re.compile(r"[0-9a-f]{32}")
_LEGACY_SESSION_ID = re.compile(r"[0-9a-f]{12}")

# Atomic publication and erasure, including a generation fence for an upload
# whose image validation was in progress when the user cleared their photos.
_UPLOAD = """
if redis.call('EXISTS', KEYS[1]) == 1 then return -1 end
if (redis.call('GET', KEYS[2]) or '') ~= ARGV[1] then return -2 end
redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', ARGV[2])
if redis.call('ZCARD', KEYS[3]) >= tonumber(ARGV[3]) then return -3 end
redis.call('SET', KEYS[4], ARGV[4], 'EX', ARGV[5])
redis.call('ZADD', KEYS[3], ARGV[6], KEYS[4])
redis.call('EXPIRE', KEYS[3], ARGV[5])
return 1
"""
_CLEAR = """
redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
for _, key in ipairs(redis.call('ZRANGE', KEYS[2], 0, -1)) do
    if string.sub(key, 1, string.len(ARGV[3])) == ARGV[3] then
        redis.call('UNLINK', key)
    end
end
redis.call('DEL', KEYS[2])
return 1
"""
_READ = """
if redis.call('EXISTS', KEYS[1]) == 1 then return false end
return redis.call('GET', KEYS[2])
"""


class PhotoSessionConflict(ValueError):
    """The account or photo session changed; caller must retry explicitly."""


class PhotoTooLarge(ValueError):
    pass


def _owner_prefix(user_id: int) -> str:
    if type(user_id) is not int or user_id <= 0:
        raise ValueError("无效用户身份")
    return f"{PHOTO_SESSION_PREFIX}{user_id}:"


def owned_photo_key(user_id: int, session_key: str | None) -> str | None:
    """Resolve only the canonical key belonging to the authenticated owner."""
    prefix = _owner_prefix(user_id)
    owner, sep, session_id = (session_key or "").partition(":")
    if sep and owner == str(user_id) and _SESSION_ID.fullmatch(session_id):
        return prefix + session_id
    return None


def normalize_photo(value: str) -> str:
    """Accept raw base64 or a JPEG/PNG data URI, and retain canonical base64."""
    if len(value) > _MAX_ENCODED + 32:
        raise PhotoTooLarge("照片不能超过 10MB")
    declared_format = None
    if value.startswith("data:"):
        header, _, value = value.partition(",")
        declared_format = {"data:image/jpeg;base64": "JPEG", "data:image/png;base64": "PNG"}.get(header)
        if not declared_format:
            raise ValueError("仅支持 JPG/PNG 图片")
    if len(value) > _MAX_ENCODED:
        raise PhotoTooLarge("照片不能超过 10MB")
    try:
        data = base64.b64decode(value, validate=True)
    except (ValueError, binascii.Error) as exc:
        raise ValueError("照片编码无效") from exc
    if len(data) > MAX_PHOTO_SIZE:
        raise PhotoTooLarge("照片不能超过 10MB")
    try:
        with Image.open(io.BytesIO(data)) as image:
            if image.format not in ("JPEG", "PNG") or (declared_format and image.format != declared_format):
                raise ValueError("仅支持 JPG/PNG 图片")
            if image.width * image.height > 40_000_000:
                raise ValueError("照片分辨率过大")
            image.verify()
    except (UnidentifiedImageError, OSError, SyntaxError, Image.DecompressionBombError) as exc:
        raise ValueError("照片文件无效") from exc
    return base64.b64encode(data).decode("ascii")


class PhotoSessionService:
    def __init__(self, redis: aioredis.Redis):
        self.redis = redis

    async def upload_photo(self, user_id: int, photo_base64: str) -> str:
        import asyncio
        prefix = _owner_prefix(user_id)
        generation_key = f"ai:photo:generation:{user_id}"
        generation = await self.redis.get(generation_key) or ""
        normalized = await asyncio.to_thread(normalize_photo, photo_base64)
        session_id = uuid.uuid4().hex
        now = time.time()
        result = await self.redis.eval(
            _UPLOAD, 4, f"{ERASED_USER_KEY_PREFIX}{user_id}", generation_key,
            f"ai:photo:index:{user_id}", prefix + session_id,
            generation, now, _MAX_SESSIONS, normalized, PHOTO_SESSION_TTL, now + PHOTO_SESSION_TTL,
        )
        if result != 1:
            raise PhotoSessionConflict("照片会话已变更或数量过多，请清除后重试")
        return f"{user_id}:{session_id}"

    async def get_photo(self, user_id: int, session_key: str | None) -> str | None:
        key = owned_photo_key(user_id, session_key)
        if key is None:
            return None
        return await self.redis.eval(_READ, 2, f"{ERASED_USER_KEY_PREFIX}{user_id}", key)

    async def clear_photo(self, user_id: int) -> None:
        prefix = _owner_prefix(user_id)
        await self.redis.eval(
            _CLEAR, 2, f"ai:photo:generation:{user_id}", f"ai:photo:index:{user_id}",
            uuid.uuid4().hex, PHOTO_SESSION_TTL, prefix,
        )
        # Remove only exact legacy owner/session keys, including the old
        # single-device key. Legacy URL objects themselves are not deleted:
        # they may already be referenced by explicitly saved historic records.
        for legacy in _LEGACY_PREFIXES:
            legacy_owner = f"{legacy}{user_id}"
            await self.redis.delete(legacy_owner)
            async for key in self.redis.scan_iter(match=legacy_owner + ":*", count=100):
                text = key.decode() if isinstance(key, bytes) else key
                if text.startswith(legacy_owner + ":") and _LEGACY_SESSION_ID.fullmatch(text[len(legacy_owner) + 1:]):
                    await self.redis.delete(key)


async def read_photo(redis, user_id: int, session_key: str | None) -> str | None:
    return await PhotoSessionService(redis).get_photo(user_id, session_key)
