"""ZIP web archive parser.

Browsers can save a complete web page as an HTML file next to an asset folder
("Webpage, complete"). On disk, uploading just the HTML loses every image
because its ``./page_files/...`` paths only exist in the sibling folder.

This parser accepts a ZIP that contains that HTML plus its asset folder:
the HTML is converted to Markdown through the MHTML converter (main-content
extraction follows ``DOCREADER_HTML_MAIN_CONTENT``) while every image entry
becomes an embedded ``Document.images`` entry and its relative reference is
rewritten to ``images/<name>``.

When ``DOCREADER_WEB_ARCHIVE_IMAGE_OCR`` is enabled, text inside the embedded
images is also appended after each image reference so it is indexed and reaches
wiki / graph extraction without requiring a configured VLM.
"""

import base64
import html
import io
import logging
import os
import re
import zipfile
from typing import Dict
from urllib.parse import quote, unquote, urljoin

from bs4 import BeautifulSoup, UnicodeDammit

from docreader.config import CONFIG
from docreader.models.document import Document
from docreader.parser.base_parser import BaseParser
from docreader.parser.mhtml_parser import MHTMLParser
from docreader.parser.web_archive_ocr import enrich_markdown_with_image_ocr

logger = logging.getLogger(__name__)

_IMAGE_EXTENSIONS = {
    ".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".tif", ".tiff", ".svg", ".ico", ".avif"
}
_HTML_EXTENSIONS = {".html", ".htm"}
_MAX_ZIP_ENTRIES = 5000
_MAX_UNCOMPRESSED_BYTES = 300 * 1024 * 1024
_MAX_IMAGE_BYTES = 20 * 1024 * 1024
_MAX_IMAGES = 200
_ARCHIVE_BASE = "https://webarchive.local/"


def _normalize_zip_name(name: str) -> str:
    normalized = name.replace("\\", "/")
    while normalized.startswith("./"):
        normalized = normalized[2:]
    return normalized.lstrip("/")


def _is_unsafe_entry(name: str) -> bool:
    raw = name.replace("\\", "/")
    if raw.startswith("/") or ":" in raw.split("/")[0]:
        return True
    return any(part == ".." for part in raw.split("/"))


def _sniff_image_ext(head: bytes) -> str:
    """Return an image extension for payloads with a well-known magic number."""
    if head.startswith(b"\x89PNG\r\n\x1a\n"):
        return ".png"
    if head.startswith(b"\xff\xd8\xff"):
        return ".jpg"
    if head.startswith((b"GIF87a", b"GIF89a")):
        return ".gif"
    if len(head) >= 12 and head[:4] == b"RIFF" and head[8:12] == b"WEBP":
        return ".webp"
    if (
        len(head) >= 26
        and head[:2] == b"BM"
        and head[6:10] == b"\x00\x00\x00\x00"
        and 14 <= int.from_bytes(head[10:14], "little") < int.from_bytes(head[2:6], "little")
    ):
        return ".bmp"
    if head.startswith((b"II*\x00", b"MM\x00*")):
        return ".tif"
    if len(head) >= 12 and head[4:8] == b"ftyp":
        brand = head[8:12]
        if brand in (b"avif", b"avis"):
            return ".avif"
    if (
        len(head) >= 6
        and head[:4] == b"\x00\x00\x01\x00"
        and 0 < int.from_bytes(head[4:6], "little") <= 512
    ):
        return ".ico"
    return ""


_NON_IMAGE_EXTENSIONS = {
    ".js", ".mjs", ".cjs", ".css", ".json", ".map", ".xml", ".txt", ".md",
    ".woff", ".woff2", ".ttf", ".otf", ".eot", ".pdf", ".zip", ".mp3",
    ".wav", ".mp4", ".webm",
}


def _safe_image_name(filename: str, ext: str, used: set) -> str:
    stem = os.path.splitext(filename)[0] or "image"
    stem = re.sub(r"[^0-9A-Za-z._-]+", "_", stem).strip("._") or "image"
    candidate = f"{stem}{ext}"
    suffix = 2
    while candidate in used:
        candidate = f"{stem}_{suffix}{ext}"
        suffix += 1
    used.add(candidate)
    return candidate


def _decode_html(raw: bytes) -> str:
    try:
        soup = BeautifulSoup(raw, "lxml")
        decoded = soup.decode()
        if isinstance(decoded, str) and decoded.strip():
            return decoded
    except Exception:
        pass
    return UnicodeDammit(raw, is_html=True).unicode_markup or raw.decode("utf-8", errors="replace")


class ZipArchiveParser(BaseParser):
    """Parse a ZIP of an HTML page and its local asset folder."""

    def parse_into_text(self, content: bytes) -> Document:
        try:
            archive = zipfile.ZipFile(io.BytesIO(content))
        except zipfile.BadZipFile as exc:
            raise ValueError(f"Invalid ZIP archive: {exc}") from exc

        with archive:
            infos = archive.infolist()
            if len(infos) > _MAX_ZIP_ENTRIES:
                raise ValueError(
                    f"ZIP archive has too many entries ({len(infos)} > {_MAX_ZIP_ENTRIES})"
                )
            total_size = sum(max(0, info.file_size) for info in infos)
            if total_size > _MAX_UNCOMPRESSED_BYTES:
                raise ValueError(
                    f"ZIP archive is too large when uncompressed ({total_size} bytes)"
                )

            html_entries = []
            image_entries = []
            other_entries = []
            for info in infos:
                if info.is_dir():
                    continue
                name = _normalize_zip_name(info.filename)
                if not name or _is_unsafe_entry(name):
                    continue
                base = name.rsplit("/", 1)[-1]
                if name.startswith("__MACOSX/") or base.startswith("._") or base.startswith("."):
                    continue
                ext = os.path.splitext(base)[1].lower()
                if ext in _HTML_EXTENSIONS:
                    html_entries.append((name, info))
                elif ext in _IMAGE_EXTENSIONS:
                    image_entries.append((name, info, ext))
                else:
                    other_entries.append((name, info, ext))

            # Browsers can keep an image under an unusual suffix (Zhihu saves
            # some CDN images as ``*.image``). Detect those by magic number so
            # they still travel with the page even when HTML references do not
            # use a standard extension.
            for name, info, ext in other_entries:
                if ext in _NON_IMAGE_EXTENSIONS:
                    continue
                if info.file_size <= 0 or info.file_size > _MAX_IMAGE_BYTES:
                    continue
                try:
                    with archive.open(info) as stream:
                        sniffed = _sniff_image_ext(stream.read(32))
                except Exception:
                    sniffed = ""
                if sniffed:
                    image_entries.append((name, info, sniffed))

            if not html_entries:
                raise ValueError(
                    "ZIP archive contains no HTML file; only browser-saved web pages "
                    "(HTML + _files) are supported"
                )

            # Prefer the shallowest, then largest HTML file: browser saves place
            # the page next to its asset folder, while extra frames/iframes are
            # deeper or smaller.
            html_entries.sort(key=lambda item: (item[0].count("/"), -item[1].file_size))
            main_name, main_info = html_entries[0]
            raw_html = archive.read(main_info)
            html_text = _decode_html(raw_html)

            images: Dict[str, str] = {}
            image_aliases: Dict[str, str] = {}
            used_names: set[str] = set()
            base_location = _ARCHIVE_BASE + quote(main_name)

            for name, info, ext in image_entries[:500]:
                if info.file_size <= 0 or info.file_size > _MAX_IMAGE_BYTES:
                    continue
                if len(images) >= _MAX_IMAGES:
                    break
                try:
                    payload = archive.read(info)
                except Exception as exc:
                    logger.warning("Skipping unreadable ZIP image %s: %s", name, exc)
                    continue
                if not payload:
                    continue
                filename = name.rsplit("/", 1)[-1]
                safe_name = _safe_image_name(filename, ext, used_names)
                image_path = f"images/{safe_name}"
                images[image_path] = base64.b64encode(payload).decode("utf-8")

                variants = {
                    name,
                    "./" + name,
                    "/" + name,
                    unquote(name),
                    unquote("./" + name),
                    filename,
                    unquote(filename),
                    urljoin(base_location, name),
                    urljoin(base_location, "./" + name),
                    _ARCHIVE_BASE + name,
                    _ARCHIVE_BASE + quote(name),
                    _ARCHIVE_BASE + unquote(name),
                }
                for variant in list(variants):
                    if variant and html.unescape(variant) != variant:
                        variants.add(html.unescape(variant))
                for variant in variants:
                    if variant:
                        image_aliases[variant] = image_path

            converter = MHTMLParser(file_name=self.file_name, file_type=self.file_type)
            markdown_text = converter.html_to_document_markdown(
                html_text, image_aliases=image_aliases, base_location=base_location
            )
            ocr_count = 0
            if CONFIG.web_archive_image_ocr and images:
                markdown_text, ocr_count = enrich_markdown_with_image_ocr(
                    markdown_text, images
                )

            metadata = {
                "source_format": "zip",
                "file_size": len(content),
                "image_count": len(images),
                "image_ocr_count": ocr_count,
                "main_html": main_name,
            }
            return Document(content=markdown_text, images=images, metadata=metadata)
