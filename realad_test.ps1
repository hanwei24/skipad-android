$ErrorActionPreference = "Continue"
$adb = "E:/abuild/sdk/platform-tools/adb.exe"
$S = "64316c29"
$vis = "E:\DeepSeek Harness Work\eval\vis"

$apps = [ordered]@{
  "xunlei"     = "com.xunlei.downloadprovider"
  "zhihu"      = "com.zhihu.android"
  "netdisk"    = "com.baidu.netdisk"
  "bili"       = "tv.danmaku.bili"
  "cloudmusic" = "com.netease.cloudmusic"
  "taobao"     = "com.taobao.taobao"
  "jd"         = "com.jingdong.app.mall"
  "pdd"        = "com.xunmeng.pinduoduo"
  "douyin"     = "com.ss.android.ugc.aweme"
  "kuaishou"   = "com.smile.gifmaker"
  "meituan"    = "com.sankuai.meituan"
  "quark"      = "com.quark.browser"
  "fanqie"     = "com.dragon.read"
  "tieba"      = "com.baidu.tieba"
}

$report = @()
foreach ($k in $apps.Keys) {
  $pkg = $apps[$k]
  & $adb -s $S shell am force-stop $pkg | Out-Null
  $res = (& $adb -s $S shell "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $pkg" | Select-Object -Last 1).Trim()
  if (-not $res -or $res -notmatch "/") { $report += "$k|$pkg|NORESOLVE"; continue }
  $t0 = (& $adb -s $S shell "date +%H:%M:%S").Trim()
  & $adb -s $S shell am start -n $res | Out-Null
  Start-Sleep -Milliseconds 1500
  & $adb -s $S shell screencap -p /sdcard/ad.png
  & $adb -s $S pull /sdcard/ad.png "$vis\ad_$k.png" | Out-Null
  Start-Sleep -Milliseconds 3800
  $t1 = (& $adb -s $S shell "date +%H:%M:%S").Trim()
  $report += "$k|$pkg|$t0|$t1"
  & $adb -s $S shell input keyevent 3 | Out-Null
  Start-Sleep -Milliseconds 700
}
$report | ForEach-Object { $_ }
"--- DONE ---"
