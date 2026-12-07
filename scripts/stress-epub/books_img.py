"""圖片類書：image-webtoon、image-heavy、image-resolution。"""
import os
import random
import time

import imgs
from common import Book, STYLE_MAIN, Synth, add_stylesheet, finish_summary, rel, xesc, q
from imgs import seed_of

MIB = 1024 * 1024
OK = ("success", "")


def new_book(outdir, name, title, seed, **kw):
    path = os.path.join(outdir, name)
    b = Book(path, title, seed, **kw)
    add_stylesheet(b)
    return b


def add_cover(b, label):
    data = imgs.jpeg(600, 900, f"COVER {label}", quality=80, grain=10)
    b.add_item("images/cover.jpg", data, mt="image/jpeg", id="cover-img", props=["cover-image"])
    b.cover_id = "cover-img"


def img_el(chapter_href, img_href, alt, w=None, h=None, cls=None, extra=""):
    a = f'src="{rel(chapter_href, img_href)}" alt="{xesc(alt)}"'
    if w:
        a += f' width="{w}"'
    if h:
        a += f' height="{h}"'
    if cls:
        a += f' class="{cls}"'
    return f"<img {a}{(' ' + extra) if extra else ''}/>"


def chapter_with_images(b, href, title, intro, entries, *, toc=None, props=()):
    """entries: list of (img_href, alt, w, h, cls)。圖片資源已先寫入。"""
    body = [f"<h1>{xesc(title)}</h1>"]
    if intro:
        body.append(f"<p>{xesc(intro)}</p>")
    for ih, alt, w, h, cls in entries:
        body.append(f'<div class="p">{img_el(href, ih, alt, w, h, cls)}</div>')
    return b.add_xhtml(href, title, "\n".join(body), toc=toc, props=props)


# ------------------------------------------------------------------ image-webtoon
def build_webtoon(outdir, target_mb=500, name="image-webtoon.epub"):
    t0 = time.time()
    b = new_book(outdir, name, "Stress: Webtoon Long Images", "webtoon")
    add_cover(b, "webtoon")
    css_extra = ".wt { margin:0; padding:0; } .wt img { display:block; width:100%; height:auto; margin:0; }\n.wide img { width:auto; max-width:none; }\n"
    b.add_item("css/webtoon.css", css_extra.encode(), mt="text/css")
    tall_specs = [
        ("a", 1080, 30000, 60, 82, "JPEG"), ("b", 1080, 30000, 40, 80, "JPEG"), ("c", 1080, 30000, 70, 85, "JPEG"),
    ]
    items = []
    # IMG-03：1080x30000
    for tag, w, h, g, qual, fmt in tall_specs:
        items.append(("IMG-03", f"{w}x{h}-{tag}", w, h, g, qual, fmt, "portrait"))
    for tag, g, qual in (("a", 40, 80), ("b", 55, 82)):
        items.append(("IMG-03", f"1440x60000-{tag}", 1440, 60000, g, qual, "JPEG", "portrait"))
    for tag, g, qual in (("a", 60, 82), ("b", 40, 80), ("c", 70, 85)):
        items.append(("IMG-04", f"30000x1080-{tag}", 30000, 1080, g, qual, "JPEG", "landscape"))

    for cid, var, w, h, g, qual, fmt, ori in items:
        ident = f"{cid}-{var}"
        ih = f"images/{ident}.jpg"
        data = imgs.jpeg(w, h, ident, quality=qual, grain=g)
        b.add_item(ih, data, mt="image/jpeg")
        href = f"text/{ident.lower()}.xhtml"
        px = w * h
        cls = "wide" if w > h else "wt"
        body = (f'<h1>{ident}</h1><p>{w}x{h} {fmt} {ori}, {px / 1e6:.1f} MP, {len(data) / MIB:.1f} MiB. '
                f'Each 1000 px is marked on the left edge.</p>'
                f'<div class="{cls}">{img_el(href, ih, f"{ident} {w}x{h} {fmt} {ori}", w, h)}</div>')
        b.add_xhtml(href, ident, body, css=("css/main.css", "css/webtoon.css"))
        if px > 60_000_000:
            rich = ("degrade", f"{px / 1e6:.1f} MP 超過 6,000 萬像素上限 → 預期顯示佔位圖；條漫完全無法閱讀，視為缺陷（應依顯示寬度解碼並分塊）")
            risk = True
        else:
            long_side = max(w, h)
            shown = round(min(w, h) * 2048 / long_side)
            rich = ("degrade", f"{px / 1e6:.1f} MP 在 6,000 萬內，但長邊縮到 2,048 → 短邊只剩約 {shown} px，看不清楚；應依顯示寬度解碼並分塊（缺陷風險）")
            risk = True
        b.case(cid, href, f"{w}x{h} JPEG q{qual} grain{g}, {len(data)} bytes ({len(data) / MIB:.1f} MiB < 32 MiB)", rich,
               ("success", "WebView 顯示；須確認記憶體與捲動流暢（長圖解碼）"), title=f"{cid} {w}x{h} ({var.rsplit('-', 1)[-1]})",
               variant=var, defect_risk=risk, extra={"image": ih, "width": w, "height": h, "bytes": len(data)})

    # IMG-03：超過 32 MiB 的位元組上限（與像素上限分開判斷）
    ident = "IMG-03-1080x30000-oversize"
    data = imgs.jpeg(1080, 30000, ident, quality=95, grain=220)
    ih = f"images/{ident}.jpg"
    b.add_item(ih, data, mt="image/jpeg")
    href = f"text/{ident.lower()}.xhtml"
    b.add_xhtml(href, ident, f'<h1>{ident}</h1><p>1080x30000 JPEG {len(data) / MIB:.1f} MiB</p><div class="wt">{img_el(href, ih, ident, 1080, 30000)}</div>',
                css=("css/main.css", "css/webtoon.css"))
    over = len(data) > 32 * MIB
    b.case("IMG-03", href, f"1080x30000 JPEG, {len(data)} bytes ({len(data) / MIB:.1f} MiB, {'超過' if over else '未超過'} 32 MiB 位元組上限)",
           ("degrade", "檔案位元組" + ("超過 32 MiB → 佔位圖（與像素上限無關）" if over else "未超過 32 MiB；同 1080x30000 的長邊縮放問題")),
           ("success", "WebView 顯示"), title="IMG-03 1080x30000 (>32 MiB bytes)", variant="1080x30000-oversize",
           extra={"image": ih, "bytes": len(data)})

    # IMG-03：PNG 長圖（無損，無顆粒）
    ident = "IMG-03-1080x30000-png"
    data = imgs.png(1080, 30000, ident, grain=0, compress_level=3)
    ih = f"images/{ident}.png"
    b.add_item(ih, data, mt="image/png")
    href = f"text/{ident.lower()}.xhtml"
    b.add_xhtml(href, ident, f'<h1>{ident}</h1><p>1080x30000 PNG {len(data) / MIB:.1f} MiB</p><div class="wt">{img_el(href, ih, ident, 1080, 30000)}</div>',
                css=("css/main.css", "css/webtoon.css"))
    b.case("IMG-03", href, f"1080x30000 PNG RGB, {len(data)} bytes", ("degrade", "3,240 萬像素；長邊縮到 2,048 → 寬約 74 px（缺陷風險）"),
           ("success", "WebView 顯示"), title="IMG-03 1080x30000 (PNG)", variant="1080x30000-png", defect_risk=True,
           extra={"image": ih, "bytes": len(data)})

    # 一般條漫切片：每集 30 張 1080x1600，直到接近目標大小
    b.toc(1, "Episodes (regular webtoon slices)", "text/ep001.xhtml")
    target = target_mb * 1_000_000
    ep = 0
    slices_total = 0
    first_ep = None
    while b.bytes_written < target:
        ep += 1
        entries = []
        for s in range(30):
            ident = f"IMG-03-ep{ep:03d}-s{s:02d}"
            data = imgs.jpeg(1080, 1600, ident, quality=82, grain=90, extra=f"slice {s + 1}/30")
            ih = f"images/ep{ep:03d}/s{s:02d}.jpg"
            b.add_item(ih, data, mt="image/jpeg")
            entries.append((ih, f"{ident} 1080x1600 JPEG portrait", 1080, 1600, None))
            slices_total += 1
        href = f"text/ep{ep:03d}.xhtml"
        body = [f"<h1>Episode {ep}</h1>", '<div class="wt">']
        for ih, alt, w, h, _ in entries:
            body.append(img_el(href, ih, alt, w, h))
        body.append("</div>")
        b.add_xhtml(href, f"Episode {ep}", "\n".join(body), css=("css/main.css", "css/webtoon.css"),
                    toc=(2, f"Episode {ep:03d}") if ep > 1 else None)
        first_ep = first_ep or href
    b.case("IMG-03", "text/ep001.xhtml", f"{ep} episodes x 30 slices of 1080x1600 JPEG (連續無縫排列的條漫切片)；共 {slices_total} 張",
           ("success", "每張 1.7 MP，縮到長邊 2,048 後清楚；連續 30 張翻頁/捲動不應 OOM，圖片快取釋放"),
           ("success", "WebView 連續捲動；30 張連續無縫"), title="IMG-03 slices overview", variant="slices", toc=False,
           extra={"episodes": ep, "slices": slices_total})
    b.finish()
    return finish_summary(b, t0), b.cases


# ------------------------------------------------------------------ image-heavy
def build_heavy(outdir, target_mb=1024, name="image-heavy.epub", scale=1.0):
    t0 = time.time()
    b = new_book(outdir, name, "Stress: Image Heavy", "heavy")
    add_cover(b, "heavy")
    target = int(target_mb * MIB)
    small_n = max(1, int(10000 * scale))
    img01_min = max(1, int(2000 * scale))

    # IMG-09 / A6：同一圖被引用 1,000 次（一章）與 10,000 次（十章）
    shared = imgs.jpeg(800, 1200, "IMG-09-shared", quality=85, grain=30)
    b.add_item("images/shared.jpg", shared, mt="image/jpeg", id="shared")
    href = "text/img09.xhtml"
    refs = "\n".join(f'<p>{img_el(href, "images/shared.jpg", "IMG-09 shared 800x1200 JPEG portrait #%d" % i, 800, 1200, "smallimg")}</p>' for i in range(1000))
    b.add_xhtml(href, "IMG-09", f"<h1>IMG-09 same image x1000</h1>{refs}")
    b.case("IMG-09", href, f"同一個 JPEG 資源（{len(shared)} bytes）被引用 1,000 次", ("success", "只存一份 blob；快取命中；記憶體不隨引用次數線性成長"),
           ("success", "WebView 同一資源 1,000 次引用"), title="IMG-09 same image x1000", extra={"refs": 1000})
    b.toc(1, "A6 same image x10,000", "text/a6-01.xhtml")
    for i in range(10):
        href = f"text/a6-{i + 1:02d}.xhtml"
        refs = "\n".join(f'<span>{img_el(href, "images/shared.jpg", "A6 shared ref", 80, 120)}</span>' for _ in range(1000))
        b.add_xhtml(href, f"A6 refs {i + 1}", f"<h1>A6 same image, refs {i * 1000 + 1}-{i * 1000 + 1000}</h1>{refs}",
                    toc=(2, f"A6 refs {i + 1}") if i else None)
    b.case("A6", "text/a6-01.xhtml", "同一張圖被 10,000 處引用（10 章 x 1,000）", ("success", "只存一份 blob；記憶體不線性成長"),
           ("success", ""), title="A6 overview", toc=False)

    # IMG-10：單一 XHTML 500 張不同圖
    href = "text/img10.xhtml"
    ents = []
    for i in range(500):
        ident = f"IMG-10-{i:03d}"
        data = imgs.jpeg(480, 360, ident, quality=80, grain=30)
        ih = f"images/img10/{i:03d}.jpg"
        b.add_item(ih, data, mt="image/jpeg")
        ents.append((ih, f"{ident} 480x360 JPEG landscape", 480, 360, "smallimg"))
    chapter_with_images(b, href, "IMG-10 500 images in one XHTML", "", ents, toc=(1, "IMG-10 500 images in one XHTML"))
    b.case("IMG-10", href, "單一 XHTML 內 500 張不同 JPEG（480x360）", ("success", "500 張 U+FFFC 區塊；圖片懶解碼，翻頁不 OOM"),
           ("success", ""), title="IMG-10", toc=False, extra={"images": 500})

    # A7：純圖片章（每章 50 張全頁，非 fixed-layout）
    b.toc(1, "A7 image-only chapters", "text/a7-01.xhtml")
    for c in range(6):
        href = f"text/a7-{c + 1:02d}.xhtml"
        ents = []
        for i in range(50):
            ident = f"A7-c{c + 1}-p{i + 1:02d}"
            data = imgs.jpeg(1000, 1500, ident, quality=82, grain=60)
            ih = f"images/a7/c{c + 1}-{i + 1:02d}.jpg"
            b.add_item(ih, data, mt="image/jpeg")
            ents.append((ih, f"{ident} 1000x1500 JPEG portrait", 1000, 1500, None))
        chapter_with_images(b, href, f"A7 chapter {c + 1}", "", ents, toc=(2, f"A7 chapter {c + 1}") if c else None)
    b.case("A7", "text/a7-01.xhtml", "6 章 x 50 張全頁圖（1000x1500），reflowable（非 fixed-layout）", ("success", "翻頁穿過 300 張圖片不 OOM"),
           ("success", "WebView 連續"), title="A7 overview", toc=False, extra={"chapters": 6, "images": 300})

    # A2：每章一張 3–4 MB 高解析 JPEG
    b.toc(1, "A2 one hi-res image per chapter", "text/a2-01.xhtml")
    for c in range(20):
        ident = f"A2-c{c + 1:02d}"
        data = imgs.jpeg(3000, 4500, ident, quality=88, grain=70)
        ih = f"images/a2/{c + 1:02d}.jpg"
        b.add_item(ih, data, mt="image/jpeg")
        href = f"text/a2-{c + 1:02d}.xhtml"
        chapter_with_images(b, href, f"A2 chapter {c + 1}", f"{ident} 3000x4500 JPEG {len(data) / MIB:.1f} MiB",
                            [(ih, f"{ident} 3000x4500 JPEG portrait", 3000, 4500, None)], toc=(2, f"A2 chapter {c + 1}") if c else None)
    b.case("A2", "text/a2-01.xhtml", "20 章，每章 1 張 3000x4500 JPEG（約 3–4 MB）", ("success", "縮到長邊 2,048；1,350 萬像素 < 6,000 萬"),
           ("success", ""), title="A2 overview", toc=False, extra={"chapters": 20})

    # PERF-01 / A1：10,000 張小圖（約 15–25 KB），每章 100 張
    b.toc(1, "PERF-01 10,000 small images", "text/perf01-001.xhtml")
    n_chapters = (small_n + 99) // 100
    count = 0
    for c in range(n_chapters):
        ents = []
        for i in range(100):
            if count >= small_n:
                break
            ident = f"PERF-01-{count:05d}"
            fmt = "png" if count % 5 == 0 else "jpg"
            if fmt == "png":
                data = imgs.png(256, 192, ident, grain=0, compress_level=6)
            else:
                data = imgs.jpeg(400, 300, ident, quality=72, grain=14)
            ih = f"images/small/{count:05d}.{fmt}"
            b.add_item(ih, data, mt="image/png" if fmt == "png" else "image/jpeg")
            ents.append((ih, f"{ident} {'256x192' if fmt == 'png' else '400x300'} {fmt.upper()}", None, None, "smallimg"))
            count += 1
        href = f"text/perf01-{c + 1:03d}.xhtml"
        chapter_with_images(b, href, f"PERF-01 chapter {c + 1}", "", ents, toc=(2, f"PERF-01 chapter {c + 1}") if c else None)
    b.case("PERF-01", "text/perf01-001.xhtml", f"{count} 張不同的小圖（15–25 KB，JPEG/PNG），{n_chapters} 章 x 100", ("success", "entry 數 > 10,000；中央目錄 < 8 MiB"),
           ("success", ""), title="PERF-01 overview", toc=False, extra={"images": count, "chapters": n_chapters})

    # IMG-01：2,000+ 張不同圖，直到達到目標大小
    b.toc(1, "IMG-01 distinct images", "text/img01-001.xhtml")
    count = 0
    c = 0
    while count < img01_min or b.bytes_written < target - 3 * MIB:
        c += 1
        ents = []
        for i in range(40):
            ident = f"IMG-01-{count:05d}"
            data = imgs.jpeg(700, 1000, ident, quality=82, grain=90)
            ih = f"images/img01/{count:05d}.jpg"
            b.add_item(ih, data, mt="image/jpeg")
            ents.append((ih, f"{ident} 700x1000 JPEG portrait", 700, 1000, None))
            count += 1
        href = f"text/img01-{c:03d}.xhtml"
        chapter_with_images(b, href, f"IMG-01 chapter {c}", "", ents, toc=(2, f"IMG-01 chapter {c}") if c > 1 else None)
    b.case("IMG-01", "text/img01-001.xhtml", f"{count} 張內容不同的 700x1000 JPEG，{c} 章 x 40", ("success", "圖片快取在記憶體壓力下釋放；翻頁不 OOM"),
           ("success", ""), title="IMG-01 overview", toc=False, extra={"images": count, "chapters": c})
    b.finish()
    return finish_summary(b, t0), b.cases


# ------------------------------------------------------------------ image-resolution
def build_resolution(outdir, target_mb=200, name="image-resolution.epub"):
    t0 = time.time()
    b = new_book(outdir, name, "Stress: Image Resolution & Formats", "resolution")
    add_cover(b, "resolution")
    S = Synth("resolution")

    def page(cid, var, title, imgs_list, spec, rich, layout, *, defect=False, notes="", props=(), extra_body="", img_attrs=None, extra=None):
        href = f"text/{cid.lower()}-{var}.xhtml"
        body = [f"<h1>{xesc(title)}</h1>", f"<p>{xesc(spec)}</p>", extra_body]
        for ih, alt, w, h in imgs_list:
            body.append(f"<figure>{img_el(href, ih, alt, w, h)}<figcaption>{xesc(alt)}</figcaption></figure>")
        b.add_xhtml(href, title, "\n".join(body), props=props)
        b.case(cid, href, spec, rich, layout, title=title, variant=var, defect_risk=defect, notes=notes, extra=extra)
        return href

    def put(ih, data, mt=None, **kw):
        b.add_item(ih, data, mt=mt, **kw)
        return ih

    # ---- IMG-02 4K / 8K / 16K
    for tag, w, h, g, qual in (("4k", 3840, 2160, 40, 85), ("8k", 7680, 4320, 60, 85), ("16k", 15360, 8640, 30, 80),
                               ("16k-portrait", 8640, 15360, 30, 80)):
        ident = f"IMG-02-{tag}"
        data = imgs.jpeg(w, h, ident, quality=qual, grain=g)
        ih = put(f"images/{ident}.jpg", data, "image/jpeg")
        px = w * h
        if px > 60_000_000:
            rich = ("degrade", f"{px / 1e6:.1f} MP > 6,000 萬像素 → 佔位圖")
        else:
            rich = ("success", f"{px / 1e6:.1f} MP < 6,000 萬像素；縮到長邊 2,048 顯示")
        page("IMG-02", tag, f"IMG-02 {tag} {w}x{h}", [(ih, f"{ident} {w}x{h} JPEG", w, h)],
             f"{w}x{h} JPEG, {len(data)} bytes ({px / 1e6:.1f} MP)", rich, ("success", "WebView 顯示；16K 解碼記憶體大，不應閃退"),
             extra={"image": ih, "bytes": len(data)})
    for tag, w, h in (("4k-png", 3840, 2160), ("8k-png", 7680, 4320)):
        ident = f"IMG-02-{tag}"
        data = imgs.png(w, h, ident, grain=0, compress_level=3)
        ih = put(f"images/{ident}.png", data, "image/png")
        px = w * h
        page("IMG-02", tag, f"IMG-02 {tag} {w}x{h}", [(ih, f"{ident} {w}x{h} PNG", w, h)],
             f"{w}x{h} PNG, {len(data)} bytes", ("success", f"{px / 1e6:.1f} MP < 6,000 萬像素" + ("；位元組 > 32 MiB 則佔位圖" if len(data) > 32 * MIB else "")),
             ("success", ""), extra={"image": ih, "bytes": len(data)})

    # ---- IMG-05 極小圖
    ents = []
    for w, h, fmt, ext in ((1, 1, "PNG", "png"), (16, 16, "PNG", "png"), (32, 32, "PNG", "png"), (1, 1, "GIF", "gif"), (16, 16, "JPEG", "jpg"), (32, 32, "GIF", "gif")):
        ident = f"IMG-05-{w}x{h}-{ext}"
        data = imgs.tiny(w, h, ident, fmt)
        ih = put(f"images/{ident}.{ext}", data)
        ents.append((ih, f"{ident} {w}x{h} {fmt}", w, h))
    page("IMG-05", "tiny", "IMG-05 tiny images", ents, "1x1, 16x16, 32x32 (PNG/GIF/JPEG)", ("success", "1x1 不可見但不能出錯；行內顯示高度 >= 1"),
         ("success", ""))

    # ---- IMG-06 格式：JPEG PNG GIF SVG WebP
    ents = []
    ih = put("images/IMG-06-jpeg.jpg", imgs.jpeg(800, 600, "IMG-06-jpeg", grain=30)); ents.append((ih, "IMG-06 JPEG 800x600", 800, 600))
    ih = put("images/IMG-06-png.png", imgs.png(800, 600, "IMG-06-png", grain=0)); ents.append((ih, "IMG-06 PNG 800x600", 800, 600))
    ih = put("images/IMG-06-gif.gif", imgs.gif_static(800, 600, "IMG-06-gif")); ents.append((ih, "IMG-06 GIF 800x600", 800, 600))
    ih = put("images/IMG-06-svg.svg", imgs.svg_simple(800, 600, "IMG-06-svg"), "image/svg+xml"); ents.append((ih, "IMG-06 SVG 800x600", 800, 600))
    page("IMG-06", "formats", "IMG-06 JPEG / PNG / GIF / SVG", ents, "四種核心格式各一張 800x600",
         ("degrade", "JPEG/PNG/GIF 顯示；向量 SVG 預設佔位框（專案沒有 SVG 解碼器）"), ("success", "WebView 全部顯示"))
    # WebP：以 <picture> 提供 PNG fallback
    wp = imgs.webp(800, 600, "IMG-06-webp")
    put("images/IMG-06-webp.webp", wp, "image/webp")
    put("images/IMG-06-webp-fallback.png", imgs.png(800, 600, "IMG-06-webp-fallback", grain=0), "image/png")
    href = "text/img-06-webp.xhtml"
    body = ("<h1>IMG-06 WebP (with PNG fallback)</h1>"
            f'<picture><source srcset="{rel(href, "images/IMG-06-webp.webp")}" type="image/webp"/>'
            f'{img_el(href, "images/IMG-06-webp-fallback.png", "IMG-06 WebP/PNG fallback 800x600", 800, 600)}</picture>'
            f'<p>Plain img element referencing WebP directly:</p>{img_el(href, "images/IMG-06-webp.webp", "IMG-06 WebP direct 800x600", 800, 600)}')
    b.add_xhtml(href, "IMG-06 WebP", body)
    b.case("IMG-06", href, f"WebP 800x600 ({len(wp)} bytes)：<picture> 含 PNG fallback，另有直接 <img> 引用 WebP",
           ("success", "WebP 解碼依平台（iOS CF、Android BitmapFactory、Skia）；失敗時佔位圖，不閃退"), ("success", "WebView 支援 WebP"),
           title="IMG-06 WebP", variant="webp")

    # ---- IMG-07 透明
    ents = []
    ih = put("images/IMG-07-alpha.png", imgs.png(600, 400, "IMG-07-alpha", grain=0, mode="RGBA")); ents.append((ih, "IMG-07 PNG RGBA 600x400", 600, 400))
    ih = put("images/IMG-07-alpha-svg.svg", imgs.svg_simple(600, 400, "IMG-07-alpha-svg", transparent=True), "image/svg+xml"); ents.append((ih, "IMG-07 transparent SVG 600x400", 600, 400))
    ih = put("images/IMG-07-la.png", imgs.png(600, 400, "IMG-07-la", grain=0, mode="LA")); ents.append((ih, "IMG-07 PNG LA 600x400", 600, 400))
    page("IMG-07", "alpha", "IMG-07 transparency", ents, "PNG RGBA、PNG gray+alpha、透明 SVG；頁面背景請切換深色/淺色主題檢查",
         ("degrade", "PNG alpha 顯示；透明 SVG 佔位框"), ("success", ""))

    # ---- IMG-08 動態 GIF
    ents = []
    for tag, w, h, fr in (("10f", 320, 240, 10), ("60f", 480, 270, 60)):
        data = imgs.gif_animated(w, h, f"IMG-08-{tag}", fr)
        ih = put(f"images/IMG-08-{tag}.gif", data)
        ents.append((ih, f"IMG-08 animated GIF {w}x{h} {fr} frames ({len(data)} bytes)", w, h))
    page("IMG-08", "gif", "IMG-08 animated GIF", ents, "多幀 GIF（10 幀、60 幀）", ("success", "顯示第一幀或動畫皆可；不得因多幀 OOM 或閃退"),
         ("success", "WebView 播放動畫"))

    # ---- IMG-14 SVG 複雜圖形；IMG-15 SVG 內嵌點陣圖
    ents = []
    for i, (w, h) in enumerate(((800, 600), (1600, 1200))):
        ih = put(f"images/IMG-14-{i}.svg", imgs.svg_complex(w, h, f"IMG-14-{i}"), "image/svg+xml")
        ents.append((ih, f"IMG-14 complex SVG {w}x{h} (gradient/clip/mask/filter/pattern)", w, h))
    page("IMG-14", "svg", "IMG-14 complex SVG", ents, "漸層、clipPath、mask、filter、pattern", ("degrade", "向量 SVG → 佔位框；不得閃退"),
         ("success", "WebView 顯示"))
    jp = put("images/IMG-15-src.jpg", imgs.jpeg(640, 480, "IMG-15-src-jpg", grain=20), "image/jpeg")
    pg = put("images/IMG-15-src.png", imgs.png(640, 480, "IMG-15-src-png", grain=0), "image/png")
    ents = []
    ih = put("images/IMG-15-ext-jpeg.svg", imgs.svg_with_image(640, 480, "IMG-15-ext-jpeg", "IMG-15-src.jpg", "jpeg"), "image/svg+xml"); ents.append((ih, "IMG-15 SVG -> external JPEG", 640, 480))
    ih = put("images/IMG-15-ext-png.svg", imgs.svg_with_image(640, 480, "IMG-15-ext-png", "IMG-15-src.png", "png"), "image/svg+xml"); ents.append((ih, "IMG-15 SVG -> external PNG", 640, 480))
    jdat = imgs.jpeg(320, 240, "IMG-15-data-jpeg", grain=20)
    ih = put("images/IMG-15-data-jpeg.svg", imgs.svg_with_data_image(320, 240, "IMG-15-data-jpeg", jdat, "image/jpeg"), "image/svg+xml"); ents.append((ih, "IMG-15 SVG -> data: JPEG", 320, 240))
    page("IMG-15", "svg-raster", "IMG-15 SVG wrapping raster", ents, "SVG <image> 引用 JPEG/PNG（外部資源與 data: URI）",
         ("success", "SVG 包住的 image 視為圖片（0010 §3.6）；解析失敗則佔位"), ("success", ""))

    # ---- IMG-16 色彩空間
    ents = []
    ih = put("images/IMG-16-rgb.jpg", imgs.jpeg(600, 400, "IMG-16-rgb", grain=20)); ents.append((ih, "IMG-16 RGB JPEG", 600, 400))
    ih = put("images/IMG-16-rgba.png", imgs.png(600, 400, "IMG-16-rgba", mode="RGBA")); ents.append((ih, "IMG-16 RGBA PNG", 600, 400))
    ih = put("images/IMG-16-cmyk.jpg", imgs.jpeg_cmyk(600, 400, "IMG-16-cmyk")); ents.append((ih, "IMG-16 CMYK JPEG", 600, 400))
    ih = put("images/IMG-16-gray.jpg", imgs.jpeg_gray(600, 400, "IMG-16-gray")); ents.append((ih, "IMG-16 Grayscale JPEG", 600, 400))
    ih = put("images/IMG-16-gray.png", imgs.png(600, 400, "IMG-16-gray-png", mode="L")); ents.append((ih, "IMG-16 Grayscale PNG", 600, 400))
    ih = put("images/IMG-16-palette.png", imgs.png(600, 400, "IMG-16-palette", mode="P")); ents.append((ih, "IMG-16 Palette PNG (64 colors)", 600, 400))
    ih = put("images/IMG-16-gray16.png", imgs.png16(600, 400, "IMG-16-gray16")); ents.append((ih, "IMG-16 16-bit Grayscale PNG", 600, 400))
    page("IMG-16", "colorspaces", "IMG-16 color spaces", ents, "RGB、RGBA、CMYK、Grayscale、調色盤、16-bit",
         ("success", "CMYK JPEG 與 16-bit PNG 依解碼器：顯示或佔位圖，不得閃退（三條解碼路徑都要測）"), ("success", "WebView 可能對 CMYK 顯色不同"))

    # ---- IMG-17 EXIF 1–8
    ents = []
    for o in range(1, 9):
        ident = f"IMG-17-exif{o}"
        data, sz = imgs.jpeg_exif(480, 320, ident, o)
        ih = put(f"images/{ident}.jpg", data, "image/jpeg")
        ents.append((ih, f"IMG-17 EXIF Orientation={o} (stored {sz[0]}x{sz[1]}; displayed upright = UP arrow at top)", None, None))
    page("IMG-17", "exif", "IMG-17 EXIF orientation 1-8", ents, "Orientation 1–8：儲存的像素已反向轉換，套用 EXIF 後 UP 箭頭應朝上、文字可讀",
         ("success", "必須套用 EXIF 方向（箭頭朝上）；不套用則為已知差異"), ("success", "WebView 預設套用 image-orientation: from-image"))

    # ---- IMG-18 漸進式 JPEG、交錯 PNG
    ents = []
    ih = put("images/IMG-18-progressive.jpg", imgs.jpeg(1200, 800, "IMG-18-progressive", grain=40, progressive=True)); ents.append((ih, "IMG-18 progressive JPEG", 1200, 800))
    ih = put("images/IMG-18-baseline.jpg", imgs.jpeg(1200, 800, "IMG-18-baseline", grain=40)); ents.append((ih, "IMG-18 baseline JPEG (control)", 1200, 800))
    ih = put("images/IMG-18-interlaced.png", imgs.png_interlaced(800, 600, "IMG-18-interlaced")); ents.append((ih, "IMG-18 Adam7 interlaced PNG", 800, 600))
    page("IMG-18", "encodings", "IMG-18 progressive JPEG / interlaced PNG", ents, "漸進式 JPEG、Adam7 交錯 PNG（手寫編碼器）",
         ("success", ""), ("success", ""))

    # ---- IMG-19 Data URI（含 B4：大型 base64）
    href = "text/img-19-datauri.xhtml"
    ents = []
    for tag, data, mt, w, h in (("jpeg", imgs.jpeg(320, 240, "IMG-19-jpeg", grain=20), "image/jpeg", 320, 240),
                                ("png", imgs.png(320, 240, "IMG-19-png"), "image/png", 320, 240),
                                ("gif", imgs.gif_static(320, 240, "IMG-19-gif"), "image/gif", 320, 240),
                                ("svg", imgs.svg_simple(320, 240, "IMG-19-svg"), "image/svg+xml", 320, 240)):
        ents.append(f'<p>IMG-19 data URI {tag}</p><img src="{imgs.data_uri(data, mt)}" alt="IMG-19 data URI {tag} {w}x{h}" width="{w}" height="{h}"/>')
    big = imgs.jpeg(3200, 2400, "IMG-19-big", quality=92, grain=130)
    # 約 3.7 MB base64 內嵌（B4 的縮小版；5 MB 需要更大圖）
    ents.append(f'<p>IMG-19 data URI big JPEG ({len(big)} bytes raw, {len(big) * 4 // 3} chars base64)</p>'
                f'<img src="{imgs.data_uri(big, "image/jpeg")}" alt="IMG-19 data URI big JPEG 3200x2400" width="3200" height="2400"/>')
    b.add_xhtml(href, "IMG-19 data URI", "<h1>IMG-19 Data URI images</h1>" + "\n".join(ents))
    b.case("IMG-19", href, f"img src 為 data: URI（JPEG/PNG/GIF/SVG，另有一張 {len(big) * 4 // 3 / MIB:.1f} MiB base64）",
           ("success_or_degrade", "0010 只接受 http/https 與資源路徑；data: URI 可能保留為替代文字。不得閃退，不得把整份 base64 在記憶體重複存放"),
           ("success", "WebView 支援 data: URI"), title="IMG-19 data URI", extra={"base64_chars": len(big) * 4 // 3})

    # ---- PERF-07 / A4 像素炸彈
    ents = []
    plan = [("png-bomb-30000sq", imgs.png_bomb(30000, 30000, "PERF-07-png-30000sq"), "image/png", "png", 30000, 30000),
            ("png-bomb-16000sq-8bit", imgs.png_bomb(16000, 16000, "PERF-07-png-16000sq", bit_depth=8), "image/png", "png", 16000, 16000),
            ("png-strip-1x200000", imgs.png_bomb(8, 200000, "PERF-07-strip-8x200000"), "image/png", "png", 8, 200000),
            ("jpeg-bomb-20000sq", imgs.jpeg_bomb_gray(20000, 20000, "PERF-07-jpeg-20000sq"), "image/jpeg", "jpg", 20000, 20000)]
    for tag, data, mt, ext, w, h in plan:
        ident = f"PERF-07-{tag}"
        ih = put(f"images/{ident}.{ext}", data, mt)
        ents.append((ih, f"{ident} declares {w}x{h} ({w * h / 1e6:.0f} MP), file {len(data)} bytes", None, None))
    small = put("images/PERF-07-attr-small.jpg", imgs.jpeg(200, 150, "PERF-07-attr-small", grain=10), "image/jpeg")
    page("PERF-07", "bombs", "PERF-07 pixel bombs (small file, huge resolution)", ents,
         "30000x30000 1-bit PNG、16000x16000 8-bit PNG、8x200000 細條 PNG、20000x20000 灰階 JPEG；全部檔案 < 2 MB",
         ("degrade", "宣告尺寸 > 6,000 萬像素 → 佔位圖；不得配置像素緩衝（OOM 即失敗）"),
         ("success_or_degrade", "WebView 解碼大型 PNG 可能吃大量記憶體；不得拖垮 App"),
         defect=False, extra_body=(f'<p>A4 width/height attributes of 100000 px on a 200x150 image:</p>'
                                   f'<img src="{rel("text/perf-07-bombs.xhtml", small)}" alt="PERF-07 attr 100000x100000" width="100000" height="100000"/>'))

    # ---- 再補到目標大小：更多不同的高解析 JPEG（IMG-02 變體）
    target = target_mb * 1_000_000
    n = 0
    while b.bytes_written < target - 2 * MIB and n < 40:
        n += 1
        w, h = (6000, 4000) if n % 2 else (4000, 6000)
        ident = f"IMG-02-hires-{n:02d}"
        data = imgs.jpeg(w, h, ident, quality=88, grain=100)
        ih = put(f"images/{ident}.jpg", data, "image/jpeg")
        page("IMG-02", f"hires-{n:02d}", f"IMG-02 hires {n:02d} {w}x{h}", [(ih, f"{ident} {w}x{h} JPEG", w, h)],
             f"{w}x{h} JPEG {len(data) / MIB:.1f} MiB", ("success", f"{w * h / 1e6:.0f} MP < 6,000 萬；縮到長邊 2,048"), ("success", ""),
             extra={"image": ih, "bytes": len(data)})
    b.finish()
    return finish_summary(b, t0), b.cases
