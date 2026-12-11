"""Private service endpoint used by the platform account-erasure saga."""
import asyncio
import logging

from fastapi import APIRouter, HTTPException, Request

from app.api.deps import get_qdrant_searcher, get_redis
from app.services.acceptance_outbox import erase_receipts
from app.services.agent_tool_runtime import erase_tool_memory
from app.services.photo_session import PhotoSessionService
from app.services.memory_management import policy_key
from shared.distributed_lock import DistributedLock
from shared.qdrant_client.user_memory import (
    ERASED_USER_KEY_PREFIX,
    delete_user_memories,
)

logger = logging.getLogger(__name__)
router = APIRouter()


@router.delete("/internal/users/{user_id}/memory")
async def erase_user_memory(user_id: int, request: Request):
    """Tombstone the deleted identity, then remove all of its Qdrant memories."""
    if user_id <= 0:
        raise HTTPException(status_code=400, detail="invalid user id")
    if getattr(request.state, "user_id", None) != user_id:
        raise HTTPException(status_code=403, detail="internal user identity mismatch")

    try:
        redis = await get_redis()
        await redis.set(f"{ERASED_USER_KEY_PREFIX}{user_id}", "1")
        await PhotoSessionService(redis).clear_photo(user_id)
        await erase_receipts(redis, user_id)
        await erase_tool_memory(redis, user_id)
        await redis.delete(f"ai:profile:user:{user_id}", f"ai:outfit:seen:{user_id}")
        searcher = await get_qdrant_searcher()
        async with DistributedLock(
            redis, f"lock:user_preference:{user_id}", wait_timeout=10, lease_timeout=30,
        ) as acquired:
            if not acquired:
                raise RuntimeError("user memory write lock is busy")
            await asyncio.to_thread(delete_user_memories, searcher.client, user_id)
            await redis.delete(policy_key(user_id))
    except Exception as exc:
        logger.exception("Account memory erasure failed: user_id=%s", user_id)
        raise HTTPException(status_code=503, detail="user memory store unavailable") from exc

    return {"deleted": True}
