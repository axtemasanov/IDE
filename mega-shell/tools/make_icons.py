#!/usr/bin/env python3
"""Генерация иконок MEGA-IDE (PWA + иконки Android-обёртки).

Рисует геометрически, без шрифтов — поэтому чётко на любом размере.
Запуск: python3 tools/make_icons.py
"""
import os
from PIL import Image, ImageDraw

BG = (11, 14, 23, 255)        # #0b0e17
ACCENT = (99, 102, 241, 255)  # #6366f1
WHITE = (237, 242, 255, 255)
HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def icon(size, bleed=False):
    """bleed=True — полноэкранный фон для maskable-иконки (без прозрачных полей)."""
    S = size * 4  # рисуем крупно и уменьшаем — сглаживание
    img = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    pad = 0 if bleed else int(S * 0.06)
    radius = int(S * 0.24) if not bleed else 0
    d.rounded_rectangle([pad, pad, S - pad, S - pad], radius=radius, fill=BG)
    # внутренний акцентный квадрат
    inset = int(S * (0.30 if bleed else 0.24))
    d.rounded_rectangle([inset, inset, S - inset, S - inset],
                        radius=int(S * (0.16 if bleed else 0.12)), fill=ACCENT)
    # буква M линиями
    w = int(S * 0.055)
    top, bot = int(S * 0.40), int(S * 0.61)
    left, right = int(S * 0.38), int(S * 0.62)
    pts = [(left, bot), (left, top), (int(S * 0.50), int(S * 0.53)), (right, top), (right, bot)]
    d.line(pts, fill=WHITE, width=w, joint="curve")
    for p in ((left, bot), (right, bot)):
        d.ellipse([p[0] - w // 2, p[1] - w // 2, p[0] + w // 2, p[1] + w // 2], fill=WHITE)
    return img.resize((size, size), Image.LANCZOS)


def save(img, *parts):
    p = os.path.join(HERE, *parts)
    os.makedirs(os.path.dirname(p), exist_ok=True)
    img.save(p, "PNG", optimize=True)
    print(f"{os.path.relpath(p, HERE)}  {img.size[0]}x{img.size[1]}  {os.path.getsize(p)} b")


if __name__ == "__main__":
    res = os.path.join(HERE, "app", "src", "main", "res")
    static = os.path.join(os.path.dirname(HERE), "mega-ide", "static")
    for size in (192, 512):
        save(icon(size), os.path.join(static, f"icon-{size}.png"))
    save(icon(512, bleed=True), os.path.join(static, "icon-maskable-512.png"))
    for dpi, size in (("mdpi", 48), ("hdpi", 72), ("xhdpi", 96),
                      ("xxhdpi", 144), ("xxxhdpi", 192)):
        save(icon(size), os.path.join(res, f"mipmap-{dpi}", "ic_launcher.png"))
