import io
import unittest
import zipfile
from dataclasses import replace

import docreader.parser.zip_archive_parser as zip_parser
from docreader.config import CONFIG
from docreader.parser.zip_archive_parser import ZipArchiveParser, _sniff_image_ext

PNG_HEAD = b"\x89PNG\r\n\x1a\n" + b"\x00" * 64


def make_zip(entries):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as archive:
        for name, data in entries.items():
            archive.writestr(name, data)
    return buf.getvalue()


class ZipArchiveParserTest(unittest.TestCase):
    def setUp(self):
        self._config = zip_parser.CONFIG
        zip_parser.CONFIG = replace(CONFIG, web_archive_image_ocr=False)

    def tearDown(self):
        zip_parser.CONFIG = self._config

    def test_bundles_html_and_sniffed_image_under_custom_suffix(self):
        html = (
            '<html><body><article><h1>Title</h1>'
            '<p>Some body text long enough to survive extraction.</p>'
            '<img src="./page_files/pic.image" alt="diagram">'
            '</article></body></html>'
        )
        payload = make_zip({
            "page.html": html.encode(),
            "page_files/pic.image": PNG_HEAD,
            "page_files/app.js": b"BM" + b"\x00" * 40,
        })
        doc = ZipArchiveParser("bundle.zip", "zip").parse(payload)
        self.assertEqual(doc.metadata["source_format"], "zip")
        self.assertEqual(doc.metadata["image_count"], 1)
        self.assertEqual(len(doc.images), 1)
        self.assertIn("images/pic.png", doc.content)
        self.assertIn("![diagram](images/pic.png)", doc.content)
        self.assertIn("Title", doc.content)

    def test_zip_without_html_is_rejected(self):
        payload = make_zip({"readme.txt": b"hello", "data.json": b"{}"})
        with self.assertRaises(ValueError):
            ZipArchiveParser("bundle.zip", "zip").parse(payload)

    def test_sniff_rejects_weak_magic(self):
        self.assertEqual(_sniff_image_ext(b""), "")
        self.assertEqual(_sniff_image_ext(b"BM" + b"\x00" * 10), "")
        # Valid-looking BMP header with a sane offset/size.
        bmp = (
            b"BM" + (100).to_bytes(4, "little") + b"\x00\x00\x00\x00"
            + (54).to_bytes(4, "little") + b"\x00" * 16
        )
        self.assertEqual(_sniff_image_ext(bmp), ".bmp")
        # HEIC is not mapped to .avif.
        heic = b"\x00\x00\x00\x18ftypheic" + b"\x00" * 16
        self.assertEqual(_sniff_image_ext(heic), "")
        self.assertEqual(
            _sniff_image_ext(b"\x00\x00\x00\x18ftypavif" + b"\x00" * 16), ".avif"
        )


if __name__ == "__main__":
    unittest.main()
