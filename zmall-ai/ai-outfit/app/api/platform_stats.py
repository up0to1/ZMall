"""Platform-only mall recommendation statistics and fixed regression checks."""
import asyncio
from datetime import date

from fastapi import APIRouter, Depends, HTTPException, Request

from app.api.deps import get_java_client, get_redis
from app.services.platform_evaluation import run_fixed_evaluation
from app.services.platform_stats import collect_platform_stats, validate_range

router = APIRouter(prefix="/api/v1/outfit/agent/platform-stats", tags=["platform-outfit-stats"])


def _java_count(value: object) -> int | None:
    # The Java service serializes SQL COUNT (Long) as a string to preserve precision.
    if isinstance(value, str) and len(value) <= 19 and value.isascii() and value.isdecimal():
        value = int(value)
    return value if type(value) is int and 0 <= value < (1 << 63) else None


async def require_platform_admin(request: Request):
    actor = getattr(request.state, "user_id", None)
    if type(actor) is not int or actor <= 0 or getattr(request.state, "user_role", None) != 3:
        raise HTTPException(status_code=403, detail="需要平台管理员权限")
    # Gateway role is not the authority for current account status. Recheck the
    # active role by existing internal user-service endpoint on every request.
    try:
        java = await get_java_client()
        response = await java._call("user-service", "GET", f"/users/internal/governance/{actor}", user_id=actor)
        if response is not None and response.status_code == 200:
            role = response.json()
            if type(role) is int and role == 3:
                return actor
    except Exception:
        pass
    raise HTTPException(status_code=403, detail="无法确认有效的平台管理员权限")


@router.get("")
async def platform_stats(start: date, end: date, actor: int = Depends(require_platform_admin)):
    try:
        validate_range(start, end)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc)) from exc
    try:
        redis = await get_redis()
        result = await asyncio.wait_for(collect_platform_stats(redis, start, end), timeout=10)
    except Exception as exc:
        raise HTTPException(status_code=503, detail="保留的运行统计暂不可用，请缩短范围或稍后重试") from exc
    try:
        java = await get_java_client()
        response = await java._call("item-service", "GET", "/items/internal/platform-outfit-stats",
                                    user_id=actor, params={"start": start.isoformat(), "end": end.isoformat()})
        if response is None or response.status_code != 200:
            raise RuntimeError("outfit records unavailable")
        data = response.json()
        fields = ("records", "accepted", "notAccepted", "unacted", "orderLinked", "distinctLinkedOrders")
        # Allow-list: never forward row-level data or accidental extra fields.
        records = {field: _java_count(data.get(field)) for field in fields}
        if any(count is None for count in records.values()):
            raise ValueError("invalid aggregate")
        total, accepted = records["records"], records["accepted"]
        records["acceptance"] = {"numerator": accepted, "denominator": total,
                                 "rate": accepted / total if total else None}
        records["orderLinkage"] = {"numerator": records["orderLinked"], "denominator": accepted,
                                   "rate": records["orderLinked"] / accepted if accepted else None}
        paid = _java_count(data.get("paidRecords"))
        if paid is not None and paid <= records["orderLinked"] <= accepted <= total:
            records["paidConversion"] = {"numerator": paid, "denominator": accepted,
                                         "rate": paid / accepted if accepted else None}
            records["overallPaidConversion"] = {"numerator": paid, "denominator": total,
                                                "rate": paid / total if total else None}
        result["outfitRecords"] = records
    except Exception as exc:
        raise HTTPException(status_code=503, detail="搭配记录统计暂不可用") from exc
    return result


@router.get("/evaluation")
async def platform_evaluation(actor: int = Depends(require_platform_admin)):
    return run_fixed_evaluation()
