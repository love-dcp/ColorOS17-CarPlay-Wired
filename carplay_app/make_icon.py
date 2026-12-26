from PIL import Image, ImageDraw, ImageFilter
import numpy as np
import os

S = 1024
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "res")


def lerp(a, b, t):
    return tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(len(a)))


def vertical_gradient(size, top, bottom):
    w, h = size
    arr = np.zeros((h, w, 4), dtype=np.uint8)
    for y in range(h):
        c = lerp(top, bottom, y / max(1, h - 1))
        arr[y, :, 0] = c[0]
        arr[y, :, 1] = c[1]
        arr[y, :, 2] = c[2]
        arr[y, :, 3] = 255 if len(c) < 4 else c[3]
    return Image.fromarray(arr, "RGBA")


def blob_layer(size, blobs):
    w, h = size
    arr = np.zeros((h, w, 4), dtype=np.float32)
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    for (cx, cy, r, color, alpha) in blobs:
        d = np.sqrt((xx - cx) ** 2 + (yy - cy) ** 2) / r
        fall = np.clip(1.0 - d, 0, 1) ** 2.2 * alpha
        arr[:, :, 0] += color[0] * fall / 255.0
        arr[:, :, 1] += color[1] * fall / 255.0
        arr[:, :, 2] += color[2] * fall / 255.0
        arr[:, :, 3] = np.maximum(arr[:, :, 3], fall)
    out = np.clip(arr, 0, 255).astype(np.uint8)
    return Image.fromarray(out, "RGBA")


def rounded_mask(size, radius, circle=False):
    w, h = size
    m = Image.new("L", (w, h), 0)
    d = ImageDraw.Draw(m)
    if circle:
        d.ellipse((0, 0, w - 1, h - 1), fill=255)
    else:
        d.rounded_rectangle((0, 0, w - 1, h - 1), radius=radius, fill=255)
    return m


def make_background():
    base = vertical_gradient((S, S), (3, 7, 16, 255), (5, 14, 30, 255))
    aurora = blob_layer((S, S), [
        (180, 180, 520, (25, 107, 255), 245),
        (840, 250, 480, (0, 198, 255), 225),
        (260, 790, 520, (122, 77, 255), 235),
        (820, 790, 400, (255, 92, 138), 185),
        (540, 470, 320, (0, 224, 184), 130),
    ])
    base.alpha_composite(aurora)
    # Soft vignette to give the glass some contrast.
    vign = Image.new("L", (S, S), 0)
    vd = ImageDraw.Draw(vign)
    vd.ellipse((-180, -240, S + 180, S + 240), fill=255)
    vign = vign.filter(ImageFilter.GaussianBlur(130))
    dark = Image.new("RGBA", (S, S), (0, 0, 0, 150))
    base = Image.composite(base, Image.alpha_composite(base, dark), vign)
    # Fine top gloss.
    gloss = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    gd = ImageDraw.Draw(gloss)
    gd.ellipse((90, -420, S - 90, 420), fill=(255, 255, 255, 16))
    gloss = gloss.filter(ImageFilter.GaussianBlur(60))
    base.alpha_composite(gloss)
    return base.convert("RGBA")


def ring_gradient(size, center, radius, width, c_in, c_out):
    w, h = size
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    d = np.sqrt((xx - center[0]) ** 2 + (yy - center[1]) ** 2)
    dist = np.abs(d - radius)
    mask = np.clip(1.0 - dist / (width * 0.5), 0, 1)
    # light from top-left
    ang = np.arctan2(yy - center[1], xx - center[0])
    light = 0.5 + 0.5 * np.cos(ang + 2.35)
    alpha = mask * (0.25 + 0.75 * light)
    arr = np.zeros((h, w, 4), dtype=np.float32)
    for i in range(3):
        arr[:, :, i] = (c_in[i] * (1 - light) + c_out[i] * light)
    arr[:, :, 3] = np.clip(alpha * 255, 0, 255)
    return Image.fromarray(arr.astype(np.uint8), "RGBA")


def make_foreground():
    layer = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    cx, cy = S // 2, S // 2
    R = 258

    # outer bloom
    glow = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    gd = ImageDraw.Draw(glow)
    gd.ellipse((cx - R - 34, cy - R - 34, cx + R + 34, cy + R + 34),
               fill=(60, 170, 255, 85))
    glow = glow.filter(ImageFilter.GaussianBlur(56))
    layer.alpha_composite(glow)

    # orb body
    orb = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    od = ImageDraw.Draw(orb)
    od.ellipse((cx - R, cy - R, cx + R, cy + R), fill=(132, 200, 255, 62))

    # tinted refraction gradient clipped to the orb
    grad = vertical_gradient((S, S), (188, 231, 255, 115), (18, 78, 178, 150))
    om = Image.new("L", (S, S), 0)
    ImageDraw.Draw(om).ellipse((cx - R, cy - R, cx + R, cy + R), fill=255)
    orb = Image.composite(Image.alpha_composite(orb, grad), orb, om)
    # deep lower shade
    shade = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(shade).ellipse((cx - R, cy + 30, cx + R, cy + R + 90),
                                  fill=(1, 7, 22, 135))
    shade = shade.filter(ImageFilter.GaussianBlur(45))
    shade = Image.composite(shade, Image.new("RGBA", (S, S), (0, 0, 0, 0)), om)
    orb.alpha_composite(shade)
    # top-left specular
    spec = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(spec).ellipse((cx - 205, cy - 232, cx + 25, cy - 115),
                                 fill=(255, 255, 255, 130))
    spec = spec.filter(ImageFilter.GaussianBlur(22))
    spec = Image.composite(spec, Image.new("RGBA", (S, S), (0, 0, 0, 0)), om)
    orb.alpha_composite(spec)
    # inner rim glow
    rim = ring_gradient((S, S), (cx, cy), R - 6, 10, (225, 247, 255), (90, 170, 255))
    orb.alpha_composite(rim)
    # outer rim
    rim2 = ring_gradient((S, S), (cx, cy), R - 1, 9, (255, 255, 255), (132, 216, 255))
    orb.alpha_composite(rim2)
    layer.alpha_composite(orb)

    # car (front view)
    car = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    cd = ImageDraw.Draw(car)
    # soft shadow under car
    sh = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(sh).ellipse((330, 660, 694, 726), fill=(0, 6, 18, 120))
    sh = sh.filter(ImageFilter.GaussianBlur(18))
    car.alpha_composite(sh)

    # wheels
    for wx in (398, 626):
        cd.ellipse((wx - 56, 585, wx + 56, 697), fill=(5, 13, 27, 245))
        cd.ellipse((wx - 30, 601, wx + 30, 661), fill=(98, 149, 208, 225))
        cd.ellipse((wx - 16, 615, wx + 16, 647), fill=(8, 22, 42, 255))

    # body
    body = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    bd = ImageDraw.Draw(body)
    bd.rounded_rectangle((300, 455, 724, 618), radius=66,
                         fill=(238, 247, 255, 245))
    # body bottom shade
    shade_b = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(shade_b).rounded_rectangle((300, 540, 724, 620), radius=60,
                                              fill=(120, 178, 255, 85))
    shade_b = shade_b.filter(ImageFilter.GaussianBlur(1))
    body.alpha_composite(shade_b)

    # roof / cabin
    roof = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    rd = ImageDraw.Draw(roof)
    rd.rounded_rectangle((372, 340, 652, 510), radius=88,
                         fill=(246, 251, 255, 248))
    rd.rounded_rectangle((412, 379, 612, 474), radius=33,
                         fill=(9, 30, 64, 242))
    # windshield diagonal reflection
    refl = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(refl).polygon([(434, 470), (498, 386), (552, 386), (488, 470)],
                                 fill=(150, 220, 255, 46))
    refl = refl.filter(ImageFilter.GaussianBlur(2))
    roof.alpha_composite(refl)
    body.alpha_composite(roof)

    # grille and headlights
    gd2 = ImageDraw.Draw(body)
    gd2.rounded_rectangle((420, 548, 604, 574), radius=13, fill=(12, 31, 57, 200))
    for lx in (342, 682):
        gd2.rounded_rectangle((lx - 32, 512, lx + 32, 544), radius=16,
                              fill=(198, 247, 255, 245))
        glow2 = Image.new("RGBA", (S, S), (0, 0, 0, 0))
        ImageDraw.Draw(glow2).rounded_rectangle((lx - 38, 506, lx + 38, 550),
                                                radius=20,
                                                fill=(100, 220, 255, 120))
        glow2 = glow2.filter(ImageFilter.GaussianBlur(12))
        body.alpha_composite(glow2)
    # small cyan center marker
    gd2.rounded_rectangle((496, 554, 528, 568), radius=7, fill=(80, 225, 255, 235))

    car.alpha_composite(body)
    layer.alpha_composite(car)

    # tiny status LED on rim
    led = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(led).ellipse((cx + 176, cy + 150, cx + 214, cy + 188),
                                fill=(74, 255, 200, 235))
    led = led.filter(ImageFilter.GaussianBlur(1))
    layer.alpha_composite(led)
    return layer


def monochrome_from(fg):
    arr = np.array(fg)
    alpha = arr[:, :, 3]
    out = np.zeros_like(arr)
    out[:, :, 0] = 255
    out[:, :, 1] = 255
    out[:, :, 2] = 255
    out[:, :, 3] = alpha
    return Image.fromarray(out, "RGBA")


def make_legacy(bg, fg, circle=False):
    comp = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    # use a slightly inset background so the icon has an edge
    bgm = bg.copy()
    comp.alpha_composite(bgm)
    comp.alpha_composite(fg)
    # rim
    rim = ring_gradient((S, S), (S / 2, S / 2), (S - 22) / 2, 14,
                        (255, 255, 255), (140, 220, 255))
    # Note: ring is circular; for rounded-square legacy just use border via mask
    m = rounded_mask((S, S), 228, circle)
    comp.putalpha(m)
    # rounded/circle outline
    edge = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ed = ImageDraw.Draw(edge)
    if circle:
        ed.ellipse((10, 10, S - 11, S - 11), outline=(255, 255, 255, 95), width=7)
    else:
        ed.rounded_rectangle((10, 10, S - 11, S - 11), radius=222,
                             outline=(255, 255, 255, 95), width=7)
    comp.alpha_composite(edge)
    return comp


def main():
    os.makedirs(OUT, exist_ok=True)
    bg = make_background()
    fg = make_foreground()
    mono = monochrome_from(fg)
    legacy = make_legacy(bg, fg, False)
    legacy_round = make_legacy(bg, fg, True)

    # Adaptive icon PNG layers (108dp -> 432px at xxxhdpi).
    adaptive = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
    legacy_sizes = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}
    for d, sz in adaptive.items():
        dirp = os.path.join(OUT, f"mipmap-{d}")
        os.makedirs(dirp, exist_ok=True)
        bg.resize((sz, sz), Image.LANCZOS).save(os.path.join(dirp, "ic_launcher_background.png"))
        fg.resize((sz, sz), Image.LANCZOS).save(os.path.join(dirp, "ic_launcher_foreground.png"))
        mono.resize((sz, sz), Image.LANCZOS).save(os.path.join(dirp, "ic_launcher_monochrome.png"))
        lsz = legacy_sizes[d]
        legacy.resize((lsz, lsz), Image.LANCZOS).save(os.path.join(dirp, "ic_launcher.png"))
        legacy_round.resize((lsz, lsz), Image.LANCZOS).save(os.path.join(dirp, "ic_launcher_round.png"))

    anydpi = os.path.join(OUT, "mipmap-anydpi-v26")
    os.makedirs(anydpi, exist_ok=True)
    xml = '''<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@mipmap/ic_launcher_background"/>
    <foreground android:drawable="@mipmap/ic_launcher_foreground"/>
    <monochrome android:drawable="@mipmap/ic_launcher_monochrome"/>
</adaptive-icon>
'''
    for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
        with open(os.path.join(anydpi, name), "w", encoding="utf-8") as f:
            f.write(xml)

    preview = legacy.copy().resize((512, 512), Image.LANCZOS)
    preview.save(os.path.join(os.path.dirname(OUT), "icon-preview.png"))
    print("icon resources written to", OUT)


if __name__ == "__main__":
    main()
