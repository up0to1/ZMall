"""Private wardrobe photo inputs and semantic catalog matches."""
import asyncio
import base64
import binascii
import io

from PIL import Image, ImageOps

from app.api.deps import get_embed_client, get_java_client, get_llm_client, get_qdrant_searcher
from shared.qdrant_client.category_mapping import CN_TO_EN, to_cn, to_en


def garment_bytes(entry):
    """Decode only saved inline wardrobe photos, never fetch merchant- or user-supplied URLs."""
    header, separator, payload = (entry.get("photoUrl") or "").partition(",")
    if (entry.get("itemType") != 2 or not separator or
            header.lower() not in ("data:image/jpeg;base64", "data:image/png;base64") or
            len(payload) > 14_000_000):
        return None
    try:
        data = base64.b64decode(payload, validate=True)
        with Image.open(io.BytesIO(data), formats=("JPEG", "PNG")) as photo:
            if photo.width * photo.height > 25_000_000:
                return None
            normalized = ImageOps.exif_transpose(photo).convert("RGB")
            normalized.thumbnail((1200, 1200))
            buffer = io.BytesIO()
            normalized.save(buffer, format="JPEG", quality=87)
            return buffer.getvalue()
    except (OSError, ValueError, binascii.Error, Image.DecompressionBombError):
        return None


async def own_garment_photo(user_id, entry_id):
    java = await get_java_client()
    entries = await java.get_wardrobe_items_by_ids([entry_id], user_id)
    for entry in entries:
        if str(entry.get("id")) == str(entry_id):
            return await asyncio.to_thread(garment_bytes, entry)
    return None


async def matching_catalog(entry, data):
    model = await get_llm_client()
    attributes = await model.analyze_garment(data)
    if not attributes:
        return None
    category = to_cn(entry.get("category"))
    if category not in CN_TO_EN:
        category = to_cn(attributes.get("category"))
    if category not in CN_TO_EN:
        return None
    attributes["category"] = category
    query = " ".join(attributes[field] for field in
                     ("category", "color", "cut", "material", "style", "season") if attributes.get(field))
    embedder = await get_embed_client()
    vector = await embedder.encode_text(query)
    if not vector:
        return None
    searcher = await get_qdrant_searcher()
    matches = await asyncio.to_thread(searcher.search_complementary_items, vector,
                                      category=to_en(category), limit=12)
    ordered_ids = list(dict.fromkeys(match["item_id"] for match in matches))
    java = await get_java_client()
    items = await java.get_items_by_ids(ordered_ids) if ordered_ids else []
    by_id = {str(item["id"]): item for item in items if item.get("status") == 1 and
             (item.get("stock") or 0) > 0 and item.get("image") and to_cn(item.get("category")) == category}
    return {"attributes": attributes, "items": [by_id[str(i)] for i in ordered_ids if str(i) in by_id]}
