import os
from PIL import Image, ImageDraw

BASE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "res")

SIZES = {
    "mipmap-mdpi": 48,
    "mipmap-hdpi": 72,
    "mipmap-xhdpi": 96,
    "mipmap-xxhdpi": 144,
    "mipmap-xxxhdpi": 192,
}

BRAND = (77, 107, 254, 255)
WHITE = (255, 255, 255, 255)


def rounded_rect(draw, box, radius, fill):
    draw.rounded_rectangle(box, radius=radius, fill=fill)


def draw_bars(img, size, inset_ratio=0.0):
    """在透明/已有底图上画五根声波竖条"""
    d = ImageDraw.Draw(img)
    cx, cy = size / 2, size / 2
    bar_w = size * 0.072
    gap = size * 0.052
    heights = [0.24, 0.44, 0.62, 0.44, 0.24]
    total = len(heights) * bar_w + (len(heights) - 1) * gap
    x = cx - total / 2
    r = bar_w / 2
    for h in heights:
        bh = size * h
        d.rounded_rectangle(
            [x, cy - bh / 2, x + bar_w, cy + bh / 2],
            radius=r,
            fill=WHITE,
        )
        x += bar_w + gap


def make_square(size):
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    rounded_rect(d, [0, 0, size - 1, size - 1], radius=size * 0.22, fill=BRAND)
    draw_bars(img, size)
    return img


def make_round(size):
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.ellipse([0, 0, size - 1, size - 1], fill=BRAND)
    draw_bars(img, size)
    return img


def make_foreground(size):
    """自适应图标前景：内容只占中间 60%，避免被系统裁掉"""
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    inner = int(size * 0.58)
    layer = Image.new("RGBA", (inner, inner), (0, 0, 0, 0))
    draw_bars(layer, inner)
    off = (size - inner) // 2
    img.paste(layer, (off, off), layer)
    return img


for folder, size in SIZES.items():
    out = os.path.join(BASE, folder)
    os.makedirs(out, exist_ok=True)
    make_square(size).save(os.path.join(out, "ic_launcher.png"))
    make_round(size).save(os.path.join(out, "ic_launcher_round.png"))
    # 自适应图标要求前景/背景为 108dp 画布，这里按 1.5x 边长生成
    make_foreground(int(size * 1.5)).save(os.path.join(out, "ic_launcher_foreground.png"))

print("icons written")
