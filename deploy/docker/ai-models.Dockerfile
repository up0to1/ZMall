ARG PYTHON_IMAGE=python:3.11.11-slim-bookworm
FROM ${PYTHON_IMAGE}
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PYTHONPATH=/app
WORKDIR /app
COPY zmall-ai/requirements.txt /tmp/requirements.txt
COPY deploy/docker/constraints-ai.txt /tmp/constraints-ai.txt
# The workstation protobuf pin serves TensorFlow; these HTTP AI containers do not ship TensorFlow.
RUN sed '/^protobuf==3.19.6/d' /tmp/requirements.txt > /tmp/requirements-container.txt \
    && pip install --timeout 90 --retries 3 --no-cache-dir --only-binary=grpcio,grpcio-tools -r /tmp/requirements-container.txt -c /tmp/constraints-ai.txt && pip check \
    && groupadd --gid 10001 zmall && useradd --uid 10001 --gid 10001 --no-create-home zmall
COPY zmall-ai/shared /app/shared
COPY zmall-ai/ai-models /app/ai-models
RUN mkdir -p /srv/uploads /app/ai-models/logs && chown -R 10001:10001 /srv/uploads /app/ai-models/logs
WORKDIR /app/ai-models
USER 10001:10001
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "9000", "--workers", "1", "--timeout-graceful-shutdown", "620"]
