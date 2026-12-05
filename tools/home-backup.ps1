# 跳跳 SkipAd · 桌面布局存档（测试前跑一次）
#
# 为什么需要这个：压测/调试里用 `wm size`、`wm density`、强制横屏，会触发
# Configuration 变化，**桌面（Launcher）会跟着重排图标，并把新位置写回它自己的
# 数据库**。那部分数据在 /data/data/com.miui.home/databases/launcher.db，
# adb 无 root 既读不了也写不了 —— 所以「自动恢复图标位置」在原理上做不到。
#
# 实测过两条路都不通：
#   · adb backup com.miui.home  → 只产出 47 字节的空档（系统应用被 MIUI 挡了）
#   · 强制重启 Launcher         → 位置已落库，重建也回不去
#
# 因此这个脚本做的是**能确定奏效的那一层**：
#   1. 把当前显示参数存下来（wm size / density / 旋转），出事能立刻对回来
#   2. 把桌面每一页截图存档 —— 手工归位时照着摆，几十秒的事
#   3. 打印「真备份」该怎么做（手机自带备份能把桌面布局存进去）
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File _home-backup.ps1
#   powershell -ExecutionPolicy Bypass -File _home-backup.ps1 -MaxPages 8

[CmdletBinding()]
param(
    [string]$Adb = 'E:\abuild\sdk\platform-tools\adb.exe',
    [string]$OutDir = 'E:\DeepSeek Harness Work\diag\home-backup',
    [int]$MaxPages = 8,
    # 两页截图之间等多久（翻页动画）
    [int]$SettleMs = 700
)

$ErrorActionPreference = 'Stop'

function Adb([string[]]$argv) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $o = & $Adb @argv 2>&1
        return (($o | ForEach-Object { $_.ToString() }) -join "`n").Trim()
    } finally {
        $ErrorActionPreference = $prev
    }
}

$d = Adb @('devices')
if ($d -notmatch '\bdevice\b') { throw "没有在线设备：`n$d" }

$stamp = Get-Date -Format 'MMdd-HHmmss'
$dir = Join-Path $OutDir $stamp
New-Item -ItemType Directory -Force -Path $dir | Out-Null

# 判断「翻回第一页了」用的指纹。
# 不能直接哈希整张 PNG：状态栏的时间、网速、电量一直在变，同一页每张都不一样。
# 所以裁掉顶部状态栏、缩成小图再哈希 —— 只比「页面上有什么图标」。
function Get-PageFingerprint([string]$path) {
    Add-Type -AssemblyName System.Drawing -ErrorAction SilentlyContinue
    $img = [System.Drawing.Image]::FromFile($path)
    try {
        $cropTop = [int]($img.Height * 0.06)          # 状态栏
        $w = [int]$img.Width
        $h = [int]$img.Height - $cropTop
        # 注意：New-Object 的参数用 -ArgumentList 数组传。
        # 写成 Rectangle(0, $top, $w, $h - $top) 时 PowerShell 会把减法拆成两个参数，
        # 报 "[System.Object[]] does not contain a method named 'op_Subtraction'"。
        $srcRect = New-Object System.Drawing.Rectangle -ArgumentList @(0, $cropTop, $w, $h)
        $bmp = New-Object System.Drawing.Bitmap -ArgumentList @(180, 400)
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        $g.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
        $dstRect = New-Object System.Drawing.Rectangle -ArgumentList @(0, 0, 180, 400)
        $g.DrawImage($img, $dstRect, $srcRect, [System.Drawing.GraphicsUnit]::Pixel)
        $g.Dispose()
        $ms = New-Object System.IO.MemoryStream
        $bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
        $bmp.Dispose()
        $sha = [System.Security.Cryptography.SHA256]::Create()
        $hash = [BitConverter]::ToString($sha.ComputeHash($ms.ToArray()))
        $ms.Dispose(); $sha.Dispose()
        return $hash
    } finally {
        $img.Dispose()
    }
}

Write-Host "=== 1. 记录显示参数 ==="
$size = Adb @('shell', 'wm', 'size')
$density = Adb @('shell', 'wm', 'density')
$rot = Adb @('shell', 'settings', 'get', 'system', 'user_rotation')
$acc = Adb @('shell', 'settings', 'get', 'system', 'accelerometer_rotation')
$cur = Adb @('shell', "dumpsys window displays | grep -E 'cur=' | head -1")
$meta = @"
跳跳 SkipAd · 桌面布局存档
采集时间   $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')

── 显示参数（出事就按这几条对回去）──
wm size        $($size -replace "`n", ' / ')
wm density     $($density -replace "`n", ' / ')
user_rotation  $rot
accelerometer  $acc
当前显示       $cur

──── 怎么用这份存档 ────
1. 图标被重排了：打开 page-*.png，照着摆回去（一般几十秒）
2. 显示参数不对：执行 _device-restore.ps1，或手动
     adb shell wm size reset
     adb shell wm density reset
     adb shell settings put system user_rotation 0
     adb shell settings put system accelerometer_rotation 1

──── 想要「真备份」就用手机会自带的 ────
设置 → 更多设置 → 备份与重置 → 本地备份 → 勾选「系统数据 → 桌面」
备份落在 /sdcard/MIUI/backup/AllBackup/<日期>/ ，恢复在同一個界面。
（开过小米云的话，「桌面云备份」更省事，能跨设备恢复。）
"@
$meta | Set-Content (Join-Path $dir 'README.txt') -Encoding UTF8
Write-Host "  $($size -replace "`n", ' / ') · $($density -replace "`n", ' / ') · rotation=$rot"

Write-Host "=== 2. 回桌面逐页截图 ==="

# 归位到「第 1 页」不能靠猜。
#   · 单按 KEYCODE_HOME 只回桌面，落点还是上次那一页
#   · 连按两次 HOME 大部分时候管用，但不稳定（实测备份跑出过 3 页 / 4 页两种结果）
#   · 一路右滑到底会滑进负一屏，截到的「第 1 页」其实是智能助理
#
# 可靠判据是**包名**：负一屏是 com.miui.personalassistant，桌面是 com.miui.home。
# 所以一路右滑，一直滑到看见 personalassistant 为止 —— 那时左边紧挨着的就是第 1 页，
# 再左滑一次就正好停在主屏。
function Get-TopPkg {
    $t = Adb @('shell', "dumpsys activity activities | grep topResumedActivity")
    if ($t -match '([a-zA-Z0-9_.]+)/[a-zA-Z0-9_.]+') { return $Matches[1] }
    return ''
}

Adb @('shell', 'input', 'keyevent', 'KEYCODE_HOME') | Out-Null
Start-Sleep -Milliseconds 900

$hitMinus = $false
for ($i = 1; $i -le ($MaxPages + 2); $i++) {
    if ((Get-TopPkg) -eq 'com.miui.personalassistant') { $hitMinus = $true; break }
    Adb @('shell', 'input', 'swipe', '150', '1600', '1300', '1600', '200') | Out-Null
    Start-Sleep -Milliseconds 450
}
if ($hitMinus) {
    Adb @('shell', 'input', 'swipe', '1300', '1600', '150', '1600', '200') | Out-Null
    Start-Sleep -Milliseconds 700
    Write-Host "  已定位到第 1 页（负一屏左侧）"
} else {
    # 没有负一屏的 ROM：退回连按 HOME
    Adb @('shell', 'input', 'keyevent', 'KEYCODE_HOME') | Out-Null
    Start-Sleep -Milliseconds 600
    Adb @('shell', 'input', 'keyevent', 'KEYCODE_HOME') | Out-Null
    Start-Sleep -Milliseconds 900
    Write-Host "  没找到负一屏，已用 HOME 键归位"
}

$seen = @{}
$pages = 0
for ($i = 1; $i -le $MaxPages; $i++) {
    $shot = "/sdcard/homebak-$i.png"
    Adb @('shell', 'screencap', '-p', $shot) | Out-Null
    $local = Join-Path $dir ("page-{0}.png" -f $i)
    Adb @('pull', $shot, $local) | Out-Null
    Adb @('shell', 'rm', '-f', $shot) | Out-Null

    if (-not (Test-Path $local)) { Write-Host "  第 $i 页截图失败"; break }
    $hash = Get-PageFingerprint $local
    if ($seen.ContainsKey($hash)) {
        # 和前面某页内容一样 = 翻到最后一页绕回来了
        Remove-Item $local -Force
        Write-Host "  第 $i 页与第 $($seen[$hash]) 页相同 → 桌面共 $($i - 1) 页"
        break
    }
    $seen[$hash] = $i
    $pages = $i
    Write-Host "  第 $i 页 已存"

    # 往左滑 = 下一页
    Adb @('shell', 'input', 'swipe', '1300', '1600', '150', '1600', '250') | Out-Null
    Start-Sleep -Milliseconds $SettleMs
}

# 结束时也连按两次 HOME 回主屏，别把用户留在最后一页
Adb @('shell', 'input', 'keyevent', 'KEYCODE_HOME') | Out-Null
Start-Sleep -Milliseconds 600
Adb @('shell', 'input', 'keyevent', 'KEYCODE_HOME') | Out-Null
Start-Sleep -Milliseconds 800

Write-Host "`n=== 存档完成 ==="
Write-Host "  目录   $dir"
Write-Host "  页数   $pages"
Write-Host "  参数   README.txt"
Get-ChildItem $dir | Select-Object Name, @{n = 'KB'; e = { [math]::Round($_.Length / 1kb, 1) } } | Format-Table -AutoSize
