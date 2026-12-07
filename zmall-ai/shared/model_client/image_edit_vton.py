"""DashScope Qwen image editing adapter for retired dedicated try-on models."""
import asyncio
import base64
import io
import logging
import time
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
from PIL import Image

logger = logging.getLogger(__name__)


# All outfit tasks in this process share the provider's serialized image lane.
_IMAGE_LANE = asyncio.Semaphore(1)


def retry_delay(response, attempt):
    header = response.headers.get("Retry-After")
    try:
        if header is None:
            delay = 2 ** (attempt + 1)
        else:
            try:
                delay = float(header)
            except ValueError:
                delay = (parsedate_to_datetime(header) - datetime.now(timezone.utc)).total_seconds()
        return max(1.0, delay) if delay <= 30 else None
    except (ValueError, TypeError, OverflowError):
        return 2 ** (attempt + 1)


async def post_edit(client, url, headers, payload):
    # Retry only an explicit throttling rejection. Network/timeouts and 5xx can
    # follow accepted work and must not silently create a second billed request.
    async with _IMAGE_LANE:
        deadline = time.monotonic() + 240
        for attempt in range(3):
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return None
            response = await client.post(url, headers=headers, json=payload, timeout=remaining)
            if response.status_code != 429:
                return response
            delay = retry_delay(response, attempt)
            if attempt == 2 or delay is None or time.monotonic() + delay >= deadline:
                return None
            await asyncio.sleep(delay)
    return None


def image_data_url(data):
    with Image.open(io.BytesIO(data)) as im:
        mime = Image.MIME.get(im.format, "image/png")
    return "data:" + mime + ";base64," + base64.b64encode(data).decode()


async def edit_outfit(client, api_url, api_key, model, person, garments, categories):
    """At most three references per request; stop on any failed batch."""
    if not person or not garments or len(garments) != len(categories):
        return None
    current = person
    for offset in range(0, len(garments), 2):
        batch = garments[offset:offset + 2]
        labels = categories[offset:offset + 2]
        prompt = ("图1是成年人物。保持图1人物的面孔、体型、姿势和场景。"
                  + "；".join(f"把图{i+2}的{category}自然穿戴在图1人物相应部位"
                             for i, category in enumerate(labels))
                  + "。保留其他已经穿戴的服装，准确保留参考商品颜色、图案和款式。"
                    "输出单张完整全身真实试穿摄影，不要拼贴、商品展板、文字或多人物。")
        payload = {
            "model": model,
            "input": {"messages": [{"role": "user", "content": [
                {"image": image_data_url(data)} for data in [current, *batch]
            ] + [{"text": prompt}]}]},
            "parameters": {"n": 1, "response_format": "b64_json", "size": "768*1024",
                           "prompt_extend": False, "watermark": False},
        }
        try:
            response = await asyncio.wait_for(post_edit(
                client, api_url.rstrip("/") + "/services/aigc/multimodal-generation/generation",
                {"Authorization": "Bearer " + api_key, "Content-Type": "application/json"},
                payload), timeout=360)
            if response is None:
                logger.warning("Image editing throttled beyond bounded retry allowance")
                return None
            if response.status_code != 200:
                logger.warning("Image editing failed: status=%s", response.status_code)
                return None
            content = response.json().get("output", {}).get("choices", [{}])[0].get(
                "message", {}).get("content", [])
            image = next((entry.get("image") for entry in content if entry.get("image")), None)
            if not image:
                return None
            if image.startswith("data:image/"):
                current = base64.b64decode(image.split(",", 1)[1], validate=True)
            elif image.startswith("https://"):
                downloaded = await client.get(image, timeout=60)
                downloaded.raise_for_status()
                current = downloaded.content
            else:
                return None
            with Image.open(io.BytesIO(current)) as output:
                output.verify()
        except Exception as exc:
            logger.warning("Image editing unavailable: %s", type(exc).__name__)
            return None
    return current
