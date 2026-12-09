"""
HyperStatus 图标生成器 v2
构图：顶部一条状态栏细线（右端带一个通知点）+ 底部一条手势胶囊
配色：深绿渐变底 + 亮绿品牌色
"""
import os
from PIL import Image, ImageDraw, ImageFilter

OUT = r'D:\Turbo4Pro\hidepill-v2\app\src\main\res'
BASE = 192

BG_TOP = (12, 38, 28)      # 更深的绿
BG_BOTTOM = (22, 56, 39)
ACCENT = (58, 202, 104)    # #3ACA68
ACCENT_DARK = (26, 120, 60)
WHITE = (255, 255, 255)


def lerp(a, b, t):
    return tuple(int(a[i] + (b[i] - a[i]) * t) for i in range(3))


def draw_icon(size, rounded=True, with_bg=True):
    S = size
    img = Image.new('RGBA', (S, S), (0, 0, 0, 0))

    # ---------- 背景 ----------
    if with_bg:
        grad = Image.new('RGB', (1, S))
        gd = ImageDraw.Draw(grad)
        for y in range(S):
            gd.point((0, y), lerp(BG_TOP, BG_BOTTOM, y / max(1, S - 1)))
        grad = grad.resize((S, S))

        mask = Image.new('L', (S, S), 0)
        md = ImageDraw.Draw(mask)
        r = int(S * 0.235)
        md.rounded_rectangle([0, 0, S - 1, S - 1], radius=r, fill=255)
        img.paste(grad, (0, 0), mask)

        # 左上角柔光，增加层次
        halo = Image.new('RGBA', (S, S), (0, 0, 0, 0))
        hd = ImageDraw.Draw(halo)
        hr = int(S * 0.62)
        hd.ellipse([-hr * 0.45, -hr * 0.62, hr * 0.55, hr * 0.38],
                   fill=ACCENT + (46,))
        halo = halo.filter(ImageFilter.GaussianBlur(radius=S * 0.10))
        halo.putalpha(Image.composite(halo.getchannel('A'),
                                      Image.new('L', (S, S), 0), mask))
        img = Image.alpha_composite(img, halo)

    d = ImageDraw.Draw(img)

    # ---------- 顶部状态栏：一条细线 + 右端通知点 ----------
    bar_w = 0.36 * S
    bar_h = 0.026 * S
    bar_x = 0.155 * S
    bar_y = 0.275 * S
    d.rounded_rectangle(
        [bar_x, bar_y, bar_x + bar_w, bar_y + bar_h],
        radius=bar_h / 2,
        fill=(255, 255, 255, 150),
    )
    # 右上通知点
    dot_r = 0.042 * S
    dot_cx = bar_x + bar_w + 0.075 * S
    dot_cy = bar_y + bar_h / 2
    d.ellipse(
        [dot_cx - dot_r, dot_cy - dot_r, dot_cx + dot_r, dot_cy + dot_r],
        fill=ACCENT,
    )

    # ---------- 底部手势胶囊：带发光 ----------
    pill_w = 0.54 * S
    pill_h = 0.080 * S
    pill_x = (S - pill_w) / 2
    pill_y = 0.590 * S
    pill_box = [pill_x, pill_y, pill_x + pill_w, pill_y + pill_h]

    glow = Image.new('RGBA', (S, S), (0, 0, 0, 0))
    gd2 = ImageDraw.Draw(glow)
    gd2.rounded_rectangle(pill_box, radius=pill_h / 2, fill=ACCENT + (150,))
    glow = glow.filter(ImageFilter.GaussianBlur(radius=S * 0.055))
    img = Image.alpha_composite(img, glow)

    d = ImageDraw.Draw(img)
    # 胶囊本体：竖向从亮绿到白
    pill_mask = Image.new('L', (S, S), 0)
    pm = ImageDraw.Draw(pill_mask)
    pm.rounded_rectangle(pill_box, radius=pill_h / 2, fill=255)

    pill_grad = Image.new('RGB', (1, S))
    pg = ImageDraw.Draw(pill_grad)
    for y in range(S):
        t = y / max(1, S - 1)
        pg.point((0, y), lerp(ACCENT, WHITE, t))
    pill_grad = pill_grad.resize((S, S))
    img.paste(pill_grad, (0, 0), pill_mask)

    return img


DENSITIES = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}

for name, px in DENSITIES.items():
    folder = os.path.join(OUT, 'mipmap-' + name)
    os.makedirs(folder, exist_ok=True)
    icon = draw_icon(px)
    icon.save(os.path.join(folder, 'ic_launcher.png'))
    icon.save(os.path.join(folder, 'ic_launcher_round.png'))
    print('  ic_launcher %-8s %d' % (name, px))

# Adaptive 前景：透明底，缩到安全区 66/108
for name, px in DENSITIES.items():
    folder = os.path.join(OUT, 'mipmap-' + name)
    fg_px = int(px * 108 / 48)
    inner = draw_icon(int(fg_px * 66 / 108), rounded=False, with_bg=False)
    canvas = Image.new('RGBA', (fg_px, fg_px), (0, 0, 0, 0))
    off = (fg_px - inner.width) // 2
    canvas.paste(inner, (off, off), inner)
    canvas.save(os.path.join(folder, 'ic_launcher_foreground.png'))
    print('  foreground %-8s %d' % (name, fg_px))

# Adaptive 背景渐变
drawable_dir = os.path.join(OUT, 'drawable')
os.makedirs(drawable_dir, exist_ok=True)
with open(os.path.join(drawable_dir, 'ic_launcher_background.xml'),
          'w', encoding='utf-8', newline='\n') as f:
    f.write("""<?xml version="1.0" encoding="utf-8"?>
<shape xmlns:android="http://schemas.android.com/apk/res/android"
    android:shape="rectangle">
    <gradient
        android:angle="270"
        android:startColor="#0C261C"
        android:endColor="#163827"
        android:type="linear" />
</shape>
""")
print('  drawable/ic_launcher_background.xml')
print('done')
