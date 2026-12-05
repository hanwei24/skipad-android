# tools —— 本机调试脚本

这些脚本是我自己排查「某个应用为什么跳不过」时用的，一并放进仓库方便复现。
它们**不是应用的一部分**，不参与构建，也不随 APK 发布。

前提：装了 [adb](https://developer.android.com/tools/adb)，并且开了 USB 调试。

---

## `a11y.ps1` —— 无障碍绑定管理

```powershell
powershell -ExecutionPolicy Bypass -File a11y.ps1 -Action status
powershell -ExecutionPolicy Bypass -File a11y.ps1 -Action ensure     # 没绑就绑，已绑就什么都不做
powershell -ExecutionPolicy Bypass -File a11y.ps1 -Action rebind     # 强制重绑
```

解决的是这个坑：**`am force-stop <包名>` 会把该包从
`enabled_accessibility_services` 里删掉**（覆盖安装也一样），于是服务不再工作。
而且「设置里的值还在」不等于「服务在跑」——脚本用
`dumpsys activity services <pkg>` 判断真实运行状态。

`-Pkg` 可以换包名，默认盯调试版（`com.littlesauce.skipad.dev`）。

---

## `stress-test.ps1` —— 重载压力测试

```powershell
powershell -ExecutionPolicy Bypass -File stress-test.ps1 -Rounds 3 -Pace fast     # 冒烟
powershell -ExecutionPolicy Bypass -File stress-test.ps1 -Rounds 10               # 全量
```

四段：靶子轮转（7 个 × N 轮，含 plain 阴性用例）→ 窗口事件风暴 → 服务被强停后自动重绑再复测
→ 真实应用冷启动。统计命中率、`MISCLICK` 数、崩溃、内存；失败会把当轮完整 logcat 落盘。

**默认不会改显示配置**。`-IncludeRotation`（强制横屏）和 `-IncludeResize`（改分辨率）
会让桌面重排图标，而重排结果写进 launcher 私有库、adb 改不回来——所以默认关闭，
要验这两项时脚本会先跑一次 `home-backup.ps1` 留底。

依赖调试版（`com.littlesauce.skipad.dev`）里的自测靶子页。

---

## `home-backup.ps1` —— 桌面布局存档

```powershell
powershell -ExecutionPolicy Bypass -File home-backup.ps1
```

逐页截桌面存到 `diag/home-backup/<时间>/`，并记下当时的 `wm size` / `wm density` / 旋转值。

**它只能留参照，不能自动恢复**——图标位置存在
`/data/data/com.miui.home/databases/launcher.db`，没有 root 读写不了；
`adb backup` 对系统 launcher 只产出空档，重启 Launcher 也没用（位置已落库）。
真要能一键恢复，用手机自带的「备份与重置 → 本地备份 → 系统数据 → 桌面」。

---


## `promo-poster.py` —— 产品介绍图生成

```bash
python tools/promo-poster.py
```

纯 PIL 程序化绘制，不依赖 AI 生图（中文和品牌几何必须精确、不能糊）。
素材取工作区 `diag/` 下的真机截图，产物写到 `发布-跳跳-vX.Y.Z/产品介绍-竖版.png`。

改文案或换截图时改脚本里的 `STEPS` 列表即可；字体用的是 Windows 自带的
微软雅黑（`msyhbd.ttc` / `msyh.ttc`），换系统需要改路径。
## `batch-test.ps1`

批量跑靶子页并汇总，早期版本，保留作参考。

---

## 说明

- 脚本默认的 adb 路径是作者机器的 `E:\abuild\sdk\platform-tools\adb.exe`，
  换机器用 `-Adb` 参数覆盖，或改文件里的默认值。
- 这些 `.ps1` 都存成 **UTF-8 with BOM**：Windows PowerShell 5.1 不带 BOM 时
  会按 GBK 读，中文注释会把语法搞坏。
