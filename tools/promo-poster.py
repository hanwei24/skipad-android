# 跳跳 SkipAd · 产品介绍图（v1.21.14）
#
# 主线：装好 → 开权限 → 真的跳过 → 万一跳不过怎么办（自检 → 模拟 → 反馈）
# 全部用真机截图，纯 PIL 绘制，中文精确。
import os
from PIL import Image, ImageDraw, ImageFont, ImageFilter

W = 1080
BASE = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DIAG = os.path.join(BASE, "diag")   # 截图素材放在工作区 diag/ 下
OUT_DIR = os.path.join(os.path.dirname(__file__), "..", "docs", "images")
OUT = os.path.join(OUT_DIR, "poster-竖版.png")

FONT_B = r"C:\Windows\Fonts\msyhbd.ttc"
FONT_R = r"C:\Windows\Fonts\msyh.ttc"

BG_TOP = (17, 20, 42)
BG_BOT = (40, 29, 66)
WHITE = (255, 255, 255)
SOFT = (190, 200, 228)
DIM = (138, 149, 182)
OK = (52, 211, 153)
WARN = (251, 191, 36)


def F(p, s):
    return ImageFont.truetype(p, s)


def vgrad(size, top, bottom):
    w, h = size
    img = Image.new("RGB", (1, h))
    d = ImageDraw.Draw(img)
    for y in range(h):
        t = y / max(1, h - 1)
        d.point((0, y), tuple(int(top[i] + (bottom[i] - top[i]) * t) for i in range(3)))
    return img.resize((w, h))


def rounded(img, r):
    m = Image.new("L", img.size, 0)
    ImageDraw.Draw(m).rounded_rectangle([0, 0, img.size[0] - 1, img.size[1] - 1], r, fill=255)
    o = img.convert("RGBA")
    o.putalpha(m)
    return o


def shot(canvas, path, x, y, w, h, r=24, bottom_crop=False):
    im = Image.open(path).convert("RGB")
    im = im.resize((w, int(im.height * w / im.width)), Image.LANCZOS)
    if im.height > h:
        t = im.height - h if bottom_crop else 0
        im = im.crop((0, t, w, t + h))
    elif im.height < h:
        pad = Image.new("RGB", (w, h), (250, 250, 252))
        pad.paste(im, (0, 0))
        im = pad
    card = rounded(im, r)
    sh = Image.new("RGBA", (card.width + 32, card.height + 32), (0, 0, 0, 0))
    ImageDraw.Draw(sh).rounded_rectangle([16, 20, sh.width - 16, sh.height - 16], r, fill=(0, 0, 0, 140))
    canvas.alpha_composite(sh.filter(ImageFilter.GaussianBlur(11)), (x - 16, y - 16))
    canvas.alpha_composite(card, (x, y))
    ImageDraw.Draw(canvas, "RGBA").rounded_rectangle(
        [x, y, x + w - 1, y + h - 1], r, outline=(255, 255, 255, 55), width=2)


# (编号, 标题, 正文行, 截图, 底部裁切)
STEPS = [
    ("01", "装好先花一分钟看明白",
     ["它到底怎么工作：监听窗口 → 只读这一屏", "的控件文字 → 三级证据判断是不是广告 →",
      "需要时才点一下。不截屏、不读内容、", "不联网。原理摆明面上，不用猜。"],
     "shot-guide.png", False),
    ("02", "开一个权限，之后不用管",
     ["只申请无障碍服务。开好就显示「运行中」，", "并给出官方签名指纹 —— 装的是不是原版，",
      "自己一眼能核对。后台常驻实测只占 0.34% CPU，", "一天多耗电不到 1%，比它跳掉的广告省得多。"],
     "final-home.png", False),
    ("03", "跳过就是跳过了",
     ["打开任何一个带开屏广告的应用，跳过键", "一出现就点掉，底部给一句「成功跳过」。"],
     "shot-bubble-4300.png", True),
    ("04", "万一没跳过去，先自检",
     ["点「设备自检」逐项过一遍：签名、无障碍、", "服务能力、动画速度、电池优化、屏幕锚点、",
      "开关、阈值、记忆、失败记录。每项都给", "实测值，出问题还告诉你怎么办。"],
     "ui-diagnose.png", False),
    ("05", "还能逐类模拟，再不行就走反馈",
     ["六种广告形态各跑一遍，哪类能跳哪类不能", "一目了然。真有问题，一键把诊断数据打成",
      "文件发出来 —— 由你决定发给谁，", "应用自己永远不联网。"],
     "ui-sim-cases.png", False),
]


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    step_h = 566
    H = 400 + len(STEPS) * step_h + 250
    canvas = vgrad((W, H), BG_TOP, BG_BOT).convert("RGBA")

    d = ImageDraw.Draw(canvas, "RGBA")
    for cx, cy, r, col in [(170, 240, 340, (61, 107, 255, 42)),
                           (960, 420, 290, (124, 92, 255, 36)),
                           (540, int(H * 0.55), 430, (60, 70, 150, 26)),
                           (200, H - 320, 300, (124, 92, 255, 22))]:
        g = Image.new("RGBA", (r * 2, r * 2), (0, 0, 0, 0))
        ImageDraw.Draw(g).ellipse([0, 0, r * 2, r * 2], fill=col)
        canvas.alpha_composite(g.filter(ImageFilter.GaussianBlur(78)), (cx - r, cy - r))

    # 品牌
    logo = Image.new("RGBA", (300, 190), (0, 0, 0, 0))
    ld = ImageDraw.Draw(logo)
    for i, ww in enumerate([80, 100, 68]):
        yy = 66 + i * 26
        ld.rounded_rectangle([10, yy, 10 + ww, yy + 10], 5, fill=(255, 255, 255, 255))
    ld.line([(150, 46), (196, 95), (150, 144)], fill=(255, 255, 255, 255), width=17, joint="curve")
    ld.line([(206, 46), (252, 95), (206, 144)], fill=(255, 255, 255, 255), width=17, joint="curve")
    canvas.alpha_composite(logo.resize((232, 147), Image.LANCZOS), (int((W - 232) / 2), 52))

    t = "跳跳 SkipAd"
    d.text(((W - d.textlength(t, font=F(FONT_B, 64))) / 2, 202), t, font=F(FONT_B, 64), fill=WHITE)
    s = "从装上，到真的跳过广告"
    d.text(((W - d.textlength(s, font=F(FONT_R, 28))) / 2, 284), s, font=F(FONT_R, 28), fill=SOFT)

    chips = ["无网络权限", "不 Root", "耗电 <1%/天", "开源 MIT"]
    cf = F(FONT_R, 22)
    gap, padx = 12, 20
    ws = [d.textlength(c, font=cf) + padx * 2 for c in chips]
    total = sum(ws) + gap * (len(chips) - 1)
    x = (W - total) / 2
    for c, cw in zip(chips, ws):
        d.rounded_rectangle([x, 336, x + cw, 336 + 42], 21, fill=(88, 122, 255, 60),
                            outline=(150, 178, 255, 120), width=1)
        d.text((x + padx, 344), c, font=cf, fill=(240, 244, 255))
        x += cw + gap

    bf = F(FONT_R, 20)
    nf = F(FONT_B, 22)
    top = 412
    for i, (num, title, lines, path, bc) in enumerate(STEPS):
        y = top + i * step_h

        d.ellipse([76, y + 4, 124, y + 52], fill=(88, 122, 255, 72),
                  outline=(150, 178, 255, 130), width=2)
        d.text((100 - d.textlength(num, font=nf) / 2, y + 13), num, font=nf, fill=WHITE)
        d.text((140, y), title, font=F(FONT_B, 31), fill=WHITE)

        ty = y + 58
        for line in lines:
            d.text((76, ty), line, font=bf, fill=DIM)
            ty += 31

        p = os.path.join(DIAG, path)
        if os.path.exists(p):
            shot(canvas, p, 632, y - 6, 348, 470, bottom_crop=bc)

        if i < len(STEPS) - 1:
            d.line([(76, y + step_h - 34), (W - 76, y + step_h - 34)], fill=(255, 255, 255, 26), width=1)

    # 底部
    by = top + len(STEPS) * step_h + 4
    d.rounded_rectangle([60, by, W - 60, by + 206], 24, fill=(88, 122, 255, 40),
                        outline=(150, 178, 255, 110), width=1)
    kf = F(FONT_R, 20)
    d.text((92, by + 24), "官方指纹", font=kf, fill=(176, 190, 226))
    d.text((196, by + 20), "A08A35DC", font=F(FONT_B, 23), fill=(126, 226, 170))
    d.text((92, by + 70), "更新地址", font=kf, fill=(176, 190, 226))
    d.text((196, by + 68), "pan.baidu.com/s/5RzgMDzvJR_Lbo6vcKj0U6g", font=F(FONT_R, 18), fill=(226, 232, 250))
    d.text((92, by + 116), "联系作者", font=kf, fill=(176, 190, 226))
    d.text((196, by + 114), "2163629788@qq.com", font=F(FONT_R, 18), fill=(226, 232, 250))
    d.text((92, by + 160), "github.com/hanwei24/skipad-android", font=F(FONT_R, 17), fill=(150, 170, 210))

    canvas.convert("RGB").save(OUT, "PNG", optimize=True)
    print("saved:", OUT, canvas.size, os.path.getsize(OUT) // 1024, "KB")


if __name__ == "__main__":
    main()
