"""mixed-1gb：綜合書（多章、圖文、表格、ruby、直排章節、註腳、3 層 TOC、多語言）。"""
import time

import imgs
import tables as T
from books_img import add_cover, img_el, new_book
from common import Synth, _HIRA, _KANJI, finish_summary, rel, xesc

MIB = 1024 * 1024
L_OK = ("success", "")

EXTRA_CSS = """
.tcy { text-combine-upright: all; -webkit-text-combine: horizontal; }
.fig-r { float: right; width: 38%; margin: 0 0 0.5em 1em; }
.fig-l { float: left; width: 38%; margin: 0 1em 0.5em 0; }
.rtl { text-align: right; }
.note { font-size: 0.85em; border-top: 1px solid #aaa; }
.gal img { display: block; margin: 0 auto; }
"""


def ruby_line(S, n):
    out = []
    for _ in range(n):
        x = S.rng.random()
        if x < 0.35:
            k = S.rng.choice(_KANJI)
            rt = "".join(S.rng.choices(_HIRA, k=S.rng.randint(1, 3)))
            out.append(f"<ruby>{k}<rp>(</rp><rt>{rt}</rt><rp>)</rp></ruby>")
        else:
            out.append(S.rng.choice(_HIRA))
    return "".join(out) + "。"


def build_mixed(outdir, target_mb=1024, name="mixed-1gb.epub"):
    t0 = time.time()
    b = new_book(outdir, name, "Stress: Mixed 1 GiB", "mixed", lang="en", extra_meta='<dc:subject>stress test</dc:subject>')
    add_cover(b, "mixed")
    b.add_item("css/mixed.css", EXTRA_CSS.encode(), mt="text/css")
    CSS = ("css/main.css", "css/mixed.css")
    gaiji = imgs.png(32, 32, "GAIJI", grain=0)
    b.add_item("images/gaiji.png", gaiji, mt="image/png")
    target = int(target_mb * MIB)
    vols = 0

    def chap(vol, ch, title, body, *, lang=None, props=(), body_attrs="", sections=(), case=None):
        href = f"text/v{vol:02d}c{ch:02d}.xhtml"
        b.add_xhtml(href, title, body, lang=lang, css=CSS, props=props, body_attrs=body_attrs)
        b.toc(2, title, href)
        for sid, st in sections:
            b.toc(3, st, f"{href}#{sid}")
        if case and vol == 1:
            cid, spec, rich, layout, kw = case
            b.case(cid, href, spec + "（每一卷都有相同結構的章節）", rich, layout, title=title, toc=False, **kw)
        return href

    while True:
        vols += 1
        v = vols
        S = Synth("mixed", v)
        first_href = f"text/v{v:02d}c01.xhtml"
        b.toc(1, f"Volume {v}", first_href)

        # ch1 多語言散文 + 浮動圖 + 註腳（TXT-01、IMG-11、TXT-14）
        body = [f"<h1>Volume {v} Chapter 1: mixed languages</h1>"]
        sections = []
        notes = []
        for s in range(3):
            sid = f"s{s + 1}"
            sections.append((sid, f"Section {v}.1.{s + 1}"))
            body.append(f'<h2 id="{sid}">Section {v}.1.{s + 1}</h2>')
            href_here = f"text/v{v:02d}c01.xhtml"
            for p in range(14):
                lang = ["en", "zh-Hant", "zh-Hans", "ja", "ko"][(p + s) % 5]
                txt = xesc(S.paragraph(lang, 5))
                if p % 5 == 2:
                    nid = len(notes) + 1
                    txt += f'<a epub:type="noteref" id="r{nid}" href="#fn{nid}"><sup>{nid}</sup></a>'
                    notes.append(f'<aside epub:type="footnote" id="fn{nid}" class="note"><p><a href="#r{nid}">{nid}.</a> {xesc(S.sentence("en"))}</p></aside>')
                if p % 7 == 3:
                    ident = f"V{v:02d}-fig{s}{p}"
                    data = imgs.jpeg(600, 400, ident, quality=82, grain=60)
                    ih = f"images/fig/{ident}.jpg"
                    b.add_item(ih, data, mt="image/jpeg")
                    side = "fig-r" if p % 2 else "fig-l"
                    body.append(f'<figure class="{side}">{img_el(href_here, ih, ident + " 600x400 JPEG landscape", 600, 400)}<figcaption>{ident}</figcaption></figure>')
                body.append(f'<p lang="{lang}"{" dir=" + chr(34) + "rtl" + chr(34) if lang == "ar" else ""}>{txt}</p>')
        body.append("<hr/>" + "\n".join(notes))
        chap(v, 1, f"Vol {v} Ch 1 Mixed languages, figures, footnotes", "\n".join(body), sections=sections,
             case=("TXT-01", "繁中、簡中、英、日、韓混排段落；浮動圖（IMG-11）；5 個註腳（TXT-14，雙向錨點）；3 個小節（TOC 第 3 層）",
                   ("success", "多語言字體 fallback；註腳浮層；浮動圖轉為區塊圖（float 忽略）"), ("success", "WebView 依原 CSS"), {}))

        # ch2 ruby + 外字圖（TXT-05、B3）
        body = [f"<h1>Volume {v} Chapter 2: ruby and gaiji</h1>"]
        sections = []
        for s in range(2):
            sid = f"s{s + 1}"
            sections.append((sid, f"Section {v}.2.{s + 1}"))
            body.append(f'<h2 id="{sid}">Section {v}.2.{s + 1}</h2>')
            for p in range(20):
                line = ruby_line(S, 60)
                gj = f'<img class="gaiji" src="{rel(f"text/v{v:02d}c02.xhtml", "images/gaiji.png")}" alt="gaiji" width="32" height="32"/>'
                parts = line.split("。")
                body.append(f'<p lang="ja">{parts[0]}{gj}{ruby_line(S, 20)}</p>')
        chap(v, 2, f"Vol {v} Ch 2 Ruby and gaiji", "\n".join(body), lang="ja", sections=sections,
             case=("TXT-05", "日文 ruby/rt/rp；每段含行內外字圖 <img class=gaiji>（B3 橫排）", ("success", "ruby 以字上方注音；外字圖行內高度 1em"), L_OK, {}))

        # ch3 表格
        body = [f"<h1>Volume {v} Chapter 3: tables</h1>"]
        body.append(T.grid(S, f"MIX-V{v:02d}-t1", 12, 5, caption="grid 12x5"))
        h, m = T.merged_grid(S, f"MIX-V{v:02d}-t2", 14, 6, p_merge=0.35)
        body.append(h)
        body.append(T.nested(S, f"MIX-V{v:02d}-t3", 3))
        chap(v, 3, f"Vol {v} Ch 3 Tables", "\n".join(body), sections=[],
             case=("TBL-07", "格線、合併儲存格、3 層巢狀表格", ("degrade", "合併/巢狀 → 線性化"), L_OK, {}))

        # ch4 直排章節（TXT-06）
        body = [f'<h1>Volume {v} Chapter 4: vertical writing</h1>']
        for p in range(30):
            body.append(f'<p>{ruby_line(S, 80)} <span class="tcy">{S.rng.randint(10, 99)}</span>{xesc(S.sentence("ja"))}</p>')
        chap(v, 4, f"Vol {v} Ch 4 Vertical writing (ja)", "\n".join(body), lang="ja", body_attrs=' class="vertical"',
             case=("TXT-06", "章節層級 writing-mode: vertical-rl；含 ruby、縱中橫（text-combine-upright）", ("success", "直排引擎；ruby 在右側；縱中橫"), ("success", "WebView 直排"), {}))

        # ch5 阿拉伯文 RTL（TXT-07）
        body = [f'<h1 lang="en">Volume {v} Chapter 5: RTL</h1>']
        for p in range(25):
            body.append(f'<p class="rtl" dir="rtl" lang="ar">{xesc(S.paragraph("ar", 4))} {xesc(S.word())} 2026 {xesc(S.sentence("ar"))}</p>')
        chap(v, 5, f"Vol {v} Ch 5 Arabic RTL", "\n".join(body), lang="ar",
             case=("TXT-07", "阿拉伯文 RTL 段落，夾雜拉丁字與數字（雙向文字）", ("success", "rtl 文字方向；翻頁方向仍依書"), L_OK, {}))

        # ch6 圖庫（A7 / IMG-10 風格）：40 張全頁圖
        href = f"text/v{v:02d}c06.xhtml"
        body = [f"<h1>Volume {v} Chapter 6: illustration gallery</h1>", '<div class="gal">']
        sections = []
        for i in range(40):
            ident = f"V{v:02d}-gal-{i + 1:02d}"
            data = imgs.jpeg(1200, 1800, ident, quality=82, grain=95)
            ih = f"images/gal/v{v:02d}-{i + 1:02d}.jpg"
            b.add_item(ih, data, mt="image/jpeg")
            if i % 10 == 0:
                sections.append((f"g{i + 1}", f"Pages {i + 1}-{i + 10}"))
                body.append(f'<h2 id="g{i + 1}">Pages {i + 1}-{i + 10}</h2>')
            body.append(f"<div>{img_el(href, ih, ident + ' 1200x1800 JPEG portrait', 1200, 1800)}</div>")
        body.append("</div>")
        chap(v, 6, f"Vol {v} Ch 6 Gallery", "\n".join(body), sections=sections,
             case=("A7", "40 張全頁圖（1200x1800）的圖庫章；TOC 第 3 層為頁段", ("success", "翻頁穿過圖片不 OOM"), L_OK, {}))

        # ch7–8：長篇純文字（多語言），增加章數與文字量
        for ch in (7, 8):
            body = [f"<h1>Volume {v} Chapter {ch}: long prose</h1>"]
            sections = []
            for s in range(2):
                sid = f"s{s + 1}"
                sections.append((sid, f"Section {v}.{ch}.{s + 1}"))
                body.append(f'<h2 id="{sid}">Section {v}.{ch}.{s + 1}</h2>')
                for p in range(60):
                    body.append(f"<p>{xesc(S.mixed_paragraph(4))}</p>")
            chap(v, ch, f"Vol {v} Ch {ch} Long prose", "\n".join(body), sections=sections,
                 case=("TXT-03", "每章 120 個多語言混排段落", ("success", ""), L_OK, {}) if ch == 7 else None)

        if v == 1:
            b.case("EPUB-05", first_href, "3 層巢狀 TOC：Volume > Chapter > Section（每卷重複）", ("success", "巢狀 ≤ 64；依「最深且公平的一層」選層分章"),
                   ("success", ""), title="EPUB-05 nested TOC (see Volume 1)", toc=False, extra={"depth": 3})
        if b.bytes_written >= target - 6 * MIB:
            break
    b.case("PERF-12", "text/v01c01.xhtml", f"綜合書：{vols} 卷 x 8 章，3 層 TOC", ("success", "匯入、開章、翻頁、備份流程；大書條件下 heap 與磁碟門檻"),
           ("success", ""), title="MIXED overview", toc=False, extra={"volumes": vols})
    b.finish()
    return finish_summary(b, t0), b.cases
