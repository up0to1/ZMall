"""The single product projection used by MQ, DLQ and reconciliation.

Messages invalidate a product ID, never supply authoritative catalog attributes. A MySQL
named lock serializes projection writers across processes (including reconciliation).
The database snapshot is released before calling the embedding service; newer product
mutations have their own durable invalidations and cannot be overwritten by old messages.
"""
import hashlib
import json
import logging
from contextlib import contextmanager
from typing import Callable

from sqlalchemy import create_engine, text
from sqlalchemy.engine import URL

from shared.qdrant_client.category_mapping import CN_TO_EN
from shared.qdrant_client.indexer import QdrantIndexer
from app.core.config import settings

logger = logging.getLogger(__name__)


def style_tags(raw) -> list[str]:
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except (ValueError, TypeError):
            return []
    return [str(tag) for tag in raw if tag] if isinstance(raw, list) else []


def item_text(item: dict) -> str:
    parts = [str(item[key]).strip() for key in ("name", "category", "color", "season") if item.get(key)]
    return " ".join(parts + style_tags(item.get("style_tags"))) or f"商品{item['id']}"


def fingerprint(item: dict) -> str:
    return hashlib.sha256(item_text(item).encode("utf-8")).hexdigest()


def eligible(item: dict | None) -> bool:
    return bool(item and item.get("category") in CN_TO_EN and item.get("status") != 3)


def projection_payload(item: dict) -> dict:
    gender = item.get("target_gender")
    return dict(
        shop_id=int(item.get("creater") or 0), category=CN_TO_EN[item["category"]],
        style_tags=style_tags(item.get("style_tags")), price=float(item.get("price") or 0),
        stock=int(item.get("stock") or 0), color=item.get("color"), season=item.get("season"),
        is_active=item.get("status") == 1,
        target_gender=gender if gender in ("male", "female", "unisex") else None,
    )


# EAV text and historical attribute_value IDs resolve consistently with ItemServiceImpl.
ITEM_QUERY = """SELECT i.id,i.name,i.category,i.price,i.stock,i.status,i.creater,i.target_gender,
 COALESCE(cav.value,cv.value) AS color,COALESCE(sav.value,sv.value) AS season,st.value AS style_tags
 FROM item i
 LEFT JOIN spu_attr_value cv ON cv.spu_id=i.id AND cv.attribute_id=1
 LEFT JOIN attribute_value cav ON cv.value REGEXP '^[0-9]{1,18}$' AND cav.id=CAST(cv.value AS UNSIGNED)
 LEFT JOIN spu_attr_value sv ON sv.spu_id=i.id AND sv.attribute_id=4
 LEFT JOIN attribute_value sav ON sv.value REGEXP '^[0-9]{1,18}$' AND sav.id=CAST(sv.value AS UNSIGNED)
 LEFT JOIN spu_attr_value st ON st.spu_id=i.id AND st.attribute_id=5"""


class MysqlItemSource:
    def __init__(self, engine=None):
        self.engine = engine if engine is not None else create_engine(URL.create(
            "mysql+pymysql", username=settings.mysql_username, password=settings.mysql_password,
            host=settings.mysql_host, port=settings.mysql_port, database=settings.mysql_database,
            query={"charset": "utf8mb4"},
        ), pool_pre_ping=True, isolation_level="REPEATABLE READ", connect_args={"connect_timeout": 5, "read_timeout": 15})

    def close(self):
        self.engine.dispose()

    def _load(self, conn, item_id: int) -> tuple[dict | None, int]:
        # Called inside a repeatable-read transaction: source fields and visible event versions agree.
        proof = conn.execute(text("""SELECT COALESCE(MAX(e.event_seq),0) AS revision,
            COALESCE(SUM(e.global_xid IS NOT NULL AND COALESCE(d.commit_proven,FALSE)=FALSE),0) AS pending
            FROM item_sync_event e LEFT JOIN item_sync_delivery d ON d.event_seq=e.event_seq
            WHERE e.item_id=:id"""), {"id": item_id}).mappings().one()
        if proof["pending"]:
            raise RuntimeError(f"商品 {item_id} 全局事务尚未确认")
        row = conn.execute(text(ITEM_QUERY + " WHERE i.id=:id"), {"id": item_id}).mappings().one_or_none()
        return (dict(row) if row else None), int(proof["revision"])

    @contextmanager
    def locked_snapshot(self, item_id: int):
        # A connection-scoped lock rather than an expiring lease: no second projection
        # writer can pass the lock while this one is encoding/writing to Qdrant.
        with self.engine.connect() as conn:
            name = f"zmall:outfit:item:{item_id}"
            locked = conn.execute(text("SELECT GET_LOCK(:name,5)"), {"name": name}).scalar()
            if locked != 1:
                raise RuntimeError(f"商品 {item_id} 同步锁不可用")
            try:
                conn.commit()
                snapshot = self._load(conn, item_id)
                conn.commit()
                yield snapshot
            finally:
                try:
                    conn.rollback()
                    conn.execute(text("SELECT RELEASE_LOCK(:name)"), {"name": name})
                    conn.commit()
                except Exception:
                    conn.invalidate()  # never return a possibly locked connection to the pool
                    raise

    def outfit_truth(self) -> dict[int, dict]:
        from sqlalchemy import bindparam
        query = text(ITEM_QUERY + " WHERE i.category IN :categories AND i.status<>3 ORDER BY i.id")
        query = query.bindparams(bindparam("categories", expanding=True))
        with self.engine.connect() as conn:
            return {int(row["id"]): dict(row) for row in conn.execute(query, {"categories": tuple(CN_TO_EN)}).mappings()}


class ItemProjection:
    def __init__(self, source: MysqlItemSource, indexer: QdrantIndexer, encode: Callable[[str], list[float]]):
        self.source = source
        self.indexer = indexer
        self.encode = encode

    def refresh(self, item_id: int, *, allow_embed: bool = True) -> str:
        if type(item_id) is not int or item_id <= 0:
            raise ValueError("itemId 必须为正整数")
        with self.source.locked_snapshot(item_id) as (item, revision):
            current = self.indexer.get_payload(item_id)
            if not eligible(item):
                if current is not None:
                    self.indexer.delete_item(item_id)
                    return "deleted"
                return "unchanged"

            attrs = projection_payload(item)
            if not attrs["is_active"]:
                if current is None:
                    return "unchanged"  # no paid encode for an unlisted product
                if current.get("is_active") is False:
                    return "unchanged"
                self.indexer.set_item_inactive(item_id)
                return "inactive"

            desired_hash = fingerprint(item)
            if current is not None and current.get("text_fingerprint") == desired_hash:
                if all(current.get(k) == v for k, v in attrs.items()):
                    return "unchanged"
                self.indexer.update_payload(item_id=item_id, **attrs, text_fingerprint=desired_hash, revision=revision)
                return "payload_only"

            # Missing point, unversioned historical vector, or changed retrieval text.
            if not allow_embed:
                # Maintain listing/stock and price independently, but never label
                # an unverified vector with the new text fingerprint or reactivate it.
                if current is not None:
                    # Text fields in payload must continue describing the retained vector.
                    safe = {"price": attrs["price"], "stock": attrs["stock"]}
                    if any(current.get(key) != value for key, value in safe.items()):
                        self.indexer.patch_payload(item_id, safe)
                return "needs_embedding"
            vector = self.encode(item_text(item))
            if vector is None or len(vector) != 1024:
                raise ValueError(f"商品 {item_id} 文本向量维度不符")
            self.indexer.upsert_item(item_id=item_id, vector=vector, **attrs,
                                     text_fingerprint=desired_hash, revision=revision)
            return "rebuilt"


def refresh_message(projection: ItemProjection, payload: dict) -> str:
    if not isinstance(payload, dict):
        raise ValueError("商品同步消息必须为 JSON object")
    item_id = payload.get("itemId")
    if type(item_id) is not int and not (isinstance(item_id, str) and item_id.isdecimal()):
        raise ValueError("商品同步消息缺少有效 itemId")
    # Historical messages can contain arbitrary stale snapshots and their backlog
    # must not trigger a first-start bulk paid re-index. Only the new relay's
    # durable invalidations opt into automatic rebuild; manual repair is explicit.
    revision = payload.get("revision")
    allow_embed = bool(payload.get("eventId") and ((type(revision) is int and revision > 0) or
                       (isinstance(revision, str) and revision.isascii() and revision.isdecimal() and int(revision) > 0)))
    result = projection.refresh(int(item_id), allow_embed=allow_embed)
    if result == "needs_embedding":
        logger.warning("历史商品需显式向量修复: itemId=%s result=needs_embedding", item_id)
        raise RuntimeError("历史商品同步需显式向量修复")
    logger.info("商品同步完成: itemId=%s eventId=%s revision=%s result=%s", item_id,
                payload.get("eventId"), payload.get("revision"), result)
    return result
