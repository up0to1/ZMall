ARG PYTHON_IMAGE=python:3.11.11-slim-bookworm
FROM ${PYTHON_IMAGE}
WORKDIR /tools
COPY requirements-tools.txt /tmp/requirements-tools.txt
RUN pip install --no-cache-dir -r /tmp/requirements-tools.txt
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
