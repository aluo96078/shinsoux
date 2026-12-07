"""表格類書：table-complex、table-heavy。"""
import time

import imgs
import tables as T
from books_img import add_cover, chapter_with_images, img_el, new_book
from common import Synth, finish_summary, rel, xesc

MIB = 1024 * 1024

# 預期結果（富文字 / EPUB 版面）。0010 §3.6：> 8 欄、巢狀、合併 > 20% 會線性化（每列一張卡片）。
R_GRID = ("success", "簡易格線；表頭列每頁重複；每個儲存格一個 block")
R_LINEAR = ("degrade", "欄數 > 8、巢狀或合併過多 → 線性化：每列一張卡片，每格一行「表頭：內容」；文字不丟")
L_OK = ("success", "WebView 依原 CSS 顯示")


def build_table_complex(outdir, name="table-complex.epub"):
    t0 = time.time()
    b = new_book(outdir, name, "Stress: Complex Tables", "table-complex")
    add_cover(b, "table-complex")
    S = Synth("table-complex")
    added = {}

    def page(tid, var, title, body, spec, rich, layout, *, props=(), extra=None):
        href = f"text/{tid.lower()}{('-' + var) if var else ''}.xhtml"
        b.add_xhtml(href, title, f"<h1>{xesc(title)}</h1>\n{body}", props=props)
        b.case(tid, href, spec, rich, layout, title=title, variant=var, extra=extra)
        return href

    page("TBL-01", "", "TBL-01 basic 10x10", T.grid(S, "TBL-01", 10, 10, caption="TBL-01 10 rows x 10 cols (1 header row)"),
         "10 列 x 10 欄（含 1 列表頭）", ("degrade", "10 欄 > 8 → 線性化卡片；文字不丟"), L_OK)
    page("TBL-02", "", "TBL-02 wide 100x100", T.grid(S, "TBL-02", 100, 100, caption="TBL-02 100 rows x 100 cols"),
         "100 列 x 100 欄（1 萬儲存格）", R_LINEAR, ("success", "WebView 橫向捲動或縮放；不閃退"))
    h, m = T.merged_grid(S, "TBL-05", 20, 8, p_merge=0.5, allow_rs=False, max_cs=4)
    page("TBL-05", "", "TBL-05 colspan", h, f"20x8，colspan 合併 {len(m)} 處", ("degrade", "合併儲存格比例高 → 可能線性化"), L_OK)
    h, m = T.merged_grid(S, "TBL-06", 20, 8, p_merge=0.5, allow_cs=False, max_rs=4)
    page("TBL-06", "", "TBL-06 rowspan", h, f"20x8，rowspan 合併 {len(m)} 處", ("degrade", "合併儲存格比例高 → 可能線性化"), L_OK)
    h, m = T.merged_grid(S, "TBL-07", 30, 12, p_merge=0.45, max_cs=4, max_rs=5)
    page("TBL-07", "", "TBL-07 complex merge", h, f"30x12，colspan/rowspan 交錯 {len(m)} 處", ("degrade", "12 欄、合併 > 20% → 線性化"), L_OK)
    for d in (2, 3, 5, 10):
        page("TBL-08", f"depth{d}", f"TBL-08 nested depth {d}", T.nested(S, "TBL-08", d), f"巢狀表格 {d} 層",
             ("degrade", "巢狀表格 → 線性化；深度 ≤ 64 不應拒絕") if d > 1 else R_GRID, L_OK)
    page("TBL-09", "", "TBL-09 thead/tbody/tfoot", T.thead_tbody_tfoot(S, "TBL-09"), "兩列表頭（rowspan/colspan）、3 個 tbody、1 個 tfoot",
         ("success", "表頭列每頁重複；tfoot 位置依 0010（若不支援則視為一般列，不丟字）"), L_OK)
    page("TBL-10", "", "TBL-10 colgroup/col", T.colgroups(S, "TBL-10"), "colgroup + col span + 寬度", R_LINEAR if False else ("success", "欄寬依內容自動分配（忽略 colgroup 寬度）；不丟字"), L_OK)
    page("TBL-11", "", "TBL-11 caption", T.captions(S, "TBL-11"), "caption + caption-side:top/bottom", ("success", "CAPTION block；caption-side 忽略"), L_OK)

    def add_img(ident, kind):
        if kind == "jpg":
            ih, data, mt = f"images/{ident}.jpg", imgs.jpeg(120, 90, ident, grain=16), "image/jpeg"
            w, h = 120, 90
        elif kind == "png":
            ih, data, mt = f"images/{ident}.png", imgs.png(120, 90, ident), "image/png"
            w, h = 120, 90
        else:
            ih, data, mt = f"images/{ident}.svg", imgs.svg_simple(120, 90, ident), "image/svg+xml"
            w, h = 120, 90
        b.add_item(ih, data, mt=mt)
        return rel("text/tbl-12.xhtml", ih), w, h

    page("TBL-12", "", "TBL-12 image cells", T.image_cells(S, "TBL-12", add_img), "儲存格內 JPEG / PNG / SVG 圖片（6 列 x 3 欄，圖片各不同）",
         ("degrade", "儲存格內行內圖（高度 1em 或區塊圖）；SVG 佔位；文字不丟"), L_OK)
    page("TBL-13", "", "TBL-13 long cell", T.long_cell(S, "TBL-13"), "單一儲存格 10,000 字", ("success", "儲存格內文字自動換行；跨頁依列切開（單格超過一頁需確認）"), L_OK)
    page("TBL-14", "", "TBL-14 unbreakable", T.unbreakable(S, "TBL-14"), "超長 URL、5,000 個連續英文字符", ("success", "必須強制斷行，不得撐破頁寬或卡死排版"), L_OK)
    page("TBL-15", "", "TBL-15 empty/uneven", T.empty_and_uneven(S, "TBL-15"), "空白儲存格、不等長資料列", ("success", "缺少的儲存格補空白；不丟字、不當機"), L_OK)
    page("TBL-16", "", "TBL-16 border styles", T.border_styles(S, "TBL-16"), "border-collapse / border-spacing 五種", ("success", "邊框樣式簡化為格線"), L_OK)
    page("TBL-17", "", "TBL-17 column widths", T.col_widths(S, "TBL-17"), "固定 px、百分比、auto、混合", ("success", "欄寬依內容比例分配（忽略指定寬度）"), L_OK)
    page("TBL-18", "", "TBL-18 table-layout", T.layouts(S, "TBL-18"), "table-layout:fixed / auto", ("success", "忽略 table-layout"), L_OK)
    page("TBL-19", "", "TBL-19 alignment", T.alignments(S, "TBL-19"), "vertical-align x text-align 十六種組合", ("success", "text-align 保留；vertical-align 可忽略"), L_OK)
    page("TBL-20", "", "TBL-20 very long table", T.long_table(S, "TBL-20", 1200, 5), "1,200 列 x 5 欄，跨數十頁", ("success", "依列斷頁；表頭列每頁重複"), L_OK)
    page("TBL-21", "", "TBL-21 tall cell", T.tall_cell(S, "TBL-21"), "單一儲存格高度超過一頁（70 個段落）", ("success", "儲存格內依行斷頁，不得無限迴圈或截斷文字"),
         ("success", "WebView 單格超過一頁，分頁模式下需確認不被截斷"))
    page("TBL-22", "", "TBL-22 mixed direction", T.mixed_direction(S, "TBL-22"), "儲存格內 RTL / LTR / vertical-rl / vertical-lr", ("degrade", "RTL 保留；儲存格內直排以橫排呈現（近似）"), L_OK)
    page("TBL-23", "", "TBL-23 composite cells", T.composite(S, "TBL-23", add_img), "儲存格含段落、清單、圖片、連結、MathML",
         ("degrade", "儲存格內 block 各一行；MathML 以替代文字呈現（近似）；連結保留"), ("success", "WebView 顯示 MathML（支援度因平台）"), props=("mathml",))
    b.finish()
    return finish_summary(b, t0), b.cases


def build_table_heavy(outdir, target_mb=100, name="table-heavy.epub"):
    t0 = time.time()
    b = new_book(outdir, name, "Stress: Heavy Tables", "table-heavy")
    add_cover(b, "table-heavy")
    S = Synth("table-heavy")

    def page(tid, var, title, body, spec, rich, layout, *, toc=True, toc_level=1, extra=None):
        href = f"text/{tid.lower()}{('-' + var) if var else ''}.xhtml"
        b.add_xhtml(href, title, f"<h1>{xesc(title)}</h1>\n{body}")
        b.case(tid, href, spec, rich, layout, title=title, variant=var, toc=toc, toc_level=toc_level, extra=extra)
        return href

    page("TBL-03", "", "TBL-03 10,000 rows x 10 cols", T.big_grid(S, "TBL-03", 10000, 10), "10,000 列 x 10 欄（10 萬儲存格，單一 XHTML）",
         ("degrade", "10 欄 → 線性化；10 萬 block 超過 MAX_EPUB_SEMANTIC_BLOCKS(100,000)/BLOCK_BUDGET(65,536)：預期降級或只提供 EPUB 版面，不丟字、不 OOM"),
         ("success", "WebView 渲染 10 萬儲存格；注意記憶體與開章時間"), extra={"cells": 100000})
    page("TBL-04", "", "TBL-04 1,000 rows x 100 cols", T.big_grid(S, "TBL-04", 1000, 100), "1,000 列 x 100 欄（10 萬儲存格，單一 XHTML）",
         ("degrade", "100 欄 → 線性化（每列一張卡片，每卡 100 行）；block 預算同上"), ("success", "WebView 橫向很寬"), extra={"cells": 100000})
    page("TBL-24", "", "TBL-24 1,000 tables in one XHTML", T.many_tables(S, "TBL-24", 1000), "單一 XHTML 1,000 個 3x4 表格（1.2 萬儲存格）",
         ("success", "1,000 個表格各自格線；block 約 1.2 萬"), ("success", ""), extra={"tables": 1000})
    # PERF-06：10 萬個儲存格，分散到多章（不同形狀，含合併）
    b.toc(1, "PERF-06 100,000 cells over 25 chapters", "text/perf06-01.xhtml")
    cells = 0
    for i in range(25):
        href = f"text/perf06-{i + 1:02d}.xhtml"
        parts = []
        # 每章 4,000 儲存格：一張 40x25 格線 + 一張 50x(…) 合併表 + 若干小表
        parts.append(T.big_grid(S, f"PERF-06-{i + 1:02d}a", 100, 20))
        h, m = T.merged_grid(S, f"PERF-06-{i + 1:02d}b", 100, 20, p_merge=0.2, max_cs=3, max_rs=3)
        parts.append(h)
        cells += 4000
        b.add_xhtml(href, f"PERF-06 chapter {i + 1}", f"<h1>PERF-06 chapter {i + 1}</h1>\n" + "\n".join(parts),
                    toc=(2, f"PERF-06 chapter {i + 1}") if i else None)
    b.case("PERF-06", "text/perf06-01.xhtml", "約 100,000 個儲存格分散在 25 章（每章兩張 100x20 的表，一張含合併）",
           ("degrade", "每章約 4,000 block；全書 > 65,536 block 預算 → 依 0010 降級；確認不丟字"), ("success", ""), title="PERF-06 overview", toc=False,
           extra={"cells": cells})
    # 影像儲存格（有效內容補到目標大小）：每章 200 列，每列一張不同縮圖
    b.toc(1, "TBL-12 heavy: thumbnail tables", "text/tbl12h-001.xhtml")
    target = target_mb * 1_000_000
    c = 0
    n = 0
    while b.bytes_written < target:
        c += 1
        href = f"text/tbl12h-{c:03d}.xhtml"
        rows = []
        for r in range(100):
            ident = f"TBL-12h-{n:05d}"
            data = imgs.jpeg(240, 240, ident, quality=85, grain=80)
            ih = f"images/thumb/{n:05d}.jpg"
            b.add_item(ih, data, mt="image/jpeg")
            rows.append(f'<tr><td>{n}</td><td><img src="{rel(href, ih)}" width="240" height="240" alt="{ident} 240x240 JPEG"/></td>'
                        f'<td>{xesc(S.paragraph("zh-Hant", 2))}</td><td>{xesc(S.paragraph("en", 1))}</td></tr>')
            n += 1
        b.add_xhtml(href, f"TBL-12 heavy {c}",
                    f'<h1>TBL-12 heavy {c}</h1><table data-test-id="TBL-12h" data-rows="100" data-cols="4"><thead><tr><th>#</th><th>image</th><th>zh</th><th>en</th></tr></thead><tbody>'
                    + "".join(rows) + "</tbody></table>", toc=(2, f"TBL-12 heavy {c}") if c > 1 else None)
    b.case("TBL-12", "text/tbl12h-001.xhtml", f"{c} 章，每章 100 列，每列一張不同 240x240 JPEG 縮圖（共 {n} 張）",
           ("degrade", "儲存格內行內圖；4 欄 ≤ 8 欄，以格線呈現；圖片快取在記憶體壓力下釋放"), ("success", ""), title="TBL-12 heavy overview", toc=False,
           extra={"images": n, "chapters": c})
    b.finish()
    return finish_summary(b, t0), b.cases
