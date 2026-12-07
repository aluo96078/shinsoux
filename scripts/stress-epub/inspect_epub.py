#!/usr/bin/env python3
"""檢查生成的 EPUB 是否符合 Shinsou 匯入器的封存檔限制（0012 §2）與 ZIP 結構要求。

  /tmp/shinsou-stress/venv/bin/python -I scripts/stress-epub/inspect_epub.py FILE.epub [...]

輸出：entry 數、中央目錄大小、mimetype 是否第一個且 STORED、最大壓縮比、最大單一文件（XHTML/OPF/NAV）大小、
圖片抽樣的實際尺寸與格式。
"""
import io
import os
import sys
import zipfile

from PIL import Image

Image.MAX_IMAGE_PIXELS = None
XML_LIMIT = 4 * 1024 * 1024
SPINE_DOC_LIMIT = 32 * 1024 * 1024
CD_LIMIT = 8 * 1024 * 1024
ENTRY_LIMIT = 100_000
RATIO_LIMIT = 200


def inspect(path, sample=6):
    out = {"file": path, "bytes": os.path.getsize(path)}
    with zipfile.ZipFile(path) as z:
        infos = z.infolist()
        out["entries"] = len(infos)
        first = infos[0] if infos else None
        out["mimetype_first_stored"] = bool(first and first.filename == "mimetype" and first.compress_type == zipfile.ZIP_STORED and not first.extra)
        cd = sum(46 + len(i.filename.encode("utf-8")) + len(i.extra) + len(i.comment) for i in infos)
        out["central_directory_bytes"] = cd
        worst = max(infos, key=lambda i: (i.file_size / max(1, i.compress_size)) if i.compress_type != zipfile.ZIP_STORED else 0)
        out["max_ratio"] = round(worst.file_size / max(1, worst.compress_size), 1) if worst.compress_type != zipfile.ZIP_STORED else 1.0
        out["max_ratio_entry"] = worst.filename
        text = [i for i in infos if i.filename.endswith((".xhtml", ".opf", ".ncx", ".css"))]
        big = max(text, key=lambda i: i.file_size) if text else None
        out["largest_text_entry"] = (big.filename, big.file_size) if big else None
        out["largest_xml_meta"] = max(((i.filename, i.file_size) for i in infos if i.filename.endswith((".opf", ".ncx")) or i.filename.endswith("nav.xhtml")), key=lambda t: t[1], default=None)
        problems = []
        if len(infos) > ENTRY_LIMIT:
            problems.append("entries > 100,000")
        if cd > CD_LIMIT:
            problems.append("central directory > 8 MiB")
        if out["max_ratio"] >= RATIO_LIMIT:
            problems.append(f"ratio >= {RATIO_LIMIT}")
        if big and big.file_size > SPINE_DOC_LIMIT:
            problems.append("text entry > 32 MiB")
        if out["largest_xml_meta"] and out["largest_xml_meta"][1] > XML_LIMIT:
            problems.append("opf/ncx/nav > 4 MiB")
        out["problems"] = problems
        # 圖片抽樣
        imgs_ = [i for i in infos if i.filename.lower().endswith((".jpg", ".png", ".gif", ".webp"))]
        step = max(1, len(imgs_) // sample)
        dims = []
        for i in imgs_[::step][:sample]:
            if i.file_size > 80 * 1024 * 1024:
                continue
            try:
                with z.open(i) as f:
                    im = Image.open(io.BytesIO(f.read()))
                    dims.append((i.filename.rsplit("/", 1)[-1], im.format, im.size, im.mode))
            except Exception as e:  # noqa
                dims.append((i.filename, "ERR", str(e)))
        out["image_samples"] = dims
        out["testzip_first_bad"] = None  # 全量 CRC 檢查太慢，改用 --crc
        if "--crc" in sys.argv:
            out["testzip_first_bad"] = z.testzip()
    return out


if __name__ == "__main__":
    for p in [a for a in sys.argv[1:] if not a.startswith("--")]:
        r = inspect(p)
        print(f"== {p}")
        for k, v in r.items():
            if k != "file":
                print(f"   {k}: {v}")
