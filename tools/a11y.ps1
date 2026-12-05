# 跳跳 SkipAd · 无障碍绑定工具
#
# 干什么：`am force-stop <包名>` 会把该包从 settings 的 enabled_accessibility_services
# 里**删掉**（系统行为，应用侧拦不住），覆盖安装也一样。这个脚本负责把绑定补回去，
# 并且用一个可靠的信号判断「服务到底有没有真的跑起来」。
#
# 为什么不能只看 settings 的值：值在 ≠ 服务在。覆盖安装后值可能还在、
# 进程却是新的；force-stop 之后进程没了、值也被删。所以运行状态用
# `dumpsys activity services <pkg>` 判断（强停后是 (nothing)）。
#
# 用法：
#   .\_a11y.ps1                      # 默认 ensure：没绑就绑，已绑就什么都不做
#   .\_a11y.ps1 -Action status       # 只看状态
#   .\_a11y.ps1 -Action rebind       # 强制重绑（先摘掉再挂上，必定触发变更）
#   .\_a11y.ps1 -Action ensure -Quiet
#
# 其他脚本里引用：
#   $r = & "E:\DeepSeek Harness Work\_a11y.ps1" -Action ensure -Quiet
#   if (-not $r.Bound) { throw "无障碍没绑上" }

[CmdletBinding()]
param(
    [ValidateSet('status', 'rebind', 'ensure')]
    [string]$Action = 'ensure',

    [string]$Pkg = 'com.littlesauce.skipad.dev',
    [string]$Cls = 'com.littlesauce.skipad.SkipAdService',
    [string]$Adb = 'E:\abuild\sdk\platform-tools\adb.exe',

    # 绑完等多久确认（毫秒）
    [int]$TimeoutMs = 6000,
    [switch]$Quiet
)

$ErrorActionPreference = 'Stop'

function Say([string]$msg) { if (-not $Quiet) { Write-Host $msg } }

function Invoke-Adb([string[]]$argv) {
    $out = & $Adb @argv 2>&1
    return (($out | Out-String).Trim())
}

if (-not (Test-Path $Adb)) { throw "找不到 adb: $Adb" }

$devices = Invoke-Adb @('devices')
if ($devices -notmatch '\bdevice\b') { throw "没有在线设备：`n$devices" }

function Get-EnabledRaw {
    $v = Invoke-Adb @('shell', 'settings', 'get', 'secure', 'enabled_accessibility_services')
    if ($v -eq 'null' -or $v -eq '') { return '' }
    return $v
}

# 我们的 component 在设置里有几种写法，统一按「包名 + 类名后缀」匹配
function Test-IsOurs([string]$entry) {
    if ([string]::IsNullOrWhiteSpace($entry)) { return $false }
    $e = $entry.Trim()
    if (-not $e.StartsWith($Pkg)) { return $false }
    # com.x.y/com.x.y.SkipAdService  或  com.x.y/.SkipAdService
    return ($e -match '[/\.]SkipAdService$')
}

# 本应用的「另一个版本」也要从列表里摘掉。
#
# 真机踩到：验证 clean 版时手动绑过 com.littlesauce.skipad，之后没人解绑，
# 而本脚本只负责「补上当前这个包」——结果 clean 和 dev 两个服务实例同时监听屏幕，
# 各点各的：一个点中跳过之后，另一个按自己的节奏又补一发，正好落在刚露出来的
# 应用界面上，表现就是「跳过了但又点开了个页面」。应用侧修好也没用，因为那是两个进程。
$OtherPkg = if ($Pkg -eq 'com.littlesauce.skipad') { 'com.littlesauce.skipad.dev' }
            else { 'com.littlesauce.skipad' }

function Test-IsOtherVersion([string]$entry) {
    if ([string]::IsNullOrWhiteSpace($entry)) { return $false }
    $e = $entry.Trim()
    if (-not $e.StartsWith($OtherPkg)) { return $false }
    return ($e -match '[/\.]SkipAdService$')
}

function Split-Entries([string]$raw) {
    if ([string]::IsNullOrWhiteSpace($raw)) { return @() }
    return @($raw.Split(':') | Where-Object { $_.Trim() -ne '' } | ForEach-Object { $_.Trim() })
}

# 真正的运行证据：AccessibilityService 在 dumpsys 里有 ServiceRecord
function Test-ServiceBound {
    $d = Invoke-Adb @('shell', 'dumpsys', 'activity', 'services', $Pkg)
    if ($d -match '\(nothing\)') { return $false }
    return ($d -match 'SkipAdService')
}

$raw = Get-EnabledRaw
$entries = Split-Entries $raw
$mine = @($entries | Where-Object { Test-IsOurs $_ })
# 「别人的服务」要保留，但本应用的另一个版本必须摘掉（否则双实例互相踩）
$stale = @($entries | Where-Object { Test-IsOtherVersion $_ })
$others = @($entries | Where-Object { -not (Test-IsOurs $_) -and -not (Test-IsOtherVersion $_) })
if ($stale.Count -gt 0) {
    Say ("  发现本应用的另一个版本也在绑定（{0}），会一起点屏幕，已从列表移除" -f $OtherPkg)
}
$enabledInSettings = $mine.Count -gt 0
$bound = Test-ServiceBound

Say ("[{0}] 设置里已登记={1}  服务在运行={2}" -f $Action, $enabledInSettings, $bound)

# status 只报告；ensure 在「已经跑起来、且没有多余版本」时什么都不做（免得打断正在进行的扫描）。
# 注意 $stale 也要算进来：本应用的另一个版本还在绑定的话，即使当前包活着也必须重绑一次去清掉它。
if ($Action -eq 'status' -or ($Action -eq 'ensure' -and $bound -and $stale.Count -eq 0)) {
    if (-not $bound -and -not $enabledInSettings) { Say '  需要重新绑定' }
    return [pscustomobject]@{
        Bound   = $bound
        Enabled = $enabledInSettings
        Others  = ($others -join ':')
        Raw     = $raw
    }
}

# ---- 绑定 ----
# 关键点：值没变化时系统不认为「无障碍配置变了」，不会重新绑定。
# 所以先摘掉（只摘我们的，别人的服务一个都不动），确认变更生效，再挂回去。
$oursEntry = "$Pkg/$Cls"

if ($others.Count -gt 0) {
    Invoke-Adb @('shell', 'settings', 'put', 'secure', 'enabled_accessibility_services', ($others -join ':')) | Out-Null
} else {
    # 设备上只有我们一个服务：只能整键删掉再写，否则值不变、不会触发重绑
    Invoke-Adb @('shell', 'settings', 'delete', 'secure', 'enabled_accessibility_services') | Out-Null
}
Start-Sleep -Milliseconds 450

$target = (@($others) + @($oursEntry)) -join ':'
Invoke-Adb @('shell', 'settings', 'put', 'secure', 'enabled_accessibility_services', $target) | Out-Null

# 等系统真的把它拉起来（有的 ROM 要 1~2 秒，慢的能到 4 秒）
$sw = [Diagnostics.Stopwatch]::StartNew()
$ok = $false
while ($sw.ElapsedMilliseconds -lt $TimeoutMs) {
    Start-Sleep -Milliseconds 350
    if (Test-ServiceBound) { $ok = $true; break }
}
$sw.Stop()

$raw2 = Get-EnabledRaw
$entries2 = Split-Entries $raw2
$stillEnabled = @($entries2 | Where-Object { Test-IsOurs $_ }).Count -gt 0

Say ("  结果: 运行={0}  设置里={1}  耗时={2}ms" -f $ok, $stillEnabled, $sw.ElapsedMilliseconds)
if (-not $ok) {
    Say '  绑定没成功。常见原因：'
    Say '    · MIUI/HyperOS 的「受限设置」没允许（Android 13+ 侧载应用）'
    Say '    · 系统把值回滚了（再跑一次 rebind）'
    Say '    · 设备锁屏中'
}

return [pscustomobject]@{
    Bound   = $ok
    Enabled = $stillEnabled
    Others  = ($others -join ':')
    Raw     = $raw2
    Elapsed = $sw.ElapsedMilliseconds
}
