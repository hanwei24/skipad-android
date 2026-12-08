# 自更新清单（v1.24.14 起）

这个目录里是两个 JSON，客户端每次「检查更新」只读一份，大约 200 字节：

| 文件 | 谁在用 | 指向 |
| --- | --- | --- |
| `latest-beta.json` | `online` 变体（包名 `com.qingkong.sky.online`） | 公测包 |
| `latest-sell.json` | `sellOnline` 变体（包名 `com.qingkong.flash.online`） | 售卖包 |

## 字段

```json
{
  "versionCode": 58,            // 必须 > 本机的 versionCode 才会提示
  "versionName": "1.24.13",     // 弹窗里显示
  "url": "https://…/x.apk",     // 直链，GitHub Release 资产
  "sha256": "…",                // 下完先算哈希，对不上就删掉不装
  "notes": "更新说明"
}
```

`versionCode` 填 0 或比本机小 → 客户端判定「已是最新」，不会弹窗。

## 为什么不走 API

`api.github.com` 未认证只有 60 次/小时/IP。用户一多，所有人共用一个出口 IP，直接全变 403。
`raw.githubusercontent.com` 上的文件不计数，`Releases/download` 的资产也不计数，
所以「清单走 raw + 包走 Release 直链」是零成本、不限流、还能挂 jsDelivr 镜像的组合。

## 自动发版

推一个 tag（`git tag v1.24.14 && git push origin v1.24.14`）即可：
`.github/workflows/release.yml` 会编译九个变体、上传 Release、把这两个 JSON 改成新版本再推回 `main`。

手工发版时照着模板改这四个字段，提交到 `main` 就生效——客户端最多 6 小时后自动看到
（也可以让用户自己点「检查更新」立即拉）。
