"""User-owned Qdrant memories and account-erasure helpers."""
from qdrant_client.http.models import FieldCondition, Filter, FilterSelector, MatchValue

COLLECTION_USER_MEMORIES = (
    "zmall_user_preference",
    "zmall_user_episode",
    "zmall_user_behavior",
)
ERASED_USER_KEY_PREFIX = "account:erased:"


def delete_user_history(client, user_id: int) -> int:
    """Clear derived behavior and acceptance history, retaining explicit preferences."""
    return _delete_owned_points(client, user_id, COLLECTION_USER_MEMORIES[1:])


def delete_user_memories(client, user_id: int) -> int:
    """Idempotently delete every personal-memory point owned by ``user_id``."""
    return _delete_owned_points(client, user_id, COLLECTION_USER_MEMORIES)


def _delete_owned_points(client, user_id: int, collections) -> int:
    if user_id is None or int(user_id) <= 0:
        raise ValueError("user_id must be a positive integer")

    existing = {collection.name for collection in client.get_collections().collections}
    selector = FilterSelector(
        filter=Filter(must=[
            FieldCondition(key="user_id", match=MatchValue(value=int(user_id)))
        ])
    )
    deleted_collections = 0
    for name in collections:
        if name not in existing:
            continue
        client.delete(collection_name=name, points_selector=selector, wait=True)
        deleted_collections += 1
    return deleted_collections
