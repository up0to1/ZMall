"""Read-only aggregates for retained mall outfit observations, not a complete history."""
import asyncio
import hashlib
import json
import logging
from datetime import date, datetime, timedelta

logger = logging.getLogger(__name__)
TASK_PREFIX = "ai:task:status:"
RECEIPT_PREFIX = "outfit:memory:user:"
TERMINAL_PREFIX = "ai:platform:outfit:terminal:"
CALL_PREFIX = "ai:platform:outfit:calls:"
PHASES = ("select", "reflect", "repair")
TOOLS = ("re_search", "get_item_details", "call_price_balance", "call_trending_styles")
CALL_METRICS = ("success", "empty", "failed", "milliseconds")
FAILURE_RULES = {
    "超时": ("超时", "timeout", "timed out"),
    "额度不足": ("额度不足", "积分不足", "余额不足"),
    "请求限流": ("限流", "429"),
    "照片或商品图片不可用": ("照片", "图片", "404"),
    "库存不足": ("缺货", "库存不足", "已售罄"),
    "无合适搭配": ("没有符合", "未找到", "无可用", "候选不足"),
    "试穿生成失败": ("换装", "试穿", "vton"),
    "服务中断": ("中断", "重启"),
    "其他失败": (),
}
TASK_TYPES = {"OUTFIT_AGENT", "OUTFIT_PRODUCT", "OUTFIT_RECOMMEND", "OUTFIT_CANDIDATE", "OUTFIT_VTON", "OUTFIT_DIRECT"}
TERMINAL_STATUSES = ("SUCCESS", "FAILED", "TIMEOUT")
STATUSES = (*TERMINAL_STATUSES, "PROCESSING", "PENDING")
MAX_DAYS = 90
# Bound scans and time spent on Redis, without silently returning incomplete counts.
MAX_SCAN_ROWS = 50000


def _object(raw):
    try:
        parsed = json.loads(raw)
        return parsed if isinstance(parsed, dict) else {}
    except (ValueError, TypeError):
        return {}


def _timestamp(value):
    try:
        return datetime.fromisoformat(value) if isinstance(value, str) else None
    except ValueError:
        return None


def _in_range(timestamp, start, end):
    parsed = _timestamp(timestamp)
    return parsed is not None and start <= parsed.date() <= end


def _ratio(numerator, denominator):
    return {"numerator": numerator, "denominator": denominator,
            "rate": numerator / denominator if denominator else None}


async def call_summary(redis, start, end, phases=PHASES):
    """Read bounded counters only. No per-user traces or prompts in shared experience."""
    fields = [f"{phase}:{name}:{metric}" for phase in phases
              for name in (*TOOLS, "model") for metric in CALL_METRICS] + ["tokens", "tokenSamples"]
    totals = dict.fromkeys(fields, 0)
    for offset in range((end - start).days + 1):
        day = start + timedelta(days=offset)
        values = await redis.hmget(CALL_PREFIX + day.isoformat(), fields)
        for field, value in zip(fields, values):
            totals[field] += int(value or 0)
    rows = []
    for phase in phases:
        for name in (*TOOLS, "model"):
            ok, empty, failed, elapsed = (totals[f"{phase}:{name}:{m}"] for m in CALL_METRICS)
            n = ok + failed + empty
            if n:
                rows.append({"phase": phase, "action": name, "calls": n, "useful": ok,
                             "empty": empty, "failed": failed, "success": _ratio(ok, n),
                             "averageMilliseconds": round(elapsed / n)})
    return {"rows": rows, "tokenSamples": totals["tokenSamples"],
            "tokenUsage": totals["tokens"] if totals["tokenSamples"] else None}


async def preferred_tools(redis, phase, names):
    """Last seven days, phase-specific. Cold starts keep schema order."""
    if phase not in PHASES:
        return []
    today = date.today()
    history = await call_summary(redis, today - timedelta(days=6), today, (phase,))
    scores = {}
    for row in history["rows"]:
        name = row["action"]
        if name in names and name in TOOLS and row["calls"] >= 3:
            # Empty results and failures both count against useful calls. A
            # second of latency costs less than a significant drop in hit rate.
            scores[name] = (row["useful"] + 1) / (row["calls"] + 2) / (1 + row["averageMilliseconds"] / 5000)
    return sorted((name for name in names if name in TOOLS), key=lambda name: -scores.get(name, .5)) if scores else []


def validate_range(start: date, end: date):
    if start > end or (end - start).days >= MAX_DAYS or end > date.today():
        raise ValueError("日期范围无效（起止日期包含在内，最多90天，不可晚于今天）")


# One task per source-local day. Increment only on transitions, so duplicate
# terminal callbacks cannot inflate totals. Store no account identifier or payload.
_RECORD_TERMINAL = """
local previous = redis.call('HGET', KEYS[1], ARGV[1])
if previous then
  local old_time, old_status, reason = string.match(previous, '^(.-)|([^|]+)|?(.*)$')
  if old_time > ARGV[2] then return 0 end
  if reason ~= '' then redis.call('HINCRBY', KEYS[1], 'reason:' .. reason, -1) end
  redis.call('HINCRBY', KEYS[1], 'count:' .. old_status, -1)
end
redis.call('HSET', KEYS[1], ARGV[1], ARGV[2] .. '|' .. ARGV[3] .. '|' .. ARGV[4])
if ARGV[4] ~= '' then redis.call('HINCRBY', KEYS[1], 'reason:' .. ARGV[4], 1) end
redis.call('HINCRBY', KEYS[1], 'count:' .. ARGV[3], 1)
redis.call('EXPIRE', KEYS[1], ARGV[5])
return 1
"""


async def record_terminal(redis, task_id, task_type, status, finished_at, error_msg=None):
    """Best effort observation hook, after a terminal result is committed.

    Deduplicated within a day by task, latest observation wins. Separate days
    may contain the same multi-round task. No backfill from expired Redis keys.
    """
    when = _timestamp(finished_at)
    if (not isinstance(task_type, str) or task_type not in TASK_TYPES or status not in TERMINAL_STATUSES or
            not isinstance(task_id, str) or not task_id or when is None):
        return
    day = when.date().isoformat()
    digest = hashlib.sha256(f"{day}:{task_id}".encode()).hexdigest()
    reason = ""
    if status == "TIMEOUT":
        reason = "超时"
    elif status == "FAILED":
        message = error_msg.lower() if isinstance(error_msg, str) else ""
        reason = next((label for label, words in FAILURE_RULES.items()
                       if any(word in message for word in words)), "其他失败")
    try:
        await asyncio.wait_for(redis.eval(_RECORD_TERMINAL, 1, TERMINAL_PREFIX + day,
                                         "task:" + digest, when.replace(tzinfo=None).isoformat(),
                                         status, reason, MAX_DAYS * 86400), timeout=1)
    except Exception:
        # Observability must never change the outcome of a paid generation.
        logger.warning("Unable to record platform terminal aggregate")


async def _keys(redis, pattern):
    seen = set()
    async for key in redis.scan_iter(match=pattern, count=200):
        if key in seen:
            continue
        seen.add(key)
        if len(seen) > MAX_SCAN_ROWS:
            raise RuntimeError("retained statistics scan limit exceeded")
        yield key


async def _terminal_days(redis, start, end):
    days = []
    for offset in range((end - start).days + 1):
        day = (start + timedelta(days=offset)).isoformat()
        raw = await redis.hmget(TERMINAL_PREFIX + day, ["count:" + s for s in TERMINAL_STATUSES]
                                + ["reason:" + label for label in FAILURE_RULES])
        # A missing key is no retained evidence, not proof there were no runs.
        if any(v is not None for v in raw):
            counts = dict(zip(TERMINAL_STATUSES, [int(v or 0) for v in raw]))
            reasons = {key: int(v) for key, v in zip(FAILURE_RULES, raw[len(TERMINAL_STATUSES):]) if int(v or 0)}
            days.append({"date": day, "counts": counts, "failureReasons": reasons, "observed": sum(counts.values()),
                         "success": _ratio(counts["SUCCESS"], sum(counts.values()))})
    return days


async def _retained_tasks(redis, start, end):
    counts = dict.fromkeys(STATUSES, 0)
    trace_tasks = 0
    token_usage = None
    trace = {"model": dict.fromkeys(("success", "failed", "task_memory", "duplicate"), 0),
             "tool": dict.fromkeys(("success", "empty", "failed", "task_memory", "duplicate"), 0)}
    undated = 0
    latency = {group: {"samples": 0, "totalMilliseconds": 0} for group in ("model", "tool", "generation")}
    failures = {kind: dict.fromkeys(("FAILED", "TIMEOUT"), 0) for kind in sorted(TASK_TYPES)}

    def add_latency(group, milliseconds):
        if type(milliseconds) is int and milliseconds >= 0:
            latency[group]["samples"] += 1
            latency[group]["totalMilliseconds"] += milliseconds

    async for key in _keys(redis, TASK_PREFIX + "*"):
        row = _object(await redis.get(key))
        task_id = key[len(TASK_PREFIX):]
        status, task_type, user = row.get("status"), row.get("taskType"), row.get("userId")
        if (not isinstance(task_type, str) or task_type not in TASK_TYPES or status not in STATUSES or
                row.get("taskId") != task_id or type(user) is not int or user <= 0):
            continue
        timestamp = row.get("finishedAt") if status in TERMINAL_STATUSES else row.get("createdAt")
        if _timestamp(timestamp) is None:
            undated += 1
            continue
        if not _in_range(timestamp, start, end):
            continue
        counts[status] += 1
        if status in ("FAILED", "TIMEOUT"):
            failures[task_type][status] += 1
        if status in TERMINAL_STATUSES:
            created, finished = _timestamp(row.get("createdAt")), _timestamp(row.get("finishedAt"))
            if created is not None and finished is not None:
                try:
                    add_latency("generation", round((finished - created).total_seconds() * 1000))
                except TypeError:
                    pass  # Mixed timezone-aware and naive timestamps are not comparable.
        entries = await redis.lrange(f"ai:tools:{user}:{task_id}:trace", -200, -1)
        trace_tasks += bool(entries)
        for raw in entries:
            event = _object(raw)
            action, event_status = event.get("action"), event.get("status")
            if not isinstance(action, str) or not action or not isinstance(event_status, str):
                continue
            group = "model" if action == "model" else "tool"
            if event_status in trace[group]:
                trace[group][event_status] += 1
                tokens = event.get("tokenUsage")
                if group == "model" and type(tokens) is int and tokens >= 0:
                    token_usage = (token_usage or 0) + tokens
                if event_status in ("success", "empty", "failed"):
                    add_latency(group, event.get("milliseconds"))
    for summary in latency.values():
        summary["averageMilliseconds"] = (summary["totalMilliseconds"] / summary["samples"]
                                         if summary["samples"] else None)
    return {"counts": counts, "observed": sum(counts.values()), "undatedExcluded": undated,
            "latency": latency, "failuresByTaskType": failures, "tokenUsage": token_usage,
            "success": _ratio(counts["SUCCESS"], sum(counts[s] for s in TERMINAL_STATUSES)),
            "traceTasks": trace_tasks, "trace": trace,
            "modelSuccess": _ratio(trace["model"]["success"], trace["model"]["success"] + trace["model"]["failed"]),
            "toolSuccess": _ratio(trace["tool"]["success"], trace["tool"]["success"] + trace["tool"]["empty"] + trace["tool"]["failed"])}


async def _receipts(redis, start, end):
    counts = dict.fromkeys(("cart", "saved", "order", "other"), 0)
    rows = 0
    synced = 0
    async for key in _keys(redis, RECEIPT_PREFIX + "*"):
        seen = set()
        async for field, raw in redis.hscan_iter(key, count=200):
            if field in seen:
                continue
            seen.add(field)
            rows += 1
            if rows > MAX_SCAN_ROWS:
                raise RuntimeError("receipt statistics scan limit exceeded")
            receipt = _object(raw).get("receipt")
            if not isinstance(receipt, dict) or receipt.get("accepted") is not True:
                continue
            if not _in_range(receipt.get("finishedAt"), start, end):
                continue
            action = receipt.get("acceptedAction")
            counts[action if isinstance(action, str) and action in counts else "other"] += 1
            if action == "cart" and receipt.get("cartSyncStatus") == "synced":
                synced += 1
    return {"observed": sum(counts.values()), "actions": counts, "cartSynced": _ratio(synced, counts["cart"]),
            "cartConversion": _ratio(synced, sum(counts.values()))}


async def collect_platform_stats(redis, start: date, end: date):
    validate_range(start, end)
    # Sequential reads allow explicit failure on any unavailable source; no
    # exception is converted into a plausible-looking zero or partial result.
    tasks = await _retained_tasks(redis, start, end)
    receipts = await _receipts(redis, start, end)
    days = await _terminal_days(redis, start, end)
    calls = await call_summary(redis, start, end)
    reasons = {label: sum(day["failureReasons"].get(label, 0) for day in days) for label in FAILURE_RULES}
    totals = {status: sum(row["counts"][status] for row in days) for status in TERMINAL_STATUSES}
    observed = sum(totals.values())
    return {"start": start.isoformat(), "end": end.isoformat(),
            "calls": calls, "failureReasons": {key: n for key, n in reasons.items() if n},
            "retainedTasks": tasks, "acceptanceReceipts": receipts, "terminalDays": days,
            "terminalSummary": {"daysWithEvidence": len(days), "requestedDays": (end - start).days + 1,
                                "observed": observed, "counts": totals,
                                "success": _ratio(totals["SUCCESS"], observed)},
            "scope": {"completeHistory": False, "dates": "service-local calendar dates, inclusive",
                      "terminalRetentionDays": MAX_DAYS, "terminalUnit": "latest observed terminal per task per day",
                      "taskTerminalTtlSeconds": 3600, "traceMaxEntriesPerTask": 200,
                      "traceScope": "retained entries associated with selected retained task snapshots",
                      "receiptScope": "retained accepted receipts by finishedAt",
                      "outfitRecordScope": "current retained record states by created_at; order linkage is not payment"}}
