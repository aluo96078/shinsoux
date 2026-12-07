"""合成圖片：帶標籤（案例 ID、解析度、格式、方向）的幾何圖樣加顆粒。

全部由固定 seed 產生；每張圖的 seed 由字串（圖片 ID）雜湊而來，所以：
- 同一個 ID 永遠產生同樣的像素；
- 不同 ID 內容不同（形狀、色相、顆粒都不同）。
"""
import base64
import colorsys
import hashlib
import io
import random
import struct
import zlib

from PIL import Image, ImageChops, ImageDraw, ImageFont, ImageOps

Image.MAX_IMAGE_PIXELS = None  # 我們自己就是要產生超大圖

_FONTS = {}


def font(size):
    size = max(8, int(size))
    if size not in _FONTS:
        _FONTS[size] = ImageFont.load_default(size=size)
    return _FONTS[size]


def seed_of(*parts):
    h = hashlib.sha256("|".join(str(p) for p in parts).encode()).digest()
    return int.from_bytes(h[:8], "big")


def _color(rng, lo=40, hi=235):
    h = rng.random()
    s = 0.35 + rng.random() * 0.5
    v = lo / 255 + (hi - lo) / 255 * rng.random()
    r, g, b = colorsys.hsv_to_rgb(h, s, v)
    return int(r * 255), int(g * 255), int(b * 255)


def _noise_tile(rng, amp):
    """amp：顆粒振幅（0 = 不加）。回傳 256x256 RGB 雜訊（值 0..amp）。"""
    raw = rng.randbytes(256 * 256 * 3)
    t = Image.frombytes("RGB", (256, 256), raw)
    lut = [(v * amp) >> 8 for v in range(256)]
    return t.point(lut * 3)


def _grain(tile_img, rng, amp):
    if amp <= 0:
        return tile_img
    nt = _noise_tile(rng, amp)
    w, h = tile_img.size
    noise = Image.new("RGB", (w, h))
    ox, oy = rng.randrange(256), rng.randrange(256)
    for y in range(-oy, h, 256):
        for x in range(-ox, w, 256):
            noise.paste(nt, (x, y))
    return ImageChops.add(tile_img, noise, 1.0, -(amp // 2))


def _draw_tile(w, h, rng, gx, gy, gtotal, label_lines, up_arrow, shapes=None):
    """畫一塊 w*h 的圖樣。gx,gy 是這塊在整張圖中的位置（用來連續漸層與座標標記）。"""
    t = (gx + gy) / max(1, gtotal)
    c1 = _color(rng)
    c2 = _color(rng)
    grad = Image.linear_gradient("L").resize((w, h), Image.BILINEAR)
    if rng.random() < 0.5:
        grad = grad.rotate(90, expand=True).resize((w, h), Image.BILINEAR)
    img = ImageOps.colorize(grad, c1, c2).convert("RGB")
    d = ImageDraw.Draw(img)
    short = min(w, h)
    n = shapes if shapes is not None else max(6, min(40, (w * h) // 60000))
    for _ in range(n):
        kind = rng.randrange(5)
        x0, y0 = rng.randrange(-short // 8, w), rng.randrange(-short // 8, h)
        sz = rng.randrange(max(4, short // 20), max(8, short // 3))
        col = _color(rng, 20, 250)
        if kind == 0:
            d.ellipse([x0, y0, x0 + sz, y0 + sz], fill=col)
        elif kind == 1:
            d.rectangle([x0, y0, x0 + sz, y0 + sz // 2 + 1], fill=col)
        elif kind == 2:
            d.polygon([(x0, y0), (x0 + sz, y0 + sz // 3), (x0 + sz // 3, y0 + sz)], fill=col)
        elif kind == 3:
            d.line([x0, y0, x0 + sz * 2, y0 + sz], fill=col, width=max(1, sz // 12))
        else:
            d.arc([x0, y0, x0 + sz, y0 + sz], rng.randrange(360), rng.randrange(360),
                  fill=col, width=max(1, sz // 14))
    # 格線與座標刻度（長圖可以看出捲到哪裡）
    step = 500 if max(w, h) >= 3000 else 100
    for gxx in range(((-gx) % step), w, step):
        d.line([gxx, 0, gxx, min(h, 24)], fill=(255, 255, 255), width=2)
    for gyy in range(((-gy) % step), h, step):
        d.line([0, gyy, min(w, 24), gyy], fill=(255, 255, 255), width=2)
    # 外框
    bw = max(2, short // 150)
    d.rectangle([0, 0, w - 1, h - 1], outline=(255, 255, 255), width=bw)
    d.line([0, 0, w, h], fill=(0, 0, 0), width=max(1, bw // 2))
    d.line([w, 0, 0, h], fill=(0, 0, 0), width=max(1, bw // 2))
    # 標籤
    fs = max(10, min(short // 12, 96))
    f = font(fs)
    y = bw + 4
    for ln in label_lines:
        d.text((bw + 8, y), ln, font=f, fill=(255, 255, 255), stroke_width=max(1, fs // 12),
               stroke_fill=(0, 0, 0))
        y += int(fs * 1.25)
    if up_arrow and short >= 32:
        a = max(10, min(short // 6, 120))
        cx, cy = w - a - bw - 6, a + bw + 6
        d.polygon([(cx, cy - a), (cx - a // 2, cy), (cx + a // 2, cy)], fill=(255, 255, 0),
                  outline=(0, 0, 0))
        d.rectangle([cx - a // 6, cy, cx + a // 6, cy + a // 2], fill=(255, 255, 0), outline=(0, 0, 0))
        d.text((cx - a // 2, cy + a // 2 + 2), "UP", font=font(max(10, a // 3)), fill=(255, 255, 0),
               stroke_width=1, stroke_fill=(0, 0, 0))
    return img


def make_rgb(w, h, ident, fmt="", orient="", grain=0, tile=1536, up_arrow=True, extra=""):
    """逐塊（tile）產生並貼進整張圖。記憶體 ≈ 整張 RGB（w*h*3）+ 一塊。"""
    rng = random.Random(seed_of(ident, w, h))
    if w * h <= tile * tile:
        lines = [ident, f"{w}x{h} {fmt}", orient or ("portrait" if h > w else "landscape" if w > h else "square")]
        if extra:
            lines.append(extra)
        img = _draw_tile(w, h, rng, 0, 0, w + h, lines, up_arrow)
        return _grain(img, rng, grain)
    img = Image.new("RGB", (w, h))
    o = orient or ("portrait" if h > w else "landscape" if w > h else "square")
    for y in range(0, h, tile):
        for x in range(0, w, tile):
            tw, th = min(tile, w - x), min(tile, h - y)
            lines = [ident, f"{w}x{h} {fmt} {o}", f"tile x={x} y={y}"]
            if extra:
                lines.append(extra)
            t = _draw_tile(tw, th, rng, x, y, w + h, lines, up_arrow and x == 0 and y == 0)
            t = _grain(t, rng, grain)
            img.paste(t, (x, y))
    return img


def encode(img, fmt, **kw):
    bio = io.BytesIO()
    img.save(bio, fmt, **kw)
    return bio.getvalue()


def jpeg(w, h, ident, quality=82, grain=0, progressive=False, tile=1536, **kw):
    img = make_rgb(w, h, ident, "JPEG", grain=grain, tile=tile, **{k: v for k, v in kw.items() if k in ("orient", "extra", "up_arrow")})
    return encode(img, "JPEG", quality=quality, progressive=progressive, optimize=False, subsampling=2)


def png(w, h, ident, grain=0, mode="RGB", compress_level=6):
    img = make_rgb(w, h, ident, "PNG", grain=grain)
    if mode == "RGBA":
        img = img.convert("RGBA")
        a = Image.linear_gradient("L").resize((w, h), Image.BILINEAR)
        a = a.point(lambda v: 40 + (v * 215) // 255)
        img.putalpha(a)
    elif mode == "L":
        img = img.convert("L")
    elif mode == "LA":
        img = img.convert("LA")
    elif mode == "P":
        img = img.quantize(64)
    return encode(img, "PNG", compress_level=compress_level)


def gif_static(w, h, ident):
    img = make_rgb(w, h, ident, "GIF").quantize(128)
    return encode(img, "GIF")


def gif_animated(w, h, ident, frames):
    imgs = []
    for i in range(frames):
        im = make_rgb(w, h, f"{ident}", "GIF", extra=f"frame {i + 1}/{frames}", up_arrow=False)
        imgs.append(im.quantize(64))
    bio = io.BytesIO()
    imgs[0].save(bio, "GIF", save_all=True, append_images=imgs[1:], duration=80, loop=0)
    return bio.getvalue()


def webp(w, h, ident, quality=80, lossless=False):
    img = make_rgb(w, h, ident, "WEBP")
    return encode(img, "WEBP", quality=quality, lossless=lossless, method=2)


_INV = {2: Image.Transpose.FLIP_LEFT_RIGHT, 3: Image.Transpose.ROTATE_180,
        4: Image.Transpose.FLIP_TOP_BOTTOM, 5: Image.Transpose.TRANSPOSE,
        6: Image.Transpose.ROTATE_90, 7: Image.Transpose.TRANSVERSE,
        8: Image.Transpose.ROTATE_270}


def jpeg_exif(w, h, ident, orientation, quality=85):
    """儲存的像素經過反向轉換；套用 EXIF 方向後應該是正的圖（標籤與 UP 箭頭朝上）。"""
    up = make_rgb(w, h, ident, "JPEG", orient=f"EXIF {orientation}")
    stored = up if orientation == 1 else up.transpose(_INV[orientation])
    exif = Image.Exif()
    exif[274] = orientation
    return encode(stored, "JPEG", quality=quality, exif=exif.tobytes()), stored.size


def jpeg_cmyk(w, h, ident, quality=85):
    img = make_rgb(w, h, ident, "JPEG-CMYK").convert("CMYK")
    return encode(img, "JPEG", quality=quality)


def jpeg_gray(w, h, ident, quality=85):
    img = make_rgb(w, h, ident, "JPEG-L").convert("L")
    return encode(img, "JPEG", quality=quality)


def png16(w, h, ident):
    img = make_rgb(w, h, ident, "PNG-16bit").convert("L")
    img16 = img.point(lambda v: v * 257, "I;16") if False else img.convert("I").point(lambda v: v * 257)
    img16 = img16.convert("I;16")
    return encode(img16, "PNG")


def _chunk(tag, data):
    c = struct.pack(">I", len(data)) + tag + data
    return c + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)


def png_interlaced(w, h, ident):
    """手寫 Adam7 交錯 PNG（Pillow 不能寫交錯）。8-bit RGB、filter 0。"""
    img = make_rgb(w, h, ident, "PNG-interlaced")
    chans = [bytes(c.tobytes()) for c in img.split()]
    passes = [(0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4), (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2)]
    raw = bytearray()
    for x0, y0, dx, dy in passes:
        pw = len(range(x0, w, dx))
        ph = len(range(y0, h, dy))
        if pw == 0 or ph == 0:
            continue
        for y in range(y0, h, dy):
            row = bytearray(pw * 3)
            for ci in range(3):
                row[ci::3] = chans[ci][y * w + x0:(y + 1) * w:dx]
            raw.append(0)
            raw += row
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 1)
    return (b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", ihdr) + _chunk(b"IDAT", zlib.compress(bytes(raw), 6))
            + _chunk(b"IEND", b""))


def png_bomb(w, h, ident, bit_depth=1):
    """像素炸彈：串流寫出宣告 w*h 的灰階/1-bit PNG，檔案很小、解碼需要大量像素。

    記憶體固定（每列重複使用預先算好的幾種列）。tEXt 標籤記錄 ID。
    """
    rng = random.Random(seed_of(ident))
    bpr = (w * bit_depth + 7) // 8
    variants = []
    for _ in range(16):
        # 條紋 + 一點點隨機，讓每個 ID 不同；仍是高度可壓縮
        period = rng.randrange(64, 4096)
        base = bytearray(bpr)
        for i in range(0, bpr, period * 2 // 8 + 1):
            base[i:i + period // 8 + 1] = b"\xff" * len(base[i:i + period // 8 + 1])
        variants.append(b"\x00" + bytes(base))
    out = [b"\x89PNG\r\n\x1a\n",
           _chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, bit_depth, 0, 0, 0, 0)),
           _chunk(b"tEXt", b"Comment\x00" + f"{ident} {w}x{h} PNG pixel-bomb".encode())]
    comp = zlib.compressobj(6)
    idat = bytearray()
    block = 64
    y = 0
    while y < h:
        v = variants[(y // block) % len(variants)]
        n = min(block, h - y)
        idat += comp.compress(v * n)
        y += n
    idat += comp.flush()
    out.append(_chunk(b"IDAT", bytes(idat)))
    out.append(_chunk(b"IEND", b""))
    return b"".join(out)


def jpeg_bomb_gray(w, h, ident, quality=60):
    """大尺寸灰階 JPEG：w*h 位元組的緩衝（例如 20000x20000 = 400 MB），檔案小。"""
    rng = random.Random(seed_of(ident))
    img = Image.new("L", (w, h), 128)
    d = ImageDraw.Draw(img)
    for _ in range(60):
        x0, y0 = rng.randrange(w), rng.randrange(h)
        s = rng.randrange(w // 40, w // 6)
        d.ellipse([x0, y0, x0 + s, y0 + s], fill=rng.randrange(256))
    d.text((200, 200), f"{ident} {w}x{h} JPEG pixel-bomb", font=font(w // 40), fill=255)
    return encode(img, "JPEG", quality=quality)


def tiny(w, h, ident, fmt="PNG"):
    img = make_rgb(w, h, ident, fmt)
    if w * h <= 1:
        img = Image.new("RGB", (1, 1), (random.Random(seed_of(ident)).randrange(256),) * 3)
    return encode(img, fmt) if fmt != "GIF" else encode(img.quantize(16), "GIF")


# ---------------------------------------------------------------- SVG
def svg_header(w, h, extra_ns=""):
    return (f'<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"{extra_ns} '
            f'width="{w}" height="{h}" viewBox="0 0 {w} {h}">')


def svg_simple(w, h, ident, transparent=False):
    rng = random.Random(seed_of(ident))
    bg = "" if transparent else f'<rect width="{w}" height="{h}" fill="rgb{_color(rng)}"/>'
    shapes = []
    for _ in range(12):
        kind = rng.randrange(3)
        c = "rgb%s" % (_color(rng),)
        op = f' fill-opacity="{0.4 + rng.random() * 0.5:.2f}"' if transparent else ""
        if kind == 0:
            shapes.append(f'<circle cx="{rng.randrange(w)}" cy="{rng.randrange(h)}" r="{rng.randrange(10, h // 3)}" fill="{c}"{op}/>')
        elif kind == 1:
            shapes.append(f'<rect x="{rng.randrange(w)}" y="{rng.randrange(h)}" width="{rng.randrange(20, w // 2)}" height="{rng.randrange(20, h // 2)}" fill="{c}"{op}/>')
        else:
            shapes.append(f'<polygon points="{rng.randrange(w)},{rng.randrange(h)} {rng.randrange(w)},{rng.randrange(h)} {rng.randrange(w)},{rng.randrange(h)}" fill="{c}"{op}/>')
    txt = f'<text x="10" y="{h // 8 + 10}" font-size="{h // 8}" fill="black" stroke="white" stroke-width="1">{ident} {w}x{h} SVG{" alpha" if transparent else ""}</text>'
    return (svg_header(w, h) + bg + "".join(shapes) + txt + "</svg>").encode()


def svg_complex(w, h, ident):
    rng = random.Random(seed_of(ident))
    c = [("rgb%s" % (_color(rng),)) for _ in range(6)]
    s = svg_header(w, h)
    s += f"""<defs>
<linearGradient id="lg" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="{c[0]}"/><stop offset="0.5" stop-color="{c[1]}"/><stop offset="1" stop-color="{c[2]}"/></linearGradient>
<radialGradient id="rg" cx="0.5" cy="0.5" r="0.5"><stop offset="0" stop-color="{c[3]}" stop-opacity="1"/><stop offset="1" stop-color="{c[4]}" stop-opacity="0"/></radialGradient>
<clipPath id="cp"><circle cx="{w // 2}" cy="{h // 2}" r="{h // 3}"/></clipPath>
<mask id="mk"><rect width="{w}" height="{h}" fill="black"/><circle cx="{w // 3}" cy="{h // 2}" r="{h // 3}" fill="white"/><rect x="{w // 2}" y="{h // 4}" width="{w // 3}" height="{h // 2}" fill="url(#rg)"/></mask>
<filter id="blur"><feGaussianBlur stdDeviation="{max(2, h // 60)}"/></filter>
<filter id="shadow" x="-20%" y="-20%" width="140%" height="140%"><feDropShadow dx="6" dy="6" stdDeviation="4" flood-color="black" flood-opacity="0.6"/></filter>
<pattern id="pt" width="40" height="40" patternUnits="userSpaceOnUse"><circle cx="10" cy="10" r="8" fill="{c[5]}"/></pattern>
</defs>
<rect width="{w}" height="{h}" fill="url(#lg)"/>
<rect width="{w}" height="{h}" fill="url(#pt)" opacity="0.35"/>
<g clip-path="url(#cp)"><rect width="{w}" height="{h}" fill="url(#rg)"/><rect x="0" y="{h // 3}" width="{w}" height="{h // 6}" fill="{c[4]}"/></g>
<g mask="url(#mk)"><rect width="{w}" height="{h}" fill="{c[1]}"/></g>
<g filter="url(#blur)"><ellipse cx="{w * 3 // 4}" cy="{h // 4}" rx="{w // 8}" ry="{h // 6}" fill="{c[2]}"/></g>
<g filter="url(#shadow)"><rect x="{w // 10}" y="{h * 6 // 10}" width="{w // 4}" height="{h // 5}" fill="{c[0]}"/></g>
<text x="12" y="{h // 8 + 8}" font-size="{h // 8}" fill="white" stroke="black" stroke-width="1">{ident} {w}x{h} SVG complex</text>
</svg>"""
    return s.encode()


def svg_with_image(w, h, ident, href, mime):
    return (svg_header(w, h) + f'<image x="0" y="0" width="{w}" height="{h}" xlink:href="{href}"/>'
            + f'<text x="10" y="{h - 12}" font-size="{max(12, h // 14)}" fill="white" stroke="black" stroke-width="1">{ident} svg-&gt;{mime}</text></svg>').encode()


def svg_with_data_image(w, h, ident, data, mime):
    b64 = base64.b64encode(data).decode()
    return (svg_header(w, h) + f'<image x="0" y="0" width="{w}" height="{h}" xlink:href="data:{mime};base64,{b64}"/>'
            + f'<text x="10" y="{h - 12}" font-size="{max(12, h // 14)}" fill="white" stroke="black" stroke-width="1">{ident} svg-&gt;data:{mime}</text></svg>').encode()


def data_uri(data, mime):
    return f"data:{mime};base64," + base64.b64encode(data).decode()


# ---------------------------------------------------------------- job runner (子行程用)
def run_job(job):
    """job: dict(kind=..., **args) -> bytes。必須是頂層函式以便 multiprocessing。"""
    k = job["kind"]
    a = {x: y for x, y in job.items() if x != "kind"}
    return globals()[k](**a)
