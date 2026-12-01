# -*- coding: utf-8 -*-
"""
生成插件图标位图（Marketplace 列表 / 商店页用）。

设计：深蓝圆角底 + 打开的书 + 橙色 </>，和 pluginIcon.svg 同款。
用 4 倍超采样再缩到 128，边缘更干净。
"""
import os
from PIL import Image, ImageDraw

S = 4                 # 超采样倍数
W = 40 * S            # 内部画布 160x160
OUT = "docs"


def p(x, y):
    return (x * S, y * S)


def rounded_bg():
    grad = Image.new("RGB", (W, W))
    gd = ImageDraw.Draw(grad)
    for y in range(W):
        t = y / (W - 1)
        r = int(0x3B + (0x1F - 0x3B) * t)
        g = int(0x5C + (0x2D - 0x5C) * t)
        b = int(0x99 + (0x4A - 0x99) * t)
        gd.line([(0, y), (W, y)], fill=(r, g, b))

    mask = Image.new("L", (W, W), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, W - 1, W - 1], radius=9 * S, fill=255)

    bg = Image.new("RGBA", (W, W), (0, 0, 0, 0))
    bg.paste(grad, (0, 0), mask)
    return bg


def main():
    os.makedirs(OUT, exist_ok=True)
    img = rounded_bg()
    d = ImageDraw.Draw(img)

    # 打开的书
    d.polygon([p(7.5, 12.2), p(19, 14.8), p(19, 29.8), p(7.5, 27.2)], fill="#F2F6FC")
    d.polygon([p(32.5, 12.2), p(21, 14.8), p(21, 29.8), p(32.5, 27.2)], fill="#C3D2E8")
    d.line([p(19, 14.8), p(19, 29.8)], fill="#8CA3C6", width=max(1, int(0.7 * S)))

    def seg(x1, y1, x2, y2, color, w):
        d.line([p(x1, y1), p(x2, y2)], fill=color, width=max(1, int(w * S)))

    # 左页文字
    seg(10.6, 17.4, 16.4, 18.3, "#8CA3C6", 1)
    seg(10.6, 20.9, 16.4, 21.8, "#8CA3C6", 1)
    seg(10.6, 24.4, 14.2, 25.0, "#8CA3C6", 1)

    # 右页文字
    seg(23.6, 18.3, 29.4, 17.4, "#7E93B5", 1)
    seg(23.6, 21.8, 29.4, 20.9, "#7E93B5", 1)

    # 橙色 </>：三段折线，圆头
    orange = "#F0A93B"
    lw = 1.15
    d.line([p(23.4, 23.9), p(21.6, 25.8), p(23.4, 27.7)],
           fill=orange, width=max(1, int(lw * S)), joint="curve")
    d.line([p(28.6, 23.9), p(30.4, 25.8), p(28.6, 27.7)],
           fill=orange, width=max(1, int(lw * S)), joint="curve")
    seg(26.5, 23.3, 25.5, 28.3, orange, lw)

    for size in (128, 512):
        out = img.resize((size, size), Image.LANCZOS)
        path = os.path.join(OUT, f"plugin-icon-{size}.png")
        out.save(path, "PNG")
        print("wrote", path, out.size)


if __name__ == "__main__":
    main()
