"""Portal memory-management API. Identity comes exclusively from gateway middleware."""
import logging
import uuid
from datetime import datetime
from typing import Any, Literal

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, Field, StrictBool

from app.api.deps import get_redis, get_user_episode_store, get_user_preference_updater
from app.services.memory_management import MemoryManagementService, MemoryNotFound
from app.services.profile_service import get_profile_service
from shared.qdrant_client.color_mapping import normalize_color_values

router = APIRouter(prefix="/api/v1/outfit/agent/memory-settings", tags=["记忆管理"])
logger = logging.getLogger(__name__)


class PersonalizationChange(BaseModel):
    enabled: StrictBool


class PreferenceChange(BaseModel):
    kind: Literal["like_color", "dislike_color", "like_style", "dislike_style", "purchase_budget", "preferred_price_range"]
    value: Any

    def normalized(self):
        kind, value = self.kind, self.value
        if kind in ("like_color", "dislike_color", "like_style", "dislike_style"):
            if not isinstance(value, str) or not 0 < len(value.strip()) <= 40:
                raise HTTPException(422, "请输入 1–40 字的偏好")
            value = value.strip()
            if kind.endswith("color"):
                value = normalize_color_values(value)[0]
        else:
            def amount(v):
                return type(v) is int and 0 <= v <= 100_000_000
            if kind == "preferred_price_range":
                if not isinstance(value, list) or len(value) != 2 or not all(map(amount, value)) or value[0] > value[1]:
                    raise HTTPException(422, "请输入有效的预算区间（分）")
            else:
                keys = {"budget_min", "budget_max", "budget_target"}
                if not isinstance(value, dict) or set(value) - keys:
                    raise HTTPException(422, "预算字段不正确")
                value = {key: value.get(key) for key in keys}
                lo, hi, target = (value[key] for key in ("budget_min", "budget_max", "budget_target"))
                if (not any(v is not None for v in value.values()) or
                        any(v is not None and not amount(v) for v in value.values()) or
                        lo is not None and hi is not None and lo > hi or
                        target is not None and (lo is not None or hi is not None)):
                    raise HTTPException(422, "预算金额或范围不正确（分）")
        return {"kind": kind, "value": value}


class BehaviorCorrection(BaseModel):
    dimension: Literal["style", "color", "category", "price"]
    value: str = Field(min_length=1, max_length=100)


async def context(request):
    user_id = getattr(request.state, "user_id", None)
    if user_id is None or user_id <= 0:
        raise HTTPException(401, "请先登录")
    redis = await get_redis()
    service = MemoryManagementService(redis, await get_user_preference_updater(),
                                      await get_user_episode_store(), await get_profile_service())
    return user_id, service


async def perform(request, operation):
    try:
        user_id, service = await context(request)
        return await operation(service, user_id)
    except HTTPException:
        raise
    except MemoryNotFound as exc:
        raise HTTPException(404, str(exc)) from exc
    except Exception as exc:
        logger.warning("Memory management request failed: %s", type(exc).__name__)
        raise HTTPException(503, "记忆服务暂不可用，请稍后重试") from exc


@router.get("")
async def overview(request: Request):
    return await perform(request, lambda s, uid: s.overview(uid))


@router.put("/personalization")
async def personalization(body: PersonalizationChange, request: Request):
    return await perform(request, lambda s, uid: s.set_enabled(uid, body.enabled))


@router.post("/preferences")
async def add_preference(body: PreferenceChange, request: Request):
    change = body.normalized()
    fields = {"like_color": "like_colors", "dislike_color": "dislike_colors",
              "like_style": "like_styles", "dislike_style": "dislike_styles"}
    field = fields.get(change["kind"])
    payload = {field: [change["value"]]} if field else {"preferred_price_range": change["value"]}
    created = datetime.now().isoformat()

    return await perform(request, lambda s, uid: s.add_preference(uid, str(uuid.uuid4()), created, payload))


@router.patch("/preferences/{memory_id}")
async def edit_preference(memory_id: str, body: PreferenceChange, request: Request):
    replacement = body.normalized()
    return await perform(request, lambda s, uid: s.change_preference(uid, memory_id, replacement))


@router.delete("/preferences/{memory_id}")
async def delete_preference(memory_id: str, request: Request):
    return await perform(request, lambda s, uid: s.change_preference(uid, memory_id, None))


@router.post("/behavior/correct")
async def correct_behavior(body: BehaviorCorrection, request: Request):
    return await perform(request, lambda s, uid: s.correct_behavior(uid, body.dimension, body.value))


@router.post("/behavior/undo")
async def undo_behavior(body: BehaviorCorrection, request: Request):
    return await perform(request, lambda s, uid: s.undo_behavior_correction(uid, body.dimension, body.value))


@router.delete("/episodes/{task_id}")
async def remove_episode(task_id: str, request: Request):
    return await perform(request, lambda s, uid: s.correct_episode(uid, task_id))


@router.delete("/history")
async def clear_history(request: Request):
    return await perform(request, lambda s, uid: s.clear_history(uid))
