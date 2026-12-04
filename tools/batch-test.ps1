# 批量真机巡检：逐个冷启动应用，记录跳跳当轮的识别日志
# 用法：pwsh -File tools\batch-test.ps1 -Apps "com.baidu.BaiduMap","com.taobao.taobao"
param(
    [string[]]$Apps,
    [int]$WaitMs = 8000,
    [string]$OutDir = "E:\DeepSeek Harness Work\diag\batch"
)

$adb = "E:\abuild\sdk\platform-tools\adb.exe"
New-Item -ItemType Directory -Force $OutDir | Out-Null

$rows = @()

foreach ($p in $Apps) {
    Write-Host "=== $p ==="
    & $adb shell am force-stop $p | Out-Null
    Start-Sleep -Milliseconds 500
    & $adb logcat -c
    & $adb shell monkey -p $p -c android.intent.category.LAUNCHER 1 2>$null | Out-Null
    Start-Sleep -Milliseconds $WaitMs

    $log = (& $adb logcat -d -s SkipAd:D | Out-String)
    $log | Out-File (Join-Path $OutDir "$p.log") -Encoding utf8

    $hit = ([regex]::Matches($log, '\[CLICK\] 已点击')).Count
    $fail = ([regex]::Matches($log, '\[FAIL\]')).Count
    $enter = ([regex]::Matches($log, '\[EVT\] 进入')).Count
    $adPage = ([regex]::Matches($log, '判定为广告页')).Count

    $rows += [pscustomobject]@{
        pkg   = $p
        enter = $enter
        click = $hit
        fail  = $fail
        adSig = $adPage
    }

    & $adb shell input keyevent KEYCODE_HOME | Out-Null
    Start-Sleep -Milliseconds 900
}

$csv = Join-Path $OutDir ("summary-" + (Get-Date -Format "HHmmss") + ".csv")
$rows | Export-Csv -Path $csv -NoTypeInformation -Encoding utf8
$rows | Format-Table -AutoSize
Write-Host "汇总：$csv"
