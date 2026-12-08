# 跳跳 SkipAd · 重载压力测试
#
# 目的：在「高频启停 + 窗口事件风暴 + 配置变化 + 服务被系统解绑」的叠加负载下，
# 找出漏跳、误点、崩溃、ANR、内存增长这些问题。
#
# 它不依赖 force-stop 关靶子页（那会把无障碍绑定一起清掉）——改用 BACK 键结束，
# 每阶段开头再调一次 a11y.ps1 -ensure 兜底。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File _stress.ps1 -Rounds 3 -Pace fast   # 冒烟
#   powershell -ExecutionPolicy Bypass -File _stress.ps1 -Rounds 10             # 全量
#   powershell -ExecutionPolicy Bypass -File _stress.ps1 -Rounds 10 -SkipReal   # 不含真实应用

[CmdletBinding()]
param(
    [int]$Rounds = 10,
    [ValidateSet('fast', 'normal')][string]$Pace = 'normal',
    [switch]$SkipReal,
    # 这两个阶段会强制改显示配置 —— 桌面（Launcher）会跟着重排图标，
    # 而且重排结果写进 launcher 私有数据库，adb 侧改不回来。默认关闭。
    [switch]$IncludeRotation,
    [switch]$IncludeResize,
    # 测试前不备份桌面布局（默认备份）
    [switch]$SkipHomeBackup,
    [string]$OutDir = 'E:\DeepSeek Harness Work\diag\stress',
    [string]$Adb = 'E:\abuild\sdk\platform-tools\adb.exe',
    [string]$Pkg = 'com.littlesauce.skipad.dev',
    [string]$A11yScript = (Join-Path $PSScriptRoot 'a11y.ps1')
)

$ErrorActionPreference = 'Stop'
$PSDefaultParameterValues['Out-File:Encoding'] = 'utf8'

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$stamp = Get-Date -Format 'MMdd-HHmmss'
$csv = Join-Path $OutDir "stress-$stamp.csv"
$settle = if ($Pace -eq 'fast') { 4800 } else { 5800 }

# 靶子 → 期望在日志里看到的成功标记。$null = 阴性用例，什么都不该发生。
# skip / bare / nc 走的是同一个靶子布局，点击回报可能是「靶子被点击」（点了控件本身）
# 也可能是「靶子被手势点中」（点了祖先 / 坐标兜底），所以两种都算。
$expect = [ordered]@{
    'xunlei'       = '自绘开屏：跳过键命中'
    'netdiskblind' = '盲点命中跳过键'
    'netdisk'      = '靶子浮层广告被跳过'
    'splashblind'  = '盲点命中跳过区'
    'skip'         = '靶子被点击|靶子被手势点中|\[CLICK\]'
    'nc'           = '靶子被点击|靶子被手势点中|\[CLICK\]'
    # 点击穿透靶子：必须命中跳过，而且**不能**出现穿透的 MISCLICK
    'sandwich'     = '陷阱：跳过命中'
    'plain'        = $null
}

function AdbRun([string[]]$argv) {
    # adb 会把「Activity not started」这类提示写到 stderr；
    # EAP=Stop 时 PowerShell 5.1 会把它当成终止错误，把整个压测打断。
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $o = & $Adb @argv 2>&1
        return (($o | ForEach-Object { $_.ToString() }) -join "`n").Trim()
    } finally {
        $ErrorActionPreference = $prev
    }
}
function Ens {
    & powershell -NoProfile -ExecutionPolicy Bypass -File $A11yScript -Action ensure -Quiet | Out-Null
}
function Start-Target([string]$name) {
    AdbRun @('shell', "am start -n $Pkg/com.littlesauce.skipad.AdTestActivity --ez $name true") | Out-Null
}
function Get-Log {
    $script:lastLog = AdbRun @('logcat', '-d', '-s', 'SkipAd')
    return $script:lastLog
}
function Get-Alive {
    $p = AdbRun @('shell', "pidof $Pkg")
    return ($p -match '^\d+')
}
function Get-Mem {
    $m = AdbRun @('shell', "dumpsys meminfo $Pkg")
    if ($m -match 'TOTAL PSS:\s*(\d+)') { return [int]$Matches[1] }
    if ($m -match 'TOTAL\s+(\d+)') { return [int]$Matches[1] }
    return -1
}
function Get-CrashCount {
    $c = AdbRun @('logcat', '-d', '-b', 'crash')
    return ([regex]::Matches($c, [regex]::Escape($Pkg))).Count
}

$rows = New-Object System.Collections.Generic.List[object]
function Record([string]$phase, [string]$target, [bool]$ok, [int]$misclick, [bool]$alive, [int]$mem, [string]$note) {
    $rows.Add([pscustomobject]@{
            phase    = $phase
            target   = $target
            ok       = $ok
            misclick = $misclick
            alive    = $alive
            memKb    = $mem
            note     = $note
        })
    $mark = if ($ok -eq $true) { 'OK  ' } elseif ($target -eq 'plain') { 'OK  ' } else { 'FAIL' }
    # 任何阶段失败都把当轮 logcat 落盘，否则事后只能猜（这是踩过的坑）
    $noteOut = $note
    if (-not $ok -and $script:lastLog) {
        $dump = Join-Path $OutDir ("fail-{0}-{1}-{2}.txt" -f $phase, ($target -replace '[^\w\.-]', '_'), $stamp)
        "=== $phase / $target ===`n$script:lastLog" | Out-File -FilePath $dump -Encoding UTF8
        $noteOut = "$note  → $([IO.Path]::GetFileName($dump))"
    }
    Write-Host ("  [{0}] {1,-14} {2,-9} mis={3} mem={4}KB {5}" -f $mark, $phase, $target, $misclick, $mem, $noteOut)
}

Write-Host "=== 0. 预检 ==="
$d = AdbRun @('devices')
if ($d -notmatch '\bdevice\b') { throw "没有在线设备" }

# 测试前先给桌面布局留个底。
#
# 为什么必须先做：`wm size` / `wm density` / 强制横屏会让 Launcher 收到
# Configuration 变化，重排图标并**把新位置写回它自己的数据库**；
# 那部分数据 adb 无 root 改不回来（试过 adb backup，系统 launcher 只给 47 字节空档；
# 重启 Launcher 也没用，位置已落库）。所以只能提前留参照，出事照着摆回去。
if (-not $SkipHomeBackup) {
    $hb = Join-Path $PSScriptRoot 'home-backup.ps1'
    if (Test-Path $hb) {
        Write-Host "  测试前备份桌面布局…"
        & powershell -NoProfile -ExecutionPolicy Bypass -File $hb -MaxPages 8 2>&1 |
            Where-Object { $_ -match '第 \d+ 页|存档完成|目录|页数' } | ForEach-Object { Write-Host "    $_" }
    } else {
        Write-Host "  ! 找不到 home-backup.ps1，跳过桌面备份"
    }
}

# 显示参数不是默认值就别开跑 —— 上一轮要是没收拾干净，这一轮的结果全不可信
$szNow = AdbRun @('shell', 'wm', 'size')
$dnNow = AdbRun @('shell', 'wm', 'density')
if (($szNow -match 'Override') -or ($dnNow -match 'Override')) {
    Write-Host "  ! 显示参数是改过的（$szNow / $dnNow），先复位"
    AdbRun @('shell', 'wm', 'size', 'reset') | Out-Null
    AdbRun @('shell', 'wm', 'density', 'reset') | Out-Null
    Start-Sleep -Milliseconds 1500
}

# 先把设备摆回干净状态：
#  · 手机会自己横过来（放桌上 auto-rotate 触发），锁成竖屏才能复现
#  · 上一轮压测可能把某个应用留在前台，或者被 MIUI 的授权弹窗顶住，
#    那样靶子页拿不到焦点，测出来全是假失败
AdbRun @('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0') | Out-Null
AdbRun @('shell', 'settings', 'put', 'system', 'user_rotation', '0') | Out-Null
AdbRun @('shell', 'input', 'keyevent', 'KEYCODE_HOME') | Out-Null
Start-Sleep -Milliseconds 800
foreach ($p in @('com.baidu.netdisk', 'com.xunlei.downloadprovider')) {
    AdbRun @('shell', 'am', 'force-stop', $p) | Out-Null
}
# 清掉可能挡住焦点的系统弹窗（只在真的存在时按 BACK，免得误关靶子页）
for ($i = 0; $i -lt 3; $i++) {
    $sw = AdbRun @('shell', "dumpsys window windows | grep -c 'securitycenter.*AlertDialog|ConfirmStartActivity'")
    if (-not ($sw -match '^[1-9]')) { break }
    AdbRun @('shell', 'input', 'keyevent', 'KEYCODE_BACK') | Out-Null
    Start-Sleep -Milliseconds 500
}
Start-Sleep -Milliseconds 500

Ens
AdbRun @('logcat', '-c') | Out-Null
$memBase = Get-Mem
Write-Host ("  基线内存 {0} KB，节奏 {1}（每轮 {2}ms）" -f $memBase, $Pace, $settle)
if (-not (Get-Alive)) { throw "无障碍服务没跑起来，先跑 a11y.ps1" }

# ------------------------------------------------------------------ 阶段 1：靶子轮转
#
# 坑一：`am start` 不一定会重建靶子页。如果上一轮的 AdTestActivity 还在栈顶，
#   系统把 intent 投给那个已存在实例（adb 提示 "intent has been delivered to
#   currently running top-most instance"），onCreate 不重跑、页面还是上一轮的布局，
#   测出来的根本不是这个靶子 —— 会造出一堆假失败。
#   所以每轮开始前先把靶子页真正关掉，启动后再确认它确实成了前台。
#
# 坑二：不能在重试循环里 `logcat -c`，那会把上一次尝试留下的证据一起清掉，
#   失败时反而看不到现场。现在整个靶子只清一次日志。
function Get-TopActivity {
    return (AdbRun @('shell', 'dumpsys activity activities | grep topResumedActivity'))
}

function Close-Target {
    for ($i = 0; $i -lt 4; $i++) {
        if ((Get-TopActivity) -notmatch 'AdTestActivity') { return $true }
        AdbRun @('shell', 'input', 'keyevent', 'KEYCODE_BACK') | Out-Null
        Start-Sleep -Milliseconds 350
    }
    return ((Get-TopActivity) -notmatch 'AdTestActivity')
}

function Start-TargetVerified([string]$name) {
    for ($attempt = 1; $attempt -le 2; $attempt++) {
        [void](Close-Target)
        Start-Target $name
        # 判据用「窗口事件」而不是 topResumedActivity：靶子命中后会立刻 finish()，
        # 用前台判断会把「已经跳成功」误判成「没启动」（实测 skip 靶子连续 3 轮假失败）。
        for ($k = 0; $k -lt 12; $k++) {
            Start-Sleep -Milliseconds 200
            if ((Get-Log) -match '进入 .*AdTestActivity') { return $true }
        }
        Write-Host ("    ! {0} 第 {1} 次启动没起来，重试" -f $name, $attempt)
    }
    return $false
}

Write-Host "`n=== 1. 靶子轮转（$Rounds 轮 × $($expect.Count) 个）==="
for ($r = 1; $r -le $Rounds; $r++) {
    foreach ($t in $expect.Keys) {
        AdbRun @('logcat', '-c', '-b', 'main') | Out-Null
        $swRun = [Diagnostics.Stopwatch]::StartNew()
        $started = Start-TargetVerified $t
        $rest = $settle - [int]$swRun.ElapsedMilliseconds
        if ($rest -gt 0) { Start-Sleep -Milliseconds $rest }
        $log = Get-Log
        # 观察期结束时靶子页还在不在前台。
        # 注意：靶子命中后会自己 finish()，所以「不在前台」本身是正常现象，
        # 只能当失败时的诊断信息用，绝不能当成失败判据。
        $stolen = (Get-TopActivity) -notmatch 'AdTestActivity'
        [void](Close-Target)
        Start-Sleep -Milliseconds 300

        $want = $expect[$t]
        $mis = ([regex]::Matches($log, '\[MISCLICK\]')).Count
        $ok = $false
        $note = ''
        if (-not $started) {
            $note = '靶子页没启动（测试台问题）'
        } elseif ($null -eq $want) {
            # 阴性用例：不许有任何动作。
            # 注意判据只认「本轮真的动了手」的行：
            #   [CLICK] ...                                  无障碍点击
            #   [BLIND] 广告容器/空白启动页/广告壳/… 第N发    真的派发了坐标点击
            # 而「[BLIND] pkg 盲点起效（第1发…），已记住这个点」是**上一轮**的事后结算，
            # 它的 pendingBlind 窗口有 3.2 秒，很容易漏到下一轮 —— 曾把 plain 误判成被点了。
            $realAction = ($log -match '\[CLICK\]') -or
            ($log -match 'MISCLICK') -or
            ($log -match '\[BLIND\] (广告容器|空白启动页|广告壳|广告 Activity|用记住的点|盲点第)')
            $ok = -not $realAction
            if ($realAction) { $note = '普通页被点了（误动作）' }
        } else {
            $ok = $log -match $want
            if (-not $ok) {
                $note = "没看到「$want」"
                if ($stolen) { $note += "（观察期结束时前台已不是靶子页）" }
            }            # 穿透靶子额外要求：命中的同时不许出现穿透误点
            if ($t -eq 'sandwich' -and $mis -gt 0) {
                $ok = $false
                $note = "命中后发生点击穿透（MISCLICK $mis 次）"
            }
        }
        if (-not $ok) {
            $dump = Join-Path $OutDir ("fail-r{0}-{1}-{2}.txt" -f $r, $t, $stamp)
            "=== r$r $t ===`n$log" | Out-File -FilePath $dump -Encoding UTF8
            $note = "$note  → 日志 $([IO.Path]::GetFileName($dump))"
        }
        Record 'target' $t $ok $mis (Get-Alive) (Get-Mem) $note
    }
    # 每轮结束确保绑定还在（BACK 不会解绑，但压力下系统可能回收）
    if (-not (Get-Alive)) {
        Write-Host "  ! 第 $r 轮后服务进程没了，重绑"
        Ens
        Record 'target' 'rebind' $true 0 (Get-Alive) (Get-Mem) "第 $r 轮后掉线"
    }
}

# ------------------------------------------------------------------ 阶段 2：窗口事件风暴
Write-Host "`n=== 2. 窗口事件风暴（快速交替切应用 24 次）==="
for ($i = 1; $i -le 24; $i++) {
    if ($i % 2 -eq 1) {
        AdbRun @('shell', "am start -n $Pkg/com.littlesauce.skipad.MainActivity") | Out-Null
    } else {
        AdbRun @('shell', 'input', 'keyevent', 'KEYCODE_HOME') | Out-Null
    }
    Start-Sleep -Milliseconds 120
}
Start-Sleep -Milliseconds 1500
$alive = Get-Alive
Record 'storm' 'app-switch' $alive 0 $alive (Get-Mem) $(if ($alive) { '' } else { '风暴后服务死了' })

# 风暴后还能不能正常干活
[void](Close-Target)
AdbRun @('logcat', '-c', '-b', 'main') | Out-Null
Start-Target 'xunlei'
Start-Sleep -Milliseconds $settle
$log = Get-Log
[void](Close-Target)
Record 'storm' 'xunlei-after' ($log -match '自绘开屏：跳过键命中') (([regex]::Matches($log, '\[MISCLICK\]')).Count) (Get-Alive) (Get-Mem) '风暴后复测'

# ------------------------------------------------------------------ 阶段 3a：旋转（默认不跑）
# 坐标系最容易出问题的地方：服务没有界面，旋转后它的 resources.configuration
# 和 WindowMetrics 可能是旧值，屏幕尺寸一旦被读错，盲点就会打到屏幕外。
#
# 判据说明：这一段只断言「不误点 + 服务还活着 + 没崩」。
# 开发靶子页在旋转下的布局本身不忠实（它的跳过键位置是自己按 displayMetrics 算的），
# 所以不拿「必须命中」当真假标准 —— 那样只会测出靶子的毛病，不是应用的。
#
# 默认关闭：强制横屏会让 **桌面（Launcher）收到 configuration change 并重排图标**，
# 而且重排结果会被写进 launcher 的私有数据库，adb 侧改不回来（真实教训）。
# 需要验横屏时显式加 -IncludeRotation，跑完自己检查一下桌面。
if ($IncludeRotation) {
    Write-Host "`n=== 3a. 旋转（竖 → 横 → 竖）==="
    try {
        AdbRun @('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '0') | Out-Null
        AdbRun @('shell', 'settings', 'put', 'system', 'user_rotation', '1') | Out-Null
        Start-Sleep -Milliseconds 2000
        [void](Close-Target)
        AdbRun @('logcat', '-c', '-b', 'main') | Out-Null
        Start-Target 'xunlei'
        Start-Sleep -Milliseconds $settle
        $log = Get-Log
        [void](Close-Target)
        $mis = ([regex]::Matches($log, '\[MISCLICK\]')).Count
        $got = $log -match '自绘开屏：跳过键命中'
        Record 'rotate' 'xunlei@landscape' ($mis -eq 0) $mis (Get-Alive) (Get-Mem) $(if ($got) { '横屏命中' } else { '横屏未命中（靶子布局不忠实，不算失败）' })
    } finally {
        AdbRun @('shell', 'settings', 'put', 'system', 'user_rotation', '0') | Out-Null
        Start-Sleep -Milliseconds 2000
    }
    [void](Close-Target)
    AdbRun @('logcat', '-c', '-b', 'main') | Out-Null
    Start-Target 'xunlei'
    Start-Sleep -Milliseconds $settle
    $log = Get-Log
    [void](Close-Target)
    $misP = ([regex]::Matches($log, '\[MISCLICK\]')).Count
    Record 'rotate' 'xunlei@portrait' ($misP -eq 0 -and ($log -match '自绘开屏：跳过键命中')) $misP (Get-Alive) (Get-Mem) '转回竖屏'
    # 注意：这里**不**把自动旋转还回去。手机放桌上会自己转，
    # 后面几个阶段就会在横屏下跑，盲点坐标全按横屏算，测出来全是假失败
    # （实测 revoke 那一段就是这么挂的：BLIND (2880,124)）。收尾时再恢复。
}

# ------------------------------------------------------------------ 阶段 3：配置变化（默认不跑）
# `wm size` 是开发者选项，能让显示进入「base 尺寸与当前旋转不一致」的状态。
# **它会让桌面重排图标并把结果写进 launcher 数据库，adb 侧改不回来**（真实事故）。
# 而且开发靶子的几何是按 displayMetrics 自算的，这个状态下它的真实布局不可知，
# 所以这一段既污染设备、判据又不可靠。默认关闭，需要时显式加 -IncludeResize。
if ($IncludeResize) {
    Write-Host "`n=== 3. 配置变化（压测中途改分辨率再改回）==="
    try {
        AdbRun @('shell', 'wm', 'size', '1600x2560') | Out-Null
        Start-Sleep -Milliseconds 1200
        [void](Close-Target)
        AdbRun @('logcat', '-c', '-b', 'main') | Out-Null
        Start-Target 'xunlei'
        Start-Sleep -Milliseconds $settle
        $log = Get-Log
        [void](Close-Target)
        $misC = ([regex]::Matches($log, '\[MISCLICK\]')).Count
        $hitC = $log -match '自绘开屏：跳过键命中'
        Record 'cfg' 'xunlei@resize' (Get-Alive) $misC (Get-Alive) (Get-Mem) ("改分辨率中途 命中={0}" -f $hitC)
        AdbRun @('shell', 'input', 'keyevent', 'KEYCODE_BACK') | Out-Null
    } finally {
        AdbRun @('shell', 'wm', 'size', 'reset') | Out-Null
        AdbRun @('shell', 'wm', 'density', 'reset') | Out-Null
        Start-Sleep -Milliseconds 1500
    }
    $alive = Get-Alive
    Record 'cfg' 'restore' $alive 0 $alive (Get-Mem) $(if ($alive) { '分辨率已恢复' } else { '恢复后服务死了' })
}

# ------------------------------------------------------------------ 阶段 4：被系统解绑后自动恢复
Write-Host "`n=== 4. 服务被系统解绑 → 自动重绑 → 复测 ==="
AdbRun @('shell', 'am', 'force-stop', $Pkg) | Out-Null
Start-Sleep -Milliseconds 900
$gone = -not (Get-Alive)
$sw = [Diagnostics.Stopwatch]::StartNew()
Ens
$back = Get-Alive
$sw.Stop()
Record 'revoke' 'rebind' ($gone -and $back) 0 $back (Get-Mem) ("强停={0} 恢复={1} 耗时={2}ms" -f $gone, $back, $sw.ElapsedMilliseconds)
# 刚连上的服务需要一次窗口事件才会真正开始扫（onServiceConnected 里还在
# 初始化 Prefs / 机型配置）。先用不产生任何动作的 plain 靶子热一下，
# 否则第一次复测失败是「冷连接」造成的，不是应用问题。
Start-Sleep -Milliseconds 1500
[void](Close-Target)
Start-Target 'plain'
Start-Sleep -Milliseconds 3000
[void](Close-Target)

AdbRun @('logcat', '-c', '-b', 'main') | Out-Null
Start-Target 'netdiskblind'
Start-Sleep -Milliseconds $settle
$log = Get-Log
AdbRun @('shell', 'input', 'keyevent', 'KEYCODE_BACK') | Out-Null
Record 'revoke' 'netdiskblind-after' ($log -match '盲点命中跳过键') (([regex]::Matches($log, '\[MISCLICK\]')).Count) (Get-Alive) (Get-Mem) '重绑后复测'

# ------------------------------------------------------------------ 阶段 5：真实应用
if (-not $SkipReal) {
    Write-Host "`n=== 5. 真实应用冷启动（广告有没有不一定，看的是不误点/不崩）==="
    $real = @('com.baidu.netdisk')
    $installed = AdbRun @('shell', 'pm', 'list', 'packages')
    $real = $real | Where-Object { $installed -match [regex]::Escape($_) }
    foreach ($rp in $real) {
        for ($i = 1; $i -le [Math]::Max(2, [int]($Rounds / 3)); $i++) {
            AdbRun @('shell', 'input', 'keyevent', 'KEYCODE_HOME') | Out-Null
            AdbRun @('shell', 'am', 'force-stop', $rp) | Out-Null
            Start-Sleep -Milliseconds 1500
            AdbRun @('logcat', '-c', '-b', 'main') | Out-Null
            AdbRun @('shell', 'monkey', '-p', $rp, '-c', 'android.intent.category.LAUNCHER', '1') | Out-Null
            Start-Sleep -Milliseconds 9000
            $log = Get-Log
            $mis = ([regex]::Matches($log, '\[MISCLICK\]')).Count
            $clicked = $log -match '\[CLICK\]'
            # 只看前台，不看任务栈：dumpsys activity activities 会把后台残留的淘宝任务也列出来，
            # 上一版就是这么把「我们一次都没点」的轮次误判成「点进广告了」的。
            $topAct = AdbRun @('shell', 'dumpsys activity activities | grep -m1 topResumedActivity')
            $taobao = $topAct -match 'com\.taobao'
            # 应用自己的开屏广告自动跳转不算我们的错，只有「我们点了 + 前台变淘宝」才是真点进广告
            $bad = $taobao -and $clicked
            $note = if ($bad) { '点进广告了' }
                    elseif ($clicked) { '已点击跳过' }
                    elseif ($taobao) { '应用自己跳了广告（我们零点击）' }
                    else { '本轮没广告' }
            Record 'real' $rp ($mis -eq 0 -and -not $bad) $mis (Get-Alive) (Get-Mem) $note
        }
    }
}

# ------------------------------------------------------------------ 汇总
$rows | Export-Csv -Path $csv -NoTypeInformation -Encoding UTF8
$memEnd = Get-Mem

# 收尾自检：显示参数必须回到默认，否则这台机器就处于「被测试弄脏」的状态
$szEnd = AdbRun @('shell', 'wm', 'size')
$dnEnd = AdbRun @('shell', 'wm', 'density')
$rotEnd = AdbRun @('shell', 'settings', 'get', 'system', 'user_rotation')
$accEnd = AdbRun @('shell', 'settings', 'get', 'system', 'accelerometer_rotation')

Write-Host "`n=== 收尾自检 ==="
if (($szEnd -match 'Override') -or ($dnEnd -match 'Override')) {
    Write-Host "  ! 显示参数没复原：$szEnd / $dnEnd —— 立刻复位"
    AdbRun @('shell', 'wm', 'size', 'reset') | Out-Null
    AdbRun @('shell', 'wm', 'density', 'reset') | Out-Null
    Write-Host "    已执行 wm size/density reset"
} else {
    Write-Host "  ✓ 显示参数干净：$szEnd / $dnEnd"
}
Write-Host "  user_rotation=$rotEnd  accelerometer=$accEnd"
if ($rotEnd -ne '0') { AdbRun @('shell', 'settings', 'put', 'system', 'user_rotation', '0') | Out-Null; Write-Host "    ! 已把 user_rotation 复位为 0" }
if ($accEnd -ne '1') { AdbRun @('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '1') | Out-Null; Write-Host "    ! 已恢复自动旋转" }

Write-Host "`n=== 汇总 ==="
$positive = $rows | Where-Object { $_.target -ne 'plain' -and $_.phase -in @('target', 'storm', 'cfg', 'revoke', 'rotate', 'real') }
$plain = $rows | Where-Object { $_.target -eq 'plain' }
$pass = @($positive | Where-Object { $_.ok }).Count
$total = @($positive).Count
Write-Host ("  正向用例   {0}/{1} 通过" -f $pass, $total)
Write-Host ("  阴性用例   {0}/{1} 无误动" -f @($plain | Where-Object { $_.ok }).Count, @($plain).Count)
Write-Host ("  误点总数   {0}" -f (($rows | Measure-Object -Property misclick -Sum).Sum))
Write-Host ("  崩溃条目   {0}" -f (Get-CrashCount))
Write-Host ("  内存       {0} KB → {1} KB（Δ {2} KB）" -f $memBase, $memEnd, ($memEnd - $memBase))
Write-Host ("  CSV        {0}" -f $csv)

$failed = @($rows | Where-Object { -not $_.ok })
if ($failed.Count -gt 0) {
    Write-Host "`n=== 失败明细 ==="
    $failed | ForEach-Object { Write-Host ("  {0,-8} {1,-16} {2}" -f $_.phase, $_.target, $_.note) }
}
Ens

# 收尾：把自动旋转还给用户（跑全程都锁着，否则手机会自己横过来）
AdbRun @('shell', 'settings', 'put', 'system', 'accelerometer_rotation', '1') | Out-Null
