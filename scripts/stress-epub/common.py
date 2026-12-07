"""EPUB 串流寫入器、合成文字、案例登錄。

- ZIP 逐 entry 寫入（zipfile.writestr），圖片等已壓縮資源用 STORED，XHTML/CSS/XML 用 DEFLATE。
- mimetype 是第一個 entry，STORED，無 extra field。
- 記憶體只和「單一 entry」與 manifest/spine/TOC 的中繼資料成正比，不隨封存檔大小成長。
"""
import hashlib
import json
import os
import posixpath
import random
import time
import urllib.parse
import zipfile
from xml.sax.saxutils import escape, quoteattr

from imgs import seed_of

FIXED_DT = (2026, 1, 1, 0, 0, 0)
MODIFIED = "2026-01-01T00:00:00Z"
NS_XHTML = "http://www.w3.org/1999/xhtml"
NS_EPUB = "http://www.idpf.org/2007/ops"

MEDIA = {
    "xhtml": "application/xhtml+xml", "css": "text/css", "jpg": "image/jpeg", "jpeg": "image/jpeg",
    "png": "image/png", "gif": "image/gif", "svg": "image/svg+xml", "webp": "image/webp",
    "ttf": "font/ttf", "otf": "font/otf", "woff": "font/woff", "woff2": "font/woff2",
}
# 已壓縮或不值得再壓的格式一律 STORED
STORED_EXT = {"jpg", "jpeg", "png", "gif", "webp", "woff", "woff2", "ttf", "otf"}


def ext_of(href):
    return href.rsplit(".", 1)[-1].lower() if "." in href else ""


def rel(from_href, to_href):
    base = posixpath.dirname(from_href) or "."
    return urllib.parse.quote(posixpath.relpath(to_href, base), safe="/#:@!$&'()*+,;=~-._")


def q(href):
    """manifest/HTML 屬性裡的 URL（百分比編碼）。"""
    return urllib.parse.quote(href, safe="/#:@!$&'()*+,;=~-._")


# ------------------------------------------------------------------ 文字合成
_HANT = ("的一是不了人我在有他這中大來上國個到說們為子和你地出道也時年得就那要下以生會自著去之過家學對可她裡後小麼心多天而能好都然沒日於起還發成事只作當想看文無開手十用主行方又如前所本見經頭面公同三已老從動兩長知民樣現分將外但身些與高意進把法此實回二理美點月明其種聲全工己話兒者向情部正名定女問力機給等幾很業最間新什少被先山水火風雲雨雪花草樹林石海河湖田路門窗燈書筆墨紙琴歌夢影光暗春夏秋冬晨暮夜夕朝")
_HANS = ("的一是不了人我在有他这中大来上国个到说们为子和你地出道也时年得就那要下以生会自着去之过家学对可她里后小么心多天而能好都然没日于起还发成事只作当想看文无开手十用主行方又如前所本见经头面公同三已老从动两长知民样现分将外但身些与高意进把法此实回二理美点月明其种声全工己话儿者向情部正名定女问力机给等几很业最间新什少被先山水火风云雨雪花草树林石海河湖田路门窗灯书笔墨纸琴歌梦影光暗春夏秋冬晨暮夜夕朝")
_KANJI = ("日本語私彼女先生学校行食見聞読書話思考知分間時今年月火水木金土東西南北山川海空花鳥風雲雨雪春夏秋冬朝夜愛心夢光影道駅町村国人大小中上下")
_HIRA = "あいうえおかきくけこさしすせそたちつてとなにぬねのはひふへほまみむめもやゆよらりるれろわをん"
_KATA = "アイウエオカキクケコサシスセソタチツテトナニヌネノハヒフヘホマミムメモヤユヨラリルレロワヲン"
_HANGUL = "".join(chr(c) for c in range(0xAC00, 0xAC00 + 11172, 37))  # 稀疏取樣約 300 個音節
_ARABIC = "ابتثجحخدذرزسشصضطظعغفقكلمنهوي"
_ONSET = ["", "b", "c", "d", "f", "g", "h", "k", "l", "m", "n", "p", "r", "s", "t", "v", "w", "br", "cl", "st", "tr", "sh", "th"]
_VOWEL = ["a", "e", "i", "o", "u", "ai", "ea", "ou", "ia", "oo"]
_CODA = ["", "", "n", "r", "s", "t", "l", "m", "nd", "st", "ng"]

LANGS = ["en", "zh-Hant", "zh-Hans", "ja", "ko", "ar"]


class Synth:
    """決定性的合成散文。內容無意義，但字元分布像各語言文字，壓縮比約 2–4。"""

    def __init__(self, *seed):
        self.rng = random.Random(seed_of(*seed))

    def _word_latin(self):
        r = self.rng
        return "".join(r.choice(_ONSET) + r.choice(_VOWEL) + r.choice(_CODA) for _ in range(r.randint(1, 4)))

    def sentence(self, lang="en"):
        r = self.rng
        if lang == "en":
            n = r.randint(5, 14)
            s = " ".join(self._word_latin() for _ in range(n))
            return s[0].upper() + s[1:] + r.choice([".", ".", ".", "?", "!"])
        if lang in ("zh-Hant", "zh-Hans"):
            pool = _HANT if lang == "zh-Hant" else _HANS
            n = r.randint(8, 28)
            parts = []
            left = n
            while left > 0:
                k = min(left, r.randint(3, 9))
                parts.append("".join(r.choices(pool, k=k)))
                left -= k
            return "，".join(parts) + r.choice(["。", "。", "。", "？", "！"])
        if lang == "ja":
            n = r.randint(10, 32)
            out = []
            for _ in range(n):
                x = r.random()
                out.append(r.choice(_KANJI) if x < 0.3 else r.choice(_HIRA) if x < 0.85 else r.choice(_KATA))
            return "".join(out[: n // 2]) + "、" + "".join(out[n // 2:]) + "。"
        if lang == "ko":
            n = r.randint(3, 8)
            words = ["".join(r.choices(_HANGUL, k=r.randint(1, 4))) for _ in range(n)]
            return " ".join(words) + r.choice([".", "."])
        if lang == "ar":
            n = r.randint(4, 10)
            words = ["".join(r.choices(_ARABIC, k=r.randint(2, 7))) for _ in range(n)]
            return " ".join(words) + "."
        raise ValueError(lang)

    def paragraph(self, lang="en", sentences=None):
        n = sentences or self.rng.randint(2, 6)
        sep = " " if lang in ("en", "ko", "ar") else ""
        return sep.join(self.sentence(lang) for _ in range(n))

    def text_of_len(self, lang, nchars):
        out, total = [], 0
        sep = " " if lang in ("en", "ko", "ar") else ""
        while total < nchars:
            s = self.sentence(lang)
            out.append(s)
            total += len(s) + len(sep)
        return sep.join(out)[:nchars]

    def mixed_paragraph(self, sentences=None):
        n = sentences or self.rng.randint(3, 8)
        parts = []
        for _ in range(n):
            lang = self.rng.choice(LANGS)
            parts.append(self.sentence(lang))
        return " ".join(parts)

    def word(self):
        return self._word_latin()


def xesc(s):
    return escape(s, {'"': "&quot;"})


# ------------------------------------------------------------------ Book
class Book:
    def __init__(self, path, title, ident_seed, *, lang="en", version="3.0", ppd=None, epub2_ncx=True,
                 content_dir="OEBPS", creators=None, extra_meta="", skip_mimetype=False,
                 mimetype_compressed=False, spine_toc=True):
        self.path = path
        self.title = title
        self.lang = lang
        self.cdir = content_dir
        self.ppd = ppd
        self.uid = "urn:uuid:" + str(__import__("uuid").UUID(bytes=hashlib.sha256(f"{ident_seed}".encode()).digest()[:16], version=4))
        self.creators = creators or ["Shinsou Stress Generator"]
        self.extra_meta = extra_meta
        self.ncx = epub2_ncx
        self.version = version
        self.items = []     # dict(id, href, mt, props, fallback)
        self.spine = []     # (id, linear)
        self.toc_entries = []  # (level, title, href)
        self.cases = []
        self.cover_id = None
        self._n = 0
        self.bytes_written = 0
        self.entry_count = 0
        self.opf_hook = None
        self.nav_hook = None
        self.spine_toc = spine_toc
        self.nav_href = "nav.xhtml"
        self.ncx_href = "toc.ncx"
        self.f = open(path, "wb")
        self.zf = zipfile.ZipFile(self.f, "w", zipfile.ZIP_DEFLATED, allowZip64=True, compresslevel=6)
        if not skip_mimetype:
            zi = zipfile.ZipInfo("mimetype", FIXED_DT)
            zi.compress_type = zipfile.ZIP_DEFLATED if mimetype_compressed else zipfile.ZIP_STORED
            zi.external_attr = 0o644 << 16
            self.zf.writestr(zi, b"application/epub+zip")
            self.entry_count += 1
        self.write_raw("META-INF/container.xml",
                       ('<?xml version="1.0" encoding="UTF-8"?>\n'
                        '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">\n'
                        f'<rootfiles><rootfile full-path="{self.cdir}/content.opf" media-type="application/oebps-package+xml"/></rootfiles>\n'
                        '</container>\n').encode())

    # ---- 低階
    def write_raw(self, name, data, compress=True, method=None):
        zi = zipfile.ZipInfo(name, FIXED_DT)
        zi.external_attr = 0o644 << 16
        zi.compress_type = method if method is not None else (zipfile.ZIP_DEFLATED if compress else zipfile.ZIP_STORED)
        self.zf.writestr(zi, data)
        self.bytes_written += len(data)
        self.entry_count += 1

    def next_id(self, prefix="i"):
        self._n += 1
        return f"{prefix}{self._n}"

    # ---- 資源
    def add_item(self, href, data, *, mt=None, id=None, props=(), compress=None, fallback=None,
                 in_manifest=True, method=None):
        e = ext_of(href)
        mt = mt or MEDIA.get(e, "application/octet-stream")
        if compress is None:
            compress = e not in STORED_EXT
        self.write_raw(f"{self.cdir}/{href}", data, compress=compress, method=method)
        iid = id or self.next_id("r")
        if in_manifest:
            self.items.append(dict(id=iid, href=href, mt=mt, props=list(props), fallback=fallback))
        return iid

    def xhtml_doc(self, href, title, body, *, lang=None, css=("css/main.css",), head_extra="", body_attrs="", html_attrs=""):
        lang = lang or self.lang
        links = "".join(f'<link rel="stylesheet" type="text/css" href="{rel(href, c)}"/>' for c in css)
        return ('<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE html>\n'
                f'<html xmlns="{NS_XHTML}" xmlns:epub="{NS_EPUB}" lang="{lang}" xml:lang="{lang}"{html_attrs}>\n'
                f'<head><meta charset="utf-8"/><title>{xesc(title)}</title>{links}{head_extra}</head>\n'
                f'<body{body_attrs}>\n{body}\n</body>\n</html>\n')

    def add_xhtml(self, href, title, body, *, lang=None, css=("css/main.css",), props=(), linear=True,
                  toc=None, spine=True, head_extra="", body_attrs="", html_attrs="", id=None, raw=None, method=None):
        """toc: (level, title) 或 (level, title, fragment)。"""
        doc = self.xhtml_doc(href, title, body, lang=lang, css=css, head_extra=head_extra, body_attrs=body_attrs, html_attrs=html_attrs)
        iid = self.add_item(href, raw if raw is not None else doc.encode("utf-8"), mt=MEDIA["xhtml"], props=props, id=id, compress=True, method=method)
        if spine:
            self.spine.append((iid, linear))
        if toc:
            self.toc_entries.append((toc[0], toc[1], href + (("#" + toc[2]) if len(toc) > 2 else "")))
        return iid

    def toc(self, level, title, href):
        self.toc_entries.append((level, title, href))

    def case(self, cid, href, spec, rich, layout, *, title=None, variant="", defect_risk=False, notes="", toc_level=1,
             toc=True, extra=None):
        """登錄測試案例。rich / layout：(result, detail)。result：success、degrade、reject、n/a。"""
        title = title or f"{cid}{(' ' + variant) if variant else ''}"
        self.cases.append({
            "id": cid, "variant": variant, "file": os.path.basename(self.path),
            "xhtml": (f"{self.cdir}/{href}" if href else ""), "toc_title": title if toc else None, "spec": spec,
            "expected": {"rich": {"result": rich[0], "detail": rich[1]},
                         "layout": {"result": layout[0], "detail": layout[1]}},
            "defect_risk": defect_risk, "notes": notes,
            **(extra or {}),
        })
        if toc:
            self.toc_entries.append((toc_level, title, href))

    # ---- 結尾
    def finish(self, *, write_nav=True):
        nav_id = None
        if write_nav:
            nav = self._nav_xhtml()
            if self.nav_hook:
                nav = self.nav_hook(nav)
            nav_id = self.add_item(self.nav_href, nav.encode("utf-8"), mt=MEDIA["xhtml"], props=["nav"], id="nav")
        ncx_id = None
        if self.ncx:
            ncx_id = self.add_item(self.ncx_href, self._ncx().encode("utf-8"), mt="application/x-dtbncx+xml", id="ncx")
        opf = self._opf()
        if self.opf_hook:
            opf = self.opf_hook(opf)
        self.write_raw(f"{self.cdir}/content.opf", opf.encode("utf-8"))
        self.zf.close()
        self.f.close()

    def _nav_xhtml(self):
        out = []
        out.append('<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE html>\n'
                   f'<html xmlns="{NS_XHTML}" xmlns:epub="{NS_EPUB}" lang="{self.lang}" xml:lang="{self.lang}">\n'
                   f'<head><meta charset="utf-8"/><title>{xesc(self.title)}</title></head>\n<body>\n'
                   '<nav epub:type="toc" id="toc"><h1>Contents</h1>\n')
        out.append(self._nav_ol())
        out.append('</nav>\n</body>\n</html>\n')
        return "".join(out)

    def _nav_ol(self):
        if not self.toc_entries:
            return '<ol><li><a href="%s">%s</a></li></ol>' % (q(self.items[0]["href"]), xesc(self.title))
        buf = []
        stack = []  # 目前已開啟的層級數
        base = self.toc_entries[0][0]
        depth = 0
        first = True
        # 以 level 差來開關 <ol>
        cur_level = base - 1
        for lvl, title, href in self.toc_entries:
            lvl = max(lvl, base)
            if lvl > cur_level + 1:
                lvl = cur_level + 1  # 不允許跳級
            if lvl == cur_level + 1:
                buf.append("<ol>")
            else:
                buf.append("</li>")
                for _ in range(cur_level - lvl):
                    buf.append("</ol></li>")
            buf.append(f'<li><a href="{q(href)}">{xesc(title)}</a>')
            cur_level = lvl
        buf.append("</li>")
        for _ in range(cur_level - base):
            buf.append("</ol></li>")
        buf.append("</ol>")
        return "\n".join(buf) if False else "".join(buf)

    def _ncx(self):
        buf = ['<?xml version="1.0" encoding="UTF-8"?>\n<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">\n'
               f'<head><meta name="dtb:uid" content="{self.uid}"/><meta name="dtb:depth" content="{max([e[0] for e in self.toc_entries] or [1])}"/>'
               '<meta name="dtb:totalPageCount" content="0"/><meta name="dtb:maxPageNumber" content="0"/></head>\n'
               f'<docTitle><text>{xesc(self.title)}</text></docTitle>\n<navMap>\n']
        entries = self.toc_entries or [(1, self.title, self.items[0]["href"] if self.items else "")]
        base = entries[0][0]
        cur = base - 1
        n = 0
        order = {}
        for lvl, title, href in entries:
            lvl = max(lvl, base)
            if lvl > cur + 1:
                lvl = cur + 1
            if lvl <= cur:
                for _ in range(cur - lvl + 1):
                    buf.append("</navPoint>")
            n += 1
            po = order.setdefault(href, len(order) + 1)  # 相同目標必須是相同 playOrder
            buf.append(f'<navPoint id="np{n}" playOrder="{po}"><navLabel><text>{xesc(title)}</text></navLabel><content src="{q(href)}"/>')
            cur = lvl
        for _ in range(cur - base + 1):
            buf.append("</navPoint>")
        buf.append("</navMap>\n</ncx>\n")
        return "".join(buf)

    def _opf(self):
        meta = [f'<dc:identifier id="pub-id">{self.uid}</dc:identifier>',
                f'<dc:title>{xesc(self.title)}</dc:title>',
                f'<dc:language>{self.lang}</dc:language>']
        for i, c in enumerate(self.creators):
            meta.append(f'<dc:creator id="cre{i}">{xesc(c)}</dc:creator>')
        meta.append(f'<meta property="dcterms:modified">{MODIFIED}</meta>')
        if self.cover_id:
            meta.append(f'<meta name="cover" content="{self.cover_id}"/>')
        meta.append(self.extra_meta)
        man = []
        for it in self.items:
            attrs = f'id={quoteattr(it["id"])} href={quoteattr(q(it["href"]))} media-type={quoteattr(it["mt"])}'
            if it["props"]:
                attrs += f' properties="{" ".join(it["props"])}"'
            if it["fallback"]:
                attrs += f' fallback={quoteattr(it["fallback"])}'
            man.append(f"<item {attrs}/>")
        spine = []
        for iid, linear in self.spine:
            spine.append(f'<itemref idref="{iid}"' + ("" if linear else ' linear="no"') + "/>")
        sattr = ' toc="ncx"' if self.ncx and self.spine_toc else ""
        if self.ppd:
            sattr += f' page-progression-direction="{self.ppd}"'
        return ('<?xml version="1.0" encoding="UTF-8"?>\n'
                f'<package xmlns="http://www.idpf.org/2007/opf" version="{self.version}" unique-identifier="pub-id" xml:lang="{self.lang}">\n'
                '<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">\n' + "\n".join(meta) + "\n</metadata>\n"
                "<manifest>\n" + "\n".join(man) + "\n</manifest>\n"
                f"<spine{sattr}>\n" + "\n".join(spine) + "\n</spine>\n</package>\n")


STYLE_MAIN = """\
body { font-family: serif; line-height: 1.6; margin: 5%; }
h1, h2, h3 { line-height: 1.25; }
img { max-width: 100%; height: auto; }
figure { margin: 1em 0; text-align: center; }
figcaption { font-size: 0.85em; color: #555; }
table { border-collapse: collapse; }
td, th { border: 1px solid #888; padding: 2px 4px; vertical-align: top; }
.gaiji { height: 1em; width: 1em; vertical-align: middle; }
.tall { width: 100%; height: auto; }
.pagebreak { page-break-before: always; }
.vertical { writing-mode: vertical-rl; -epub-writing-mode: vertical-rl; -webkit-writing-mode: vertical-rl; }
.nowrap { white-space: nowrap; }
.mono { font-family: monospace; }
.smallimg { max-width: 100%; }
"""


def add_stylesheet(book, extra=""):
    book.add_item("css/main.css", (STYLE_MAIN + extra).encode(), mt=MEDIA["css"], compress=True)


def finish_summary(book, t0):
    size = os.path.getsize(book.path)
    return {"file": os.path.basename(book.path), "bytes": size, "entries": book.entry_count,
            "seconds": round(time.time() - t0, 1)}


def sha256_file(path, chunk=1 << 22):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(chunk)
            if not b:
                break
            h.update(b)
    return h.hexdigest()
