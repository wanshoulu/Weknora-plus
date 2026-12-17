"""OCR enrichment for images embedded in web archives.

Browser-saved web pages (MHTML / ZIP) already keep their images, but the text
inside screenshots, diagrams and charts is invisible to search, wiki synthesis
and graph extraction unless a VLM pipeline is configured. RapidOCR is already
part of the docreader runtime (it powers PDF / standalone-image OCR), so when
DOCREADER_WEB_ARCHIVE_IMAGE_OCR is enabled we run it locally on the embedded
images and append the recognised text right after each Markdown image.

The image Markdown URL is never modified: Go's ImageResolver still uploads the
shipped image bytes and the UI renders it as usual.
"""

import base64
import io
import logging
import re
import threading
from typing import Dict, Tuple

from docreader.config import CONFIG

logger = logging.getLogger(__name__)

_IMAGE_MD_RE = re.compile(r"(!\[[^\]]*\]\(\s*<?(images/[^)\s>]+)>?(?:\s+\"[^\"]*\")?\s*\))")
_MIN_IMAGE_BYTES = 2048
_MAX_IMAGE_PIXELS = 16_000_000
_MIN_CONFIDENCE = 0.5

_ocr_local = threading.local()


def _engine():
    engine = getattr(_ocr_local, "engine", None)
    if engine is None:
        from rapidocr import RapidOCR

        engine = RapidOCR(
            params={
                "EngineConfig.onnxruntime.intra_op_num_threads": max(1, CONFIG.preprocess_threads),
                "EngineConfig.onnxruntime.inter_op_num_threads": 1,
            }
        )
        _ocr_local.engine = engine
    return engine


def _prepare_image(raw: bytes):
    from PIL import Image

    image = Image.open(io.BytesIO(raw))
    image.load()
    width, height = image.size
    if width < 24 or height < 24:
        return None
    if width * height > _MAX_IMAGE_PIXELS:
        scale = (_MAX_IMAGE_PIXELS / float(width * height)) ** 0.5
        image = image.resize((max(1, int(width * scale)), max(1, int(height * scale))))
    if image.mode not in ("RGB", "L"):
        image = image.convert("RGB")
    return image


def _ocr_bytes(raw: bytes) -> Tuple[str, float]:
    """Return ``(text, max_score)`` for one image; empty text on any failure."""
    if not raw or len(raw) < _MIN_IMAGE_BYTES:
        return "", 0.0
    try:
        image = _prepare_image(raw)
        if image is None:
            return "", 0.0
        result = _engine()(image, use_cls=True)
    except Exception as exc:  # OCR must never fail the whole document parse
        logger.warning("Web archive image OCR failed: %s", exc)
        return "", 0.0

    txts = getattr(result, "txts", None) or []
    scores = getattr(result, "scores", None) or []
    lines = []
    best = 0.0
    for text, score in zip(txts, scores):
        try:
            score = float(score)
        except (TypeError, ValueError):
            score = 0.0
        best = max(best, score)
        cleaned = str(text or "").strip()
        if cleaned and score >= _MIN_CONFIDENCE:
            lines.append(cleaned)
    # De-duplicate consecutive lines OCR often repeats on borders.
    deduped = []
    for line in lines:
        if not deduped or deduped[-1] != line:
            deduped.append(line)
    return " / ".join(deduped), best


def enrich_markdown_with_image_ocr(
    markdown: str,
    images: Dict[str, str],
    *,
    max_images: int | None = None,
    min_text_chars: int = 4,
) -> Tuple[str, int]:
    """Append OCR text blocks after embedded image references.

    Returns ``(markdown, processed_image_count)``.
    """
    if not markdown or not images or not CONFIG.web_archive_image_ocr:
        return markdown, 0
    limit = max_images if max_images is not None else CONFIG.web_archive_image_ocr_max_images
    if limit <= 0:
        return markdown, 0

    processed = 0
    seen = set()

    def replace(match: re.Match) -> str:
        nonlocal processed
        full = match.group(1)
        ref = match.group(2)
        marker = "\n> 图内文字（OCR）："
        if ref in seen or processed >= limit:
            return full
        seen.add(ref)
        encoded = images.get(ref)
        if not encoded:
            return full
        processed += 1
        try:
            raw = base64.b64decode(encoded)
        except Exception:
            return full
        text, _score = _ocr_bytes(raw)
        if len(text) < min_text_chars:
            return full
        return f"{full}{marker}{text}"

    return _IMAGE_MD_RE.sub(replace, markdown), processed
