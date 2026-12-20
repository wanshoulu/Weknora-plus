# Optional container image for the local CPU embedding endpoint.
# The model is downloaded at build time so runtime starts offline.
FROM python:3.11-slim

ARG EMBEDDING_MODEL=BAAI/bge-small-zh-v1.5
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    WEKNORA_EMBEDDING_MODEL=${EMBEDDING_MODEL} \
    WEKNORA_EMBEDDING_MODEL_DIR=/models \
    WEKNORA_EMBEDDING_BIND_HOST=0.0.0.0 \
    WEKNORA_EMBEDDING_PORT=61462

RUN apt-get update \
    && apt-get install -y --no-install-recommends libgomp1 ca-certificates \
    && rm -rf /var/lib/apt/lists/*

RUN pip install --no-cache-dir fastembed

RUN python -c "from fastembed import TextEmbedding; TextEmbedding('${EMBEDDING_MODEL}', cache_dir='/models')"

WORKDIR /app
COPY embedding.py .
RUN mkdir -p /app/data

EXPOSE 61462
CMD ["python", "embedding.py"]
