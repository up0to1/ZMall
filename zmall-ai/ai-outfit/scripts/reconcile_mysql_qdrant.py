"""MySQL ↔ Qdrant 商品投影对账。

默认只读取 payload（不下载向量、不调用模型、不修改 collection）。修复命令
与 MQ/DLQ 共用同一逐商品锁和权威快照，避免扫描期间的更新被旧快照覆盖。

    cd ai-outfit
    python -m scripts.reconcile_mysql_qdrant --report-path report.json
    python -m scripts.reconcile_mysql_qdrant --fix-all --report-path report.json

建议在低峰期定期执行检查，并根据报告修复。仅活动商品的丢失/文本漂移需要编码。
"""
import argparse
import asyncio
import json
import logging
import os
import sys
from datetime import datetime, timezone

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__)))))

from shared.qdrant_client.client import QdrantClientWrapper, COLLECTION_ITEM_STYLE
from shared.qdrant_client.indexer import QdrantIndexer
from shared.model_client.embed_client import EmbedClient, EmbeddingAccountError
from app.core.config import settings
from app.mq.item_projection import MysqlItemSource, ItemProjection, eligible, fingerprint, projection_payload

logger = logging.getLogger("reconcile")


def fetch_qdrant_state(wrapper: QdrantClientWrapper) -> dict[int, dict]:
    client = wrapper.get_client()
    state = {}
    offset = None
    while True:
        points, offset = client.scroll(collection_name=COLLECTION_ITEM_STYLE,
                                       limit=256, offset=offset, with_payload=True, with_vectors=False)
        for point in points:
            # Current projection uses integer point IDs. Unknown legacy IDs must not
            # be reported as repaired by operations against a different point ID.
            if not isinstance(point.id, int):
                raise ValueError(f"Unsupported item_style point ID: {point.id}")
            state[point.id] = point.payload or {}
        if offset is None:
            return state


def reconcile(mysql_truth: dict[int, dict], qdrant_state: dict[int, dict]) -> dict:
    outfit = {item_id: item for item_id, item in mysql_truth.items() if eligible(item)}
    active = {item_id for item_id, item in outfit.items() if item["status"] == 1}
    points = set(qdrant_state)
    missing = sorted(active - points)
    stale = sorted(points - set(outfit))
    inconsistent = []
    for item_id in sorted(points & set(outfit)):
        item, current = outfit[item_id], qdrant_state[item_id]
        # An inactive point's retained vector may be stale; it is never served,
        # and refresh checks its fingerprint before any subsequent reactivation.
        expected = projection_payload(item) if item_id in active else {"is_active": False}
        if item_id in active:
            expected["text_fingerprint"] = fingerprint(item)
        diffs = {key: {"mysql": value, "qdrant": current.get(key)}
                 for key, value in expected.items() if current.get(key) != value}
        if diffs:
            inconsistent.append({"item_id": item_id, "diffs": diffs})
    return {
        "summary": {
            "mysql_total": len(outfit), "mysql_active": len(active), "qdrant_total": len(points),
            "missing_count": len(missing), "stale_count": len(stale),
            "inconsistent_count": len(inconsistent),
            "consistent_count": len(points & set(outfit)) - len(inconsistent),
        },
        "missing_ids": missing, "stale_ids": stale, "inconsistent": inconsistent,
    }


async def repair(report: dict, projection: ItemProjection, *, missing: bool, stale: bool,
                 inconsistent: bool, allow_embed: bool = True) -> dict:
    groups = {
        "missing": report["missing_ids"] if missing else [],
        "stale": report["stale_ids"] if stale else [],
        "inconsistent": [entry["item_id"] for entry in report["inconsistent"]] if inconsistent else [],
    }
    result = {}
    for group, ids in groups.items():
        outcomes = []
        for item_id in ids:
            try:
                outcome = await asyncio.to_thread(projection.refresh, item_id, allow_embed=allow_embed)
                outcomes.append({"item_id": item_id, "result": outcome})
                logger.info("对账修复: itemId=%s result=%s", item_id, outcome)
            except EmbeddingAccountError:
                raise
            except Exception as exc:
                outcomes.append({"item_id": item_id, "result": "failed", "error_code": type(exc).__name__})
                logger.error("对账修复失败: itemId=%s error=%s", item_id, type(exc).__name__)
        if ids:
            result[group] = {"success": sum(e["result"] not in ("failed", "needs_embedding") for e in outcomes),
                             "fail": sum(e["result"] == "failed" for e in outcomes),
                             "needs_embedding": sum(e["result"] == "needs_embedding" for e in outcomes),
                             "items": outcomes}
    return result


async def run_periodic_reconcile():
    """Opt-in lightweight check; automatic repair never calls the embedding model."""
    source = MysqlItemSource()
    try:
        wrapper = QdrantClientWrapper(host=settings.qdrant_host, port=settings.qdrant_port,
                                     api_key=settings.qdrant_api_key, prefix=settings.qdrant_prefix,
                                     proxy_url=settings.proxy_url)
        projection = ItemProjection(source, QdrantIndexer(wrapper), None)
        while True:
            try:
                before = await asyncio.to_thread(lambda: reconcile(source.outfit_truth(), fetch_qdrant_state(wrapper)))
                logger.info("周期商品对账: %s", before["summary"])
                if settings.item_sync_reconcile_repair_enabled:
                    result = await repair(before, projection, missing=False, stale=True,
                                          inconsistent=True, allow_embed=False)
                    logger.info("周期商品对账修复统计: %s", {group: {k: v for k,v in counts.items() if k != "items"}
                                                          for group, counts in result.items()})
            except Exception as exc:
                logger.warning("周期商品对账失败: %s", type(exc).__name__)
            await asyncio.sleep(max(60, settings.item_sync_reconcile_interval_seconds))
    finally:
        source.close()


async def main() -> int:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s [%(levelname)s] %(name)s: %(message)s")
    parser = argparse.ArgumentParser(description="MySQL ↔ Qdrant 对账脚本")
    parser.add_argument("--fix-missing", action="store_true")
    parser.add_argument("--fix-stale", action="store_true")
    parser.add_argument("--fix-inconsistent", action="store_true")
    parser.add_argument("--fix-all", action="store_true")
    parser.add_argument("--report-path")
    args = parser.parse_args()
    source = MysqlItemSource()
    wrapper = QdrantClientWrapper(host=settings.qdrant_host, port=settings.qdrant_port,
                                 api_key=settings.qdrant_api_key, prefix=settings.qdrant_prefix,
                                 proxy_url=settings.proxy_url)
    embed_client = None
    report = {"started_at": datetime.now(timezone.utc).isoformat()}
    exit_code = 0
    try:
        do_fix = any((args.fix_missing, args.fix_stale, args.fix_inconsistent, args.fix_all))
        if do_fix:
            wrapper.ensure_collections()
        report.update(reconcile(source.outfit_truth(), fetch_qdrant_state(wrapper)))
        if do_fix:
            loop = asyncio.get_running_loop()

            def encode(value):
                nonlocal embed_client
                if embed_client is None:
                    embed_client = EmbedClient(api_url=settings.embed_api_url, api_key=settings.embed_api_key)
                future = asyncio.run_coroutine_threadsafe(embed_client.encode_text(value, fail_on_account_error=True), loop)
                try:
                    return future.result(timeout=30)
                except Exception:
                    future.cancel()
                    raise

            projection = ItemProjection(source, QdrantIndexer(wrapper), encode)
            report["repairs"] = await repair(report, projection,
                missing=args.fix_missing or args.fix_all, stale=args.fix_stale or args.fix_all,
                inconsistent=args.fix_inconsistent or args.fix_all)
            report["after"] = reconcile(source.outfit_truth(), fetch_qdrant_state(wrapper))
            if any(group["fail"] for group in report["repairs"].values()):
                exit_code = 1
    except Exception as exc:
        report["error_code"] = str(exc) if isinstance(exc, EmbeddingAccountError) else type(exc).__name__
        exit_code = 1
    finally:
        source.close()
        if embed_client is not None:
            await embed_client.close()
    report["finished_at"] = datetime.now(timezone.utc).isoformat()
    serialized = json.dumps(report, ensure_ascii=False, indent=2, default=str)
    if args.report_path:
        with open(args.report_path, "w", encoding="utf-8") as file:
            file.write(serialized + "\n")
    logger.info("对账报告: %s", serialized)
    return exit_code


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
