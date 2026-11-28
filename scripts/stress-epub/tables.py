"""表格產生器（TBL-01 ~ TBL-24）。所有表格都符合 HTML5 表格模型（合併儲存格不重疊）。"""
import random

from common import Synth, xesc
from imgs import seed_of


def _label(tid, rows, cols, rule):
    return (f'<p class="tbl-label" data-test-id="{tid}"><b>{tid}</b> expected rows={rows} cols={cols} '
            f'merge={xesc(rule)}</p>')


def td(content, tag="td", attrs=""):
    return f"<{tag}{(' ' + attrs) if attrs else ''}>{content}</{tag}>"


def cell_text(syn, r, c, lang=None):
    lang = lang or syn.rng.choice(["en", "zh-Hant", "ja", "ko"])
    t = syn.text_of_len(lang, syn.rng.randint(3, 14))
    return xesc(f"{r},{c} {t}")


def grid(syn, tid, rows, cols, *, header=True, caption=None, attrs="", cell_len=None, lang=None, label=True):
    """簡單格線。rows 含表頭列。"""
    out = []
    if label:
        out.append(_label(tid, rows, cols, "none"))
    out.append(f'<table data-test-id="{tid}" data-rows="{rows}" data-cols="{cols}" data-merge="none"{(" " + attrs) if attrs else ""}>')
    if caption:
        out.append(f"<caption>{xesc(caption)}</caption>")
    r0 = 0
    if header:
        out.append("<thead><tr>" + "".join(td(xesc(f"H{c}"), "th", 'scope="col"') for c in range(cols)) + "</tr></thead>")
        r0 = 1
    out.append("<tbody>")
    for r in range(r0, rows):
        out.append("<tr>" + "".join(td(cell_text(syn, r, c, lang)) for c in range(cols)) + "</tr>")
    out.append("</tbody></table>")
    return "\n".join(out)


def merged_grid(syn, tid, rows, cols, *, p_merge=0.35, max_cs=4, max_rs=4, allow_cs=True, allow_rs=True, attrs=""):
    """隨機合併；以佔用矩陣保證不重疊。回傳 (html, merges)。"""
    rng = syn.rng
    occ = [[False] * cols for _ in range(rows)]
    merges = []
    body = []
    for r in range(rows):
        cells = []
        for c in range(cols):
            if occ[r][c]:
                continue
            cs = rs = 1
            if rng.random() < p_merge:
                if allow_cs:
                    cs = rng.randint(1, max_cs)
                if allow_rs:
                    rs = rng.randint(1, max_rs)
            # 縮到不超出、不碰到佔用
            cs = min(cs, cols - c)
            rs = min(rs, rows - r)
            while cs > 1 and any(occ[r][c + k] for k in range(cs)):
                cs -= 1
            ok = False
            while not ok:
                ok = all(not occ[r + i][c + k] for i in range(rs) for k in range(cs))
                if not ok:
                    if rs > 1:
                        rs -= 1
                    elif cs > 1:
                        cs -= 1
                    else:
                        ok = True
            for i in range(rs):
                for k in range(cs):
                    occ[r + i][c + k] = True
            at = ""
            if cs > 1:
                at += f' colspan="{cs}"'
            if rs > 1:
                at += f' rowspan="{rs}"'
            if cs > 1 or rs > 1:
                merges.append((r, c, cs, rs))
            cells.append(td(cell_text(syn, r, c), "td", at.strip()))
        body.append("<tr>" + "".join(cells) + "</tr>")
    rule = f"{len(merges)} merged cells (colspan<= {max_cs if allow_cs else 1}, rowspan<= {max_rs if allow_rs else 1})"
    html = (_label(tid, rows, cols, rule)
            + f'\n<table data-test-id="{tid}" data-rows="{rows}" data-cols="{cols}" data-merge="{len(merges)}"{(" " + attrs) if attrs else ""}>\n<tbody>\n'
            + "\n".join(body) + "\n</tbody></table>")
    return html, merges


def nested(syn, tid, depth):
    """巢狀 depth 層（含最外層）。每層 2x2，第一格放下一層。"""
    def rec(d):
        if d == 1:
            return f'<table data-nest-level="{depth - d + 1}"><tbody><tr><td>{xesc(syn.text_of_len("en", 12))}</td><td>leaf</td></tr></tbody></table>'
        inner = rec(d - 1)
        return (f'<table data-nest-level="{depth - d + 1}"><tbody>'
                f'<tr><td>L{depth - d + 1} {xesc(syn.text_of_len("zh-Hant", 6))}</td><td>{inner}</td></tr>'
                f'<tr><td>{xesc(syn.text_of_len("ja", 8))}</td><td>{xesc(syn.text_of_len("en", 8))}</td></tr></tbody></table>')
    return _label(f"{tid}", f"2 x {depth}", 2, f"nested depth {depth}") + "\n" + rec(depth)


def thead_tbody_tfoot(syn, tid):
    cols = 6
    h = ['<tr><th rowspan="2" scope="col">Item</th><th colspan="2" scope="colgroup">Group A</th><th colspan="3" scope="colgroup">Group B</th></tr>',
         '<tr><th scope="col">a1</th><th scope="col">a2</th><th scope="col">b1</th><th scope="col">b2</th><th scope="col">b3</th></tr>']
    body = []
    for blk in range(3):
        rows = []
        for r in range(8):
            rows.append("<tr>" + "".join(td(cell_text(syn, f"{blk}.{r}", c, "en")) for c in range(cols)) + "</tr>")
        body.append("<tbody>" + "".join(rows) + "</tbody>")
    foot = '<tfoot><tr><th scope="row">Total</th>' + "".join(td(str(i * 111)) for i in range(5)) + "</tr></tfoot>"
    return (_label(tid, 2 + 24 + 1, cols, "header rowspan/colspan, 3 tbody, 1 tfoot")
            + f'\n<table data-test-id="{tid}"><thead>' + "".join(h) + "</thead>" + "".join(body) + foot + "</table>")


def colgroups(syn, tid):
    cols = 6
    cg = ('<colgroup><col style="width:5em"/><col span="2" style="width:12em;background:#eef"/>'
          '<col style="width:20%"/><col span="2"/></colgroup>')
    rows = "".join("<tr>" + "".join(td(cell_text(syn, r, c, "en")) for c in range(cols)) + "</tr>" for r in range(10))
    return (_label(tid, 10, cols, "colgroup + col span") + f'\n<table data-test-id="{tid}" style="width:100%">{cg}<tbody>{rows}</tbody></table>')


def captions(syn, tid):
    outs = []
    for side in ("top", "bottom"):
        rows = "".join("<tr>" + "".join(td(cell_text(syn, r, c, "en")) for c in range(4)) + "</tr>" for r in range(5))
        outs.append(f'<table data-test-id="{tid}" style="caption-side:{side}"><caption>{tid} caption-side:{side} {xesc(syn.text_of_len("zh-Hant", 12))}</caption><tbody>{rows}</tbody></table>')
    return _label(tid, 5, 4, "caption top/bottom") + "\n" + "\n<p> </p>\n".join(outs)


def image_cells(syn, tid, add_img):
    """add_img(ident, kind) -> (href_rel_to_chapter, w, h)。"""
    rows = []
    for r, kind in enumerate(["jpg", "png", "svg", "jpg", "png", "svg"]):
        cells = []
        for c in range(3):
            ident = f"{tid}-r{r}c{c}"
            href, w, h = add_img(ident, kind)
            cells.append(td(f'<img src="{href}" width="{w}" height="{h}" alt="{ident} {kind}"/><br/>{ident}'))
        rows.append("<tr>" + "".join(cells) + "</tr>")
    return _label(tid, 6, 3, "cells contain JPEG/PNG/SVG images") + f'\n<table data-test-id="{tid}"><tbody>' + "".join(rows) + "</tbody></table>"


def long_cell(syn, tid):
    t = syn.text_of_len("zh-Hant", 10000)
    return (_label(tid, 2, 2, "one cell with 10,000 characters")
            + f'\n<table data-test-id="{tid}"><tbody><tr><td>short</td><td>{xesc(t)}</td></tr><tr><td>1</td><td>2</td></tr></tbody></table>')


def unbreakable(syn, tid):
    url = "https://example.invalid/" + "/".join(syn.word() + str(syn.rng.randrange(100)) for _ in range(120))
    cont = "".join(syn.rng.choices("abcdefghijklmnopqrstuvwxyz", k=5000))
    rows = (f"<tr><td>URL ({len(url)} chars)</td><td>{xesc(url)}</td></tr>"
            f"<tr><td>continuous Latin (5000)</td><td>{cont}</td></tr>"
            f'<tr><td>same with word-break:break-all</td><td style="word-break:break-all">{cont}</td></tr>'
            f'<tr><td>same with overflow-wrap:anywhere</td><td style="overflow-wrap:anywhere">{xesc(url)}</td></tr>')
    return _label(tid, 4, 2, "unbreakable strings") + f'\n<table data-test-id="{tid}"><tbody>{rows}</tbody></table>'


def empty_and_uneven(syn, tid):
    rows = ['<tr><th>A</th><th>B</th><th>C</th><th>D</th></tr>',
            "<tr><td></td><td></td><td></td><td></td></tr>",
            "<tr><td>only one</td></tr>",
            "<tr><td>a</td><td></td><td>c</td></tr>",
            "<tr><td>1</td><td>2</td><td>3</td><td>4</td></tr>",
            '<tr><td colspan="2"></td><td>x</td></tr>']
    return _label(tid, 6, 4, "empty cells, rows of unequal length") + f'\n<table data-test-id="{tid}"><tbody>{"".join(rows)}</tbody></table>'


def border_styles(syn, tid):
    variants = [("collapse", "border-collapse:collapse"), ("separate", "border-collapse:separate;border-spacing:0"),
                ("separate-spacing-8", "border-collapse:separate;border-spacing:8px 4px"),
                ("collapse-thick", "border-collapse:collapse;border:4px double #333"),
                ("separate-empty-cells-hide", "border-collapse:separate;empty-cells:hide")]
    outs = []
    for name, st in variants:
        rows = "".join("<tr>" + "".join(td(cell_text(syn, r, c, "en") if not (r == 1 and c == 1) else "") for c in range(4)) + "</tr>" for r in range(4))
        outs.append(f'<p>{tid} {name}</p><table data-test-id="{tid}" style="{st}"><tbody>{rows}</tbody></table>')
    return _label(tid, 4, 4, f"{len(variants)} border styles") + "\n" + "\n".join(outs)


def col_widths(syn, tid):
    variants = [("fixed px", ["80px", "160px", "240px", "80px"]), ("percent", ["10%", "20%", "30%", "40%"]),
                ("auto", [None] * 4), ("mixed", ["5em", None, "30%", None])]
    outs = []
    for name, ws in variants:
        cg = "<colgroup>" + "".join(f'<col style="width:{w}"/>' if w else "<col/>" for w in ws) + "</colgroup>"
        rows = "".join("<tr>" + "".join(td(cell_text(syn, r, c, "en")) for c in range(4)) + "</tr>" for r in range(3))
        outs.append(f'<p>{tid} {name}</p><table data-test-id="{tid}" style="width:100%">{cg}<tbody>{rows}</tbody></table>')
    return _label(tid, 3, 4, "fixed / percent / auto widths") + "\n" + "\n".join(outs)


def layouts(syn, tid):
    outs = []
    for lay in ("fixed", "auto"):
        rows = "".join("<tr>" + "".join(td(cell_text(syn, r, c, "en") + " " + "x" * (r * 12 % 50)) for c in range(5)) + "</tr>" for r in range(6))
        outs.append(f'<p>{tid} table-layout:{lay}</p><table data-test-id="{tid}" style="table-layout:{lay};width:100%"><tbody>{rows}</tbody></table>')
    return _label(tid, 6, 5, "table-layout fixed / auto") + "\n" + "\n".join(outs)


def alignments(syn, tid):
    rows = []
    for va in ("top", "middle", "bottom", "baseline"):
        cells = []
        for ta in ("left", "center", "right", "justify"):
            cells.append(td(f"{va}/{ta} " + xesc(syn.text_of_len("en", 40)), "td", f'style="vertical-align:{va};text-align:{ta};height:6em"'))
        rows.append("<tr>" + "".join(cells) + "</tr>")
    return _label(tid, 4, 4, "vertical-align x text-align") + f'\n<table data-test-id="{tid}"><tbody>{"".join(rows)}</tbody></table>'


def long_table(syn, tid, rows=1200, cols=5):
    return grid(syn, tid, rows, cols, caption=f"{tid} spans dozens of pages ({rows} rows)", lang="zh-Hant")


def tall_cell(syn, tid):
    paras = "".join(f"<p>{xesc(syn.paragraph(syn.rng.choice(['en', 'zh-Hant', 'ja']), 6))}</p>" for _ in range(70))
    return (_label(tid, 2, 3, "one cell taller than a page")
            + f'\n<table data-test-id="{tid}"><tbody><tr><td>before</td><td>{paras}</td><td>after</td></tr><tr><td>x</td><td>y</td><td>z</td></tr></tbody></table>')


def mixed_direction(syn, tid):
    rows = [
        f'<tr><td dir="ltr">LTR {xesc(syn.text_of_len("en", 40))}</td><td dir="rtl" lang="ar">{xesc(syn.text_of_len("ar", 40))}</td>'
        f'<td dir="rtl" lang="ar">{xesc(syn.text_of_len("en", 12))} {xesc(syn.text_of_len("ar", 12))} 123</td></tr>',
        f'<tr><td style="writing-mode:vertical-rl;-epub-writing-mode:vertical-rl;height:12em">{xesc(syn.text_of_len("ja", 40))}</td>'
        f'<td style="writing-mode:vertical-lr;height:12em">{xesc(syn.text_of_len("zh-Hant", 40))}</td>'
        f'<td>{xesc(syn.text_of_len("ko", 30))}</td></tr>',
        f'<tr><td><bdi>{xesc(syn.text_of_len("ar", 10))}</bdi> / {xesc(syn.text_of_len("en", 10))}</td><td>&#8238;rlo-override&#8236;</td><td>plain</td></tr>',
    ]
    return _label(tid, 3, 3, "RTL / LTR / vertical cells") + f'\n<table data-test-id="{tid}"><tbody>{"".join(rows)}</tbody></table>'


MATH = ('<math xmlns="http://www.w3.org/1998/Math/MathML"><mrow><mi>x</mi><mo>=</mo><mfrac><mrow><mo>-</mo><mi>b</mi><mo>±</mo>'
        '<msqrt><msup><mi>b</mi><mn>2</mn></msup><mo>-</mo><mn>4</mn><mi>a</mi><mi>c</mi></msqrt></mrow><mrow><mn>2</mn><mi>a</mi></mrow></mfrac></mrow></math>')


def composite(syn, tid, add_img):
    href, w, h = add_img(f"{tid}-img", "jpg")
    c1 = f"<p>{xesc(syn.paragraph('en', 2))}</p><p>{xesc(syn.paragraph('ja', 2))}</p>"
    c2 = "<ul>" + "".join(f"<li>{xesc(syn.sentence('zh-Hant'))}</li>" for _ in range(4)) + "</ul>"
    c3 = f'<img src="{href}" width="{w}" height="{h}" alt="{tid}-img"/><p><a href="#{tid}-anchor">link to anchor</a></p>'
    c4 = f"<p>{MATH}</p>"
    rows = (f'<tr><th scope="col">paragraphs</th><th scope="col">list</th><th scope="col">image+link</th><th scope="col">MathML</th></tr>'
            f"<tr><td>{c1}</td><td>{c2}</td><td>{c3}</td><td>{c4}</td></tr>")
    return (_label(tid, 2, 4, "paragraphs, lists, images, links, MathML in cells")
            + f'\n<table data-test-id="{tid}"><tbody>{rows}</tbody></table>\n<p id="{tid}-anchor">anchor {tid}</p>')


def many_tables(syn, tid, n=1000):
    out = [_label(tid, "3 per table", 4, f"{n} independent tables in one XHTML")]
    for i in range(n):
        rows = "".join("<tr>" + "".join(td(xesc(f"{i}:{r},{c} {syn.word()}")) for c in range(4)) + "</tr>" for r in range(3))
        out.append(f'<table data-test-id="{tid}" data-index="{i}"><tbody>{rows}</tbody></table>')
    return "\n".join(out)


def big_grid(syn, tid, rows, cols, *, merged_rate=0.0):
    """大量儲存格。直接串流組字串（單一文件 < 32 MiB）。"""
    out = [_label(tid, rows, cols, "none")]
    out.append(f'<table data-test-id="{tid}" data-rows="{rows}" data-cols="{cols}" data-merge="none"><thead><tr>'
               + "".join(td(f"H{c}", "th", 'scope="col"') for c in range(cols)) + "</tr></thead><tbody>")
    rng = syn.rng
    langs = ["en", "zh-Hant", "ja", "ko"]
    for r in range(1, rows):
        out.append("<tr>" + "".join(
            td(xesc(f"{r},{c} " + syn.text_of_len(langs[(r + c) % 4], rng.randint(3, 12)))) for c in range(cols)) + "</tr>")
    out.append("</tbody></table>")
    return "\n".join(out)
