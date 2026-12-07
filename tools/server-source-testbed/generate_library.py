#!/usr/bin/env python3
"""Generate a small synthetic test library for the ADR-0014 server-source testbed.

Everything is generated from scratch (no copyrighted material): numbered PNG pages packed as
CBZ with ComicInfo.xml, EPUB 3 books with Calibre series metadata, and a small PDF whose pages
are drawn text. Standard library only, so it runs with `python3 -I`.

Usage: python3 -I generate_library.py <output-dir>
"""

from __future__ import annotations

import struct
import sys
import zipfile
import zlib
from pathlib import Path

# 5x7 bitmap digits and a few letters, enough to stamp "P12" / "V1" style labels on pages.
GLYPHS = {
    "0": ["01110", "10001", "10011", "10101", "11001", "10001", "01110"],
    "1": ["00100", "01100", "00100", "00100", "00100", "00100", "01110"],
    "2": ["01110", "10001", "00001", "00010", "00100", "01000", "11111"],
    "3": ["11110", "00001", "00001", "01110", "00001", "00001", "11110"],
    "4": ["00010", "00110", "01010", "10010", "11111", "00010", "00010"],
    "5": ["11111", "10000", "11110", "00001", "00001", "10001", "01110"],
    "6": ["00110", "01000", "10000", "11110", "10001", "10001", "01110"],
    "7": ["11111", "00001", "00010", "00100", "01000", "01000", "01000"],
    "8": ["01110", "10001", "10001", "01110", "10001", "10001", "01110"],
    "9": ["01110", "10001", "10001", "01111", "00001", "00010", "01100"],
    "P": ["11110", "10001", "10001", "11110", "10000", "10000", "10000"],
    "V": ["10001", "10001", "10001", "10001", "10001", "01010", "00100"],
    "C": ["01110", "10001", "10000", "10000", "10000", "10001", "01110"],
    "-": ["00000", "00000", "00000", "11111", "00000", "00000", "00000"],
    " ": ["00000"] * 7,
}

PAGE_W, PAGE_H = 600, 900


def png(label: str, hue: int) -> bytes:
    """A PAGE_W x PAGE_H RGB PNG: a tinted background, a frame and a large stamped label."""
    bg = ((hue * 53) % 200 + 40, (hue * 97) % 200 + 40, (hue * 151) % 200 + 40)
    scale = 18
    text_w = len(label) * 6 * scale
    ox, oy = max(0, (PAGE_W - text_w) // 2), (PAGE_H - 7 * scale) // 2
    lit = set()
    for i, ch in enumerate(label):
        rows = GLYPHS.get(ch, GLYPHS[" "])
        for gy, row in enumerate(rows):
            for gx, bit in enumerate(row):
                if bit == "1":
                    lit.add((i * 6 + gx, gy))
    raw = bytearray()
    for y in range(PAGE_H):
        raw.append(0)
        for x in range(PAGE_W):
            if x < 8 or y < 8 or x >= PAGE_W - 8 or y >= PAGE_H - 8:
                raw += b"\x10\x10\x10"
            elif ox <= x < ox + text_w and oy <= y < oy + 7 * scale and ((x - ox) // scale, (y - oy) // scale) in lit:
                raw += b"\xff\xff\xff"
            else:
                raw += bytes(bg)

    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)

    ihdr = struct.pack(">IIBBBBB", PAGE_W, PAGE_H, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw), 9)) + chunk(b"IEND", b"")


def comic_info(series: str, number: str, volume: int | None, title: str, pages: int) -> str:
    vol = f"  <Volume>{volume}</Volume>\n" if volume is not None else ""
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<ComicInfo xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">\n'
        f"  <Title>{title}</Title>\n  <Series>{series}</Series>\n  <Number>{number}</Number>\n{vol}"
        f"  <PageCount>{pages}</PageCount>\n  <Writer>Synthetic Fixture</Writer>\n"
        "  <LanguageISO>en</LanguageISO>\n  <Manga>Yes</Manga>\n</ComicInfo>\n"
    )


def write_cbz(path: Path, series: str, number: str, volume: int | None, label: str, pages: int, hue: int) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w", zipfile.ZIP_STORED) as z:
        z.writestr("ComicInfo.xml", comic_info(series, number, volume, f"{series} {label}", pages))
        for p in range(1, pages + 1):
            z.writestr(f"{p:03d}.png", png(f"{label}P{p}", hue + p))


def write_epub(path: Path, title: str, series: str, index: int, chapters: int) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    uid = f"urn:uuid:00000000-0000-4000-8000-{index:012d}"
    manifest = "\n".join(
        f'    <item id="c{i}" href="c{i}.xhtml" media-type="application/xhtml+xml"/>' for i in range(1, chapters + 1)
    )
    spine = "\n".join(f'    <itemref idref="c{i}"/>' for i in range(1, chapters + 1))
    opf = f"""<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:opf="http://www.idpf.org/2007/opf">
    <dc:identifier id="uid">{uid}</dc:identifier>
    <dc:title>{title}</dc:title>
    <dc:creator>Synthetic Fixture</dc:creator>
    <dc:language>en</dc:language>
    <meta property="dcterms:modified">2026-11-27T00:00:00Z</meta>
    <meta property="belongs-to-collection" id="series">{series}</meta>
    <meta refines="#series" property="collection-type">series</meta>
    <meta refines="#series" property="group-position">{index}</meta>
    <meta name="calibre:series" content="{series}"/>
    <meta name="calibre:series_index" content="{index}"/>
  </metadata>
  <manifest>
    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
{manifest}
  </manifest>
  <spine>
{spine}
  </spine>
</package>
"""
    nav_items = "\n".join(f'      <li><a href="c{i}.xhtml">Chapter {i}</a></li>' for i in range(1, chapters + 1))
    nav = f"""<?xml version="1.0" encoding="utf-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>{title}</title></head>
<body><nav epub:type="toc"><ol>
{nav_items}
</ol></nav></body></html>
"""
    container = """<?xml version="1.0" encoding="utf-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>
"""
    with zipfile.ZipFile(path, "w") as z:
        z.writestr(zipfile.ZipInfo("mimetype"), "application/epub+zip", compress_type=zipfile.ZIP_STORED)
        z.writestr("META-INF/container.xml", container, compress_type=zipfile.ZIP_DEFLATED)
        z.writestr("OEBPS/content.opf", opf, compress_type=zipfile.ZIP_DEFLATED)
        z.writestr("OEBPS/nav.xhtml", nav, compress_type=zipfile.ZIP_DEFLATED)
        for i in range(1, chapters + 1):
            body = "\n".join(
                f"<p>Synthetic paragraph {p} of chapter {i} in {title}. This text exists only as a test fixture.</p>"
                for p in range(1, 41)
            )
            xhtml = (
                '<?xml version="1.0" encoding="utf-8"?>\n<html xmlns="http://www.w3.org/1999/xhtml">'
                f"<head><title>Chapter {i}</title></head><body><h1>Chapter {i}</h1>\n{body}\n</body></html>\n"
            )
            z.writestr(f"OEBPS/c{i}.xhtml", xhtml, compress_type=zipfile.ZIP_DEFLATED)


def write_pdf(path: Path, pages: int) -> None:
    """A minimal PDF 1.4 with one Helvetica text line per page."""
    path.parent.mkdir(parents=True, exist_ok=True)
    objects: list[bytes] = []
    page_ids = [3 + i * 2 for i in range(pages)]
    font_id = 3 + pages * 2
    objects.append(b"<< /Type /Catalog /Pages 2 0 R >>")
    kids = " ".join(f"{pid} 0 R" for pid in page_ids)
    objects.append(f"<< /Type /Pages /Kids [{kids}] /Count {pages} >>".encode())
    for i in range(pages):
        content = f"BT /F1 48 Tf 120 420 Td (PDF PAGE {i + 1}) Tj ET".encode()
        objects.append(
            f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 600 900] /Contents {page_ids[i] + 1} 0 R "
            f"/Resources << /Font << /F1 {font_id} 0 R >> >> >>".encode()
        )
        objects.append(b"<< /Length " + str(len(content)).encode() + b" >>\nstream\n" + content + b"\nendstream")
    objects.append(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
    out = bytearray(b"%PDF-1.4\n")
    offsets = []
    for n, body in enumerate(objects, start=1):
        offsets.append(len(out))
        out += f"{n} 0 obj\n".encode() + body + b"\nendobj\n"
    xref = len(out)
    out += f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode()
    for off in offsets:
        out += f"{off:010d} 00000 n \n".encode()
    out += f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode()
    path.write_bytes(bytes(out))


def main() -> None:
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    root = Path(sys.argv[1])
    manga = root / "manga"
    books = root / "books"
    # A volume-numbered series and a chapter-numbered series.
    for v in range(1, 4):
        write_cbz(manga / "Synthetic Saga" / f"Synthetic Saga v{v:02d}.cbz", "Synthetic Saga", str(v), v, f"V{v}", 6, v * 10)
    for c in range(1, 6):
        write_cbz(manga / "Pixel Tales" / f"Pixel Tales c{c:03d}.cbz", "Pixel Tales", str(c), None, f"C{c}", 4, c * 7)
    write_pdf(manga / "Vector Pages" / "Vector Pages 01.pdf", 5)
    for b in range(1, 3):
        write_epub(books / "Sample Chronicle" / f"Sample Chronicle {b}.epub", f"Sample Chronicle {b}", "Sample Chronicle", b, 3)
    # Suwayomi's local source expects <local>/<manga title>/<chapter>.cbz.
    suwayomi = root / "suwayomi-local"
    for c in range(1, 4):
        write_cbz(suwayomi / "Pixel Tales" / f"Chapter {c}.cbz", "Pixel Tales", str(c), None, f"C{c}", 4, c * 7)
    print(f"wrote synthetic library to {root}")


if __name__ == "__main__":
    main()
