# -*- coding: utf-8 -*-
"""R7 夹具生成器（2026-12-07）

产出两个夹具，全部只写 assets/replay/，不改任何既有夹具：

1) netdisk-overlay-skip.json
   - 基底是 R5 真机抓的 com.baidu.netdisk 开屏树（219 节点 / 52 可点）。
   - 在最后一个 d<=3 的容器后面追加一层「无特征浮层 + 可点『跳过 5』」，
     模拟「首页已经铺开、浮层广告与跳过键晚一步才进树」的真实形态。
   - 用途：R7 之前应当被判「已是应用主界面」而停扫（漏判复现）；
           R7 之后应当点中「跳过 5」。

2) homepage-dense-noskip.json
   - 合成的一屏外卖首页：45 个可点卡片 + 5 个底部 tab，没有任何跳过键。
   - 用途：阴性对照。R7 放宽停扫之后，这种真主界面仍然必须零动作、准时收工。
"""
import json
import os

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.normpath(os.path.join(HERE, "..", "app", "src", "main", "assets", "replay"))


def load(name):
    with open(os.path.join(ASSETS, name), "r", encoding="utf-8") as f:
        return json.load(f)


def dump(obj, name):
    path = os.path.join(ASSETS, name)
    # 与既有夹具同样的风格：一个节点一行，缩进 2 空格包外层。
    lines = ['{']
    for k in ("name", "pkg", "screen", "hasSkip"):
        lines.append("  %s: %s," % (json.dumps(k), json.dumps(obj[k], ensure_ascii=False).replace("[", "[").replace("],", "],")))
    lines.append('  "nodes": [')
    nodes = obj["nodes"]
    for i, n in enumerate(nodes):
        tail = "," if i < len(nodes) - 1 else ""
        lines.append("    " + json.dumps(n, ensure_ascii=False, separators=(",", ":")) + tail)
    lines.append("  ]")
    lines.append("}")
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines) + "\n")
    print("wrote %s (%d nodes)" % (path, len(nodes)))


def build_netdisk_overlay():
    src = load("netdisk.json")
    nodes = list(src["nodes"])
    # 主树 = 网盘首页原样（hasSkip=False），保住 52 可交互这个关键数字。
    dump({
        "name": "netdisk-overlay-skip",
        "pkg": src["pkg"],
        "screen": src["screen"],
        "hasSkip": False,
        "nodes": nodes,
    }, "netdisk-overlay-skip.json")

    # 浮层单独一份 part2：回放页先铺主树，4000ms 后才把跳过键直接挂到 root。
    # 之前把浮层混进主树，DFS 建树时栈顶会被后续节点覆盖，跳过键立刻可点，
    # 完全复现不出「首页已亮、跳过键迟到」（R7 排查踩过这个坑，见交接 §9.0）。
    overlay = [
        {"c": "TextView", "r": [1138, 182, 1373, 284], "i": "tv_skip", "t": "跳过 5", "k": True},
        {"c": "ImageView", "r": [0, 400, 1440, 2600], "i": "iv_ad_poster"},
    ]
    with open(os.path.join(ASSETS, "netdisk-overlay-skip.part2.json"), "w", encoding="utf-8") as f:
        json.dump(overlay, f, ensure_ascii=False, indent=2)


def build_homepage_dense():
    nodes = [
        {"d": 1, "c": "FrameLayout", "r": [0, 0, 1440, 3130], "i": "root"},
        {"d": 2, "c": "LinearLayout", "r": [0, 0, 1440, 260], "i": "title_bar"},
        {"d": 3, "c": "TextView", "r": [60, 90, 400, 200], "i": "tv_city", "t": "北京"},
        {"d": 3, "c": "EditText", "r": [420, 70, 1100, 220], "i": "et_search", "t": "搜索商家", "k": True},
        {"d": 3, "c": "ImageView", "r": [1200, 80, 1380, 220], "i": "iv_msg", "k": True},
        {"d": 2, "c": "ScrollView", "r": [0, 260, 1440, 2820], "i": "sv_feed"},
        {"d": 3, "c": "LinearLayout", "r": [0, 260, 1440, 2820], "i": "ll_feed"},
    ]
    # 45 个可点卡片：3 列 × 15 行。
    for row in range(15):
        y = 280 + row * 168
        for col in range(3):
            x = 20 + col * 470
            card_id = "card_%d_%d" % (row, col)
            nodes.append({"d": 4, "c": "FrameLayout", "r": [x, y, x + 440, y + 150], "i": card_id, "k": True})
            nodes.append({"d": 5, "c": "TextView", "r": [x + 16, y + 20, x + 420, y + 90], "i": card_id + "_name",
                          "t": "附近商家 %d" % (row * 3 + col + 1)})
            nodes.append({"d": 5, "c": "TextView", "r": [x + 16, y + 96, x + 420, y + 140], "i": card_id + "_meta",
                          "t": "月售 %d 单" % (row + 1)})
    # 底部 5 个 tab
    nodes.append({"d": 2, "c": "LinearLayout", "r": [0, 2820, 1440, 3130], "i": "bottom_tabs"})
    for i, name in enumerate(["首页", "附近", "订单", "购物车", "我的"]):
        x = i * 288
        nodes.append({"d": 3, "c": "TextView", "r": [x, 2850, x + 288, 3100], "i": "tab_%d" % i,
                      "t": name, "k": True})
    dump({
        "name": "homepage-dense-noskip",
        "pkg": "com.sankuai.meituan.takeoutnew",
        "screen": [1440, 3200],
        "hasSkip": False,
        "nodes": nodes,
    }, "homepage-dense-noskip.json")


def build_after_entry():
    """R10 夹具：进主界面 3.5 秒后，整屏插屏广告 + 跳过键才进树。

    与 netdisk-overlay-skip 的区别：那边是「首页 + 悬浮跳过键」，主树本身是开屏壳，
    几十个可点节点里带广告特征；这边主界面是**干净的应用首页**（12 个可点卡片 +
    4 个 tab，没有任何广告词/id），所以服务一定会先判「已是主界面」并停扫
    （R9 及以前：windowGaveUp=true 之后 CONTENT_CHANGED 唤醒被永久挡死 → 漏判）。
    R10 的哨兵模式应当在 3500ms 浮层进树时被热信号或内容变化唤醒，点中「跳过 3」。

    浮层用节点级 at=3500 挂载（不是 part2 的固定 4000ms），这样一条夹具就能
    同时验证「收工后唤醒」和「休眠期自定义/跳过词评估」。
    """
    nodes = [
        {"d": 1, "c": "FrameLayout", "r": [0, 0, 1440, 3200], "i": "root"},
        {"d": 2, "c": "LinearLayout", "r": [0, 0, 1440, 240], "i": "title_bar"},
        {"d": 3, "c": "TextView", "r": [40, 80, 360, 200], "i": "tv_brand", "t": "今日头条"},
        {"d": 3, "c": "EditText", "r": [400, 70, 1120, 210], "i": "et_search", "t": "搜你想看的", "k": True},
        {"d": 3, "c": "ImageView", "r": [1180, 70, 1360, 210], "i": "iv_avatar", "k": True},
        {"d": 2, "c": "HorizontalScrollView", "r": [0, 240, 1440, 400], "i": "hs_channels"},
        {"d": 3, "c": "LinearLayout", "r": [0, 240, 1440, 400], "i": "ll_channels"},
    ]
    for i, name in enumerate(["推荐", "热点", "视频", "财经", "科技", "体育"]):
        x = 20 + i * 236
        nodes.append({"d": 4, "c": "TextView", "r": [x, 260, x + 220, 380], "i": "ch_%d" % i,
                      "t": name, "k": True})
    nodes.append({"d": 2, "c": "ScrollView", "r": [0, 400, 1440, 2900], "i": "sv_feed"})
    nodes.append({"d": 3, "c": "LinearLayout", "r": [0, 400, 1440, 2900], "i": "ll_feed"})
    for row in range(4):
        y = 420 + row * 600
        nodes.append({"d": 4, "c": "LinearLayout", "r": [0, y, 1440, y + 560], "i": "feed_%d" % row, "k": True})
        nodes.append({"d": 5, "c": "TextView", "r": [40, y + 30, 1400, y + 150], "i": "feed_%d_title" % row,
                      "t": "今日要闻 %d：本地天气与出行提示" % (row + 1)})
        nodes.append({"d": 5, "c": "ImageView", "r": [40, y + 170, 700, y + 520], "i": "feed_%d_pic" % row})
        nodes.append({"d": 5, "c": "TextView", "r": [740, y + 170, 1400, y + 520], "i": "feed_%d_desc" % row,
                      "t": "评论区 %d 条" % (row * 7 + 3)})
    nodes.append({"d": 2, "c": "LinearLayout", "r": [0, 2900, 1440, 3200], "i": "bottom_tabs"})
    for i, name in enumerate(["首页", "视频", "关注", "我的"]):
        x = i * 360
        nodes.append({"d": 3, "c": "TextView", "r": [x, 2930, x + 360, 3170], "i": "tab_%d" % i,
                      "t": name, "k": True})
    # 3500ms 才进树的整屏插屏：容器无文字、只有「广告」描述 + ad_container id，
    # 跳过键在右上角，两者同时挂载（postDelayed 同延迟按 FIFO，容器先 attach）。
    nodes.append({"d": 1, "c": "FrameLayout", "r": [0, 0, 1440, 3200], "i": "ad_container",
                  "s": "广告", "at": 3500})
    nodes.append({"d": 2, "c": "TextView", "r": [1150, 240, 1350, 330], "i": "tv_skip",
                  "t": "跳过 3", "k": True, "at": 3500})
    dump({
        "name": "after-entry-interstitial",
        "pkg": "com.ss.android.article.news",
        "screen": [1440, 3200],
        "hasSkip": True,
        "nodes": nodes,
    }, "after-entry-interstitial.json")


if __name__ == "__main__":
    build_netdisk_overlay()
    build_homepage_dense()
    build_after_entry()
