"""malformed/*.epub（ERR-01 ~ ERR-20）：每份只引入一種異常，其餘內容完全合法。"""
import os
import random
import time
import zipfile

import imgs
from common import Book, Synth, add_stylesheet, finish_summary, rel, xesc

REJECT = "reject"


def _std(path, title, *, skip_mimetype=False, pic=True, pic_data=None, pic_mt="image/jpeg", ch1_extra="", ch2=None,
         ch2_raw=None, ch2_method=None, css_text=None, extra_css=(), toc_ghost=False, with_ncx=True):
    """標準小書：三章、一張圖、一份 CSS。回傳尚未 finish 的 Book。"""
    b = Book(path, title, "malformed:" + os.path.basename(path), skip_mimetype=skip_mimetype, epub2_ncx=with_ncx)
    add_stylesheet(b)
    S = Synth("malformed", os.path.basename(path))
    if pic:
        data = pic_data if pic_data is not None else imgs.jpeg(480, 320, "ERR-pic", quality=80, grain=20)
        b.add_item("images/pic.jpg", data, mt=pic_mt)
    for i in (1, 2, 3):
        href = f"text/ch{i}.xhtml"
        body = f"<h1>Chapter {i}</h1>" + "".join(f"<p>{xesc(S.paragraph(['en', 'zh-Hant', 'ja'][i - 1], 3))}</p>" for _ in range(6))
        if i == 1:
            if pic:
                body += f'<p><img src="{rel(href, "images/pic.jpg")}" alt="ERR pic 480x320" width="480" height="320"/></p>'
            body += ch1_extra
        if i == 2 and ch2 is not None:
            body = ch2
        kw = {}
        if i == 1:
            kw["head_extra"] = ""
        if i == 2 and ch2_raw is not None:
            b.add_xhtml(href, f"Chapter {i}", "", toc=(1, f"Chapter {i}"), raw=ch2_raw, method=ch2_method)
        else:
            b.add_xhtml(href, f"Chapter {i}", body, toc=(1, f"Chapter {i}"), **kw)
    if toc_ghost:
        b.toc(1, "Ghost chapter", "text/ghost.xhtml")
    return b


def _fin(b, err, name, spec, rich, layout, xhtml="text/ch1.xhtml", notes=""):
    b.case(err, xhtml, spec, rich, layout, title=f"{err}", toc=False, notes=notes)
    b.finish()
    return b


def build_malformed(outdir, only=None):
    d = os.path.join(outdir, "malformed")
    os.makedirs(d, exist_ok=True)
    results = []
    allcases = []

    def run(err, slug, fn):
        if only and err not in only and "malformed" not in only:
            return
        t0 = time.time()
        path = os.path.join(d, f"{err}-{slug}.epub")
        b = fn(path)
        allcases.extend(b.cases)
        summary = finish_summary(b, t0)
        summary["file"] = f"malformed/{err}-{slug}.epub"
        results.append(summary)

    def e01(p):
        b = _std(p, "ERR-01 missing image", pic=False,
                 ch1_extra='<p><img src="../images/missing.jpg" alt="ERR-01 missing image 480x320" width="480" height="320"/></p>')
        return _fin(b, "ERR-01", "missing-image", "第 1 章 <img> 指向 zip 內不存在、manifest 也沒有的 images/missing.jpg",
                    ("degrade", "略過該圖或顯示替代文字；匯入成功，其他文字完整"), ("degrade", "WebView 顯示破圖；匯入成功"))

    def e02(p):
        good = imgs.jpeg(480, 320, "ERR-02", quality=80, grain=20)
        r = random.Random(2)
        bad = good[:300] + r.randbytes(len(good) // 2) + good[300 + len(good) // 2:]
        b = _std(p, "ERR-02 corrupt image", pic_data=bad)
        return _fin(b, "ERR-02", "corrupt-image", "images/pic.jpg 檔頭完整（前 300 bytes）但其後內容被隨機位元組取代",
                    ("degrade", "解碼失敗 → 佔位圖；不閃退"), ("degrade", "WebView 顯示破圖"))

    def e03(p):
        b = _std(p, "ERR-03 wrong media type", pic_mt="image/png")
        return _fin(b, "ERR-03", "wrong-mime", "images/pic.jpg 實為 JPEG，但 manifest 宣告 image/png",
                    ("success", "依內容探測解碼，或佔位圖；不閃退"), ("success", "WebView 依內容探測顯示"))

    def e04(p):
        raw = ('<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE html>\n<html xmlns="http://www.w3.org/1999/xhtml" lang="en" xml:lang="en">\n'
               '<head><meta charset="utf-8"/><title>Chapter 2</title></head>\n<body>\n<h1>Chapter 2</h1>\n<p>This paragraph is never closed.\n'
               '<div><p>Nested paragraph also unclosed. <b>Bold unclosed\n<p>Last paragraph.</p>\n</body>\n</html>\n').encode()
        b = _std(p, "ERR-04 unclosed tags", ch2_raw=raw)
        return _fin(b, "ERR-04", "unclosed-tags", "第 2 章 XHTML 有多處標籤未閉合（p、div、b）",
                    ("success", "寬鬆 HTML 掃描器仍抽出全部文字；匯入成功"), ("degrade", "XML 解析錯誤：WebView 可能顯示錯誤頁或容錯顯示；匯入不得失敗"), xhtml="text/ch2.xhtml")

    def e05b(p):
        b = Book(p, "ERR-05 invalid CSS", "malformed:ERR-05")
        add_stylesheet(b)
        bad = ("body { color: ; margin: 1em 2em 3em 4em 5em; }\n@@bad {{{ p { color: red\n"
               "h1 { font-size: 12px; } } }\np::before { content: \"unterminated; }\n.x { background: url(; }\n")
        b.add_item("css/bad.css", bad.encode(), mt="text/css")
        S = Synth("malformed", "e05")
        for i in (1, 2, 3):
            href = f"text/ch{i}.xhtml"
            b.add_xhtml(href, f"Chapter {i}", f"<h1>Chapter {i}</h1>" + "".join(f"<p>{xesc(S.paragraph('en', 3))}</p>" for _ in range(6)),
                        css=("css/main.css", "css/bad.css") if i == 1 else ("css/main.css",), toc=(1, f"Chapter {i}"))
        return _fin(b, "ERR-05", "invalid-css", "第 1 章引用的 css/bad.css 語法錯誤（空值、未閉合大括號、未終止字串、url(）",
                    ("success", "忽略壞規則；文字完整；匯入成功"), ("success", "WebView 容錯解析"))

    def e06(p):
        b = _std(p, "ERR-06 invalid XML")
        b.opf_hook = lambda opf: opf.replace("</metadata>", "<dc:rights>Fish & Chips <b></dc:rights>\n</metadata>")
        return _fin(b, "ERR-06", "invalid-xml-opf", "content.opf 不是 well-formed XML（<dc:rights> 內有裸 & 與未閉合標籤）",
                    (REJECT, "OPF 解析失敗 → 受控拒絕（訊息說明 OPF 無效）；書庫不變"), (REJECT, "同左"), xhtml="")

    def e07(p):
        b = _std(p, "ERR-07 manifest resource missing")
        b.items.append(dict(id="ghost", href="text/ghost.xhtml", mt="application/xhtml+xml", props=[], fallback=None))
        return _fin(b, "ERR-07", "manifest-missing", "manifest 列出 text/ghost.xhtml，但 zip 內沒有這個檔案（不在 spine）",
                    ("success", "略過缺漏資源；匯入成功（或受控拒絕並說明）"), ("success", "同左"), xhtml="")

    def e08(p):
        b = _std(p, "ERR-08 spine to missing")
        b.spine.insert(1, ("no-such-id", True))
        return _fin(b, "ERR-08", "spine-missing", "spine 的 itemref idref 指向 manifest 不存在的 id",
                    ("success", "略過該 itemref；其餘 3 章可讀"), ("success", "同左"), xhtml="")

    def e09(p):
        b = _std(p, "ERR-09 TOC to missing", toc_ghost=True)
        return _fin(b, "ERR-09", "toc-missing", "nav 與 NCX 都有一項指向不存在的 text/ghost.xhtml",
                    ("success", "斷鏈的目錄項略過（§C5）；3 章仍可讀"), ("success", "同左"), xhtml="")

    def e10(p):
        ch2 = '<h1 id="dup">Chapter 2</h1><p id="dup">First paragraph.</p><p id="dup">Second paragraph.</p><p>Tail.</p>'
        b = _std(p, "ERR-10 duplicate ids", ch2=ch2)
        return _fin(b, "ERR-10", "duplicate-id", "第 2 章三個元素共用 id=\"dup\"",
                    ("success", "錨點跳轉取第一個；不閃退"), ("success", "WebView 取第一個"), xhtml="text/ch2.xhtml")

    def e11(p):
        b = Book(p, "ERR-11 circular resource", "malformed:ERR-11")
        add_stylesheet(b)
        b.add_item("css/a.css", b'@import url("b.css");\nh1 { color: #036; }\n', mt="text/css")
        b.add_item("css/b.css", b'@import url("a.css");\np { color: #333; }\n', mt="text/css")
        S = Synth("malformed", "e11")
        for i in (1, 2, 3):
            href = f"text/ch{i}.xhtml"
            b.add_xhtml(href, f"Chapter {i}", f"<h1>Chapter {i}</h1>" + "".join(f"<p>{xesc(S.paragraph('en', 3))}</p>" for _ in range(6)),
                        css=("css/main.css", "css/a.css") if i == 1 else ("css/main.css",), toc=(1, f"Chapter {i}"))
        return _fin(b, "ERR-11", "circular-css", "css/a.css 與 css/b.css 互相 @import（循環）",
                    ("success", "@import 深度上限 4 → 截斷；不無限迴圈"), ("success", "WebView 自行處理循環"))

    def e12(p):
        b = _std(p, "ERR-12 empty chapter", ch2="")
        return _fin(b, "ERR-12", "empty-chapter", "第 2 章 <body> 完全空白",
                    ("success", "空章略過或保留為空章；其餘章節正常；不計為失敗"), ("success", "空白頁"), xhtml="text/ch2.xhtml")

    def e13(p):
        b = Book(p, "ERR-13 empty epub", "malformed:ERR-13", epub2_ncx=False)
        b.spine_toc = False
        b.case("ERR-13", "", "有效的 container.xml 與 OPF（metadata 完整），但 manifest 與 spine 皆為空，沒有任何內容檔", (REJECT, "沒有可讀章節 → 受控拒絕，訊息清楚"), (REJECT, "同左"), title="ERR-13", toc=False)
        b.finish(write_nav=False)
        return b

    def e14(p):
        b = _std(p, "ERR-14 corrupt zip")
        b.finish()
        sz = os.path.getsize(p)
        with open(p, "r+b") as f:
            f.truncate(int(sz * 0.6))  # 截斷：中央目錄與 EOCD 遺失
        b.cases.append({"id": "ERR-14", "variant": "", "file": os.path.basename(p), "xhtml": "", "toc_title": None,
                        "spec": "合法 EPUB 被截斷到 60%：local file header 與部分資料存在，中央目錄與 EOCD 遺失",
                        "expected": {"rich": {"result": REJECT, "detail": "封存檔無法開啟 → 受控拒絕，說明檔案損毀"},
                                     "layout": {"result": REJECT, "detail": "同左"}}, "defect_risk": False, "notes": ""})
        return b

    def e15(p):
        b = _std(p, "ERR-15 unsupported compression", ch2_raw=(b"<?xml version=\"1.0\"?>\n<html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>Chapter 2</title></head><body><h1>Chapter 2</h1><p>"
                                                       + b"bzip2 compressed entry. " * 200 + b"</p></body></html>\n"), ch2_method=zipfile.ZIP_BZIP2)
        return _fin(b, "ERR-15", "unsupported-compression", "text/ch2.xhtml 以 bzip2（method 12）壓縮；S6 只接受 STORED 與 DEFLATE",
                    (REJECT, "受控拒絕：不支援的壓縮方式（訊息指出 entry 名稱與方法）"), (REJECT, "同左"), xhtml="text/ch2.xhtml")

    def e16(p):
        b = _std(p, "ERR-16 missing mimetype", skip_mimetype=True)
        return _fin(b, "ERR-16", "missing-mimetype", "zip 內沒有 mimetype entry",
                    ("success_or_reject", "依 S6 規則：寬鬆接受，或受控拒絕並說明；不得閃退"), ("success_or_reject", "同左"), xhtml="")

    def e17(p):
        txt = "第二章：日本語のテキスト。これはShift_JISでエンコードされています。" * 20
        raw = ('<?xml version="1.0" encoding="UTF-8"?>\n<!DOCTYPE html>\n<html xmlns="http://www.w3.org/1999/xhtml" lang="ja" xml:lang="ja">\n'
               '<head><meta charset="utf-8"/><title>Chapter 2</title></head>\n<body><h1>Chapter 2</h1><p>').encode() + txt.encode("cp932") + b"</p></body></html>\n"
        b = _std(p, "ERR-17 wrong encoding", ch2_raw=raw)
        return _fin(b, "ERR-17", "wrong-encoding", "第 2 章宣告 UTF-8，實際位元組為 Shift_JIS（cp932）",
                    ("success", "非法位元組以 U+FFFD 取代或偵測編碼；匯入成功，其餘章節完整"), ("degrade", "WebView 可能亂碼或 XML 錯誤"), xhtml="text/ch2.xhtml")

    def e18(p):
        ch2 = ('<h1>Chapter 2</h1><table data-test-id="ERR-18"><tbody>'
               '<tr><td colspan="0">colspan 0</td><td colspan="abc">colspan abc</td><td colspan="-3">colspan -3</td></tr>'
               '<tr><td rowspan="0">rowspan 0</td><td rowspan="-2">rowspan -2</td><td colspan="99999">colspan 99999</td></tr>'
               '<tr><td rowspan="100000">rowspan 100000</td><td colspan="2" rowspan="2">overlap A</td><td>x</td></tr>'
               '<tr><td colspan="3">overlap B</td></tr></tbody></table><p>after table</p>')
        b = _std(p, "ERR-18 invalid span", ch2=ch2)
        return _fin(b, "ERR-18", "invalid-span", "表格含 colspan=0/abc/-3/99999、rowspan=0/-2/100000，以及互相重疊的合併儲存格",
                    ("success", "span 夾在合理範圍（colspan ≤ 欄數）；不得配置巨量格線；文字完整"), ("success", "WebView 依 HTML 規則夾限（colspan ≤ 1000、rowspan ≤ 65534）"),
                    xhtml="text/ch2.xhtml")

    def e19(p):
        b = Book(p, "ERR-19 missing font", "malformed:ERR-19")
        add_stylesheet(b)
        b.add_item("css/font.css", b'@font-face { font-family: "StressFont"; src: url("../fonts/missing.woff2") format("woff2"); }\nbody { font-family: "StressFont", serif; }\n', mt="text/css")
        S = Synth("malformed", "e19")
        for i in (1, 2, 3):
            href = f"text/ch{i}.xhtml"
            b.add_xhtml(href, f"Chapter {i}", f"<h1>Chapter {i}</h1>" + "".join(f"<p>{xesc(S.paragraph('en', 3))}</p>" for _ in range(6)),
                        css=("css/main.css", "css/font.css"), toc=(1, f"Chapter {i}"))
        return _fin(b, "ERR-19", "missing-font", "@font-face 指向 fonts/missing.woff2（不存在）",
                    ("success", "改用系統字型；匯入成功"), ("success", "WebView 改用 fallback 字型"))

    def e20(p):
        b = _std(p, "ERR-20 external resources", pic=False,
                 ch1_extra='<p><img src="http://unreachable.invalid/ext.jpg" alt="ERR-20 external image" width="480" height="320"/></p>')
        b.items.append(dict(id="ext1", href="http://unreachable.invalid/ext.jpg", mt="image/jpeg", props=["remote-resources"], fallback=None))
        b.items[-1]["href"] = "http://unreachable.invalid/ext.jpg"
        # q() 會對 URL 做百分比編碼；外部 URL 在 manifest 中原樣輸出
        return _fin(b, "ERR-20", "external-resource", "<img> 指向無法連線的 http://unreachable.invalid/ext.jpg（manifest 以 remote-resources 宣告）",
                    ("success", "不連網（離線匯入）；該圖顯示替代文字或佔位；匯入成功"), ("degrade", "WebView 若允許網路會嘗試連線；EPUB 版面應封鎖外部請求"))

    for err, slug, fn in [("ERR-01", "missing-image", e01), ("ERR-02", "corrupt-image", e02), ("ERR-03", "wrong-mime", e03),
                          ("ERR-04", "unclosed-tags", e04), ("ERR-05", "invalid-css", e05b), ("ERR-06", "invalid-xml-opf", e06),
                          ("ERR-07", "manifest-missing", e07), ("ERR-08", "spine-missing", e08), ("ERR-09", "toc-missing", e09),
                          ("ERR-10", "duplicate-id", e10), ("ERR-11", "circular-css", e11), ("ERR-12", "empty-chapter", e12),
                          ("ERR-13", "empty-epub", e13), ("ERR-14", "corrupt-zip", e14), ("ERR-15", "unsupported-compression", e15),
                          ("ERR-16", "missing-mimetype", e16), ("ERR-17", "wrong-encoding", e17), ("ERR-18", "invalid-span", e18),
                          ("ERR-19", "missing-font", e19), ("ERR-20", "external-resource", e20)]:
        run(err, slug, fn)
    return results, allcases
