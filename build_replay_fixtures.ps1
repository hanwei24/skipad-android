# 把 capture 日志里的 [TREE] 真实广告快照转成回放夹具（assets/replay/*.json）
$ErrorActionPreference = 'Stop'

$srcFiles = @("$env:TEMP\ad.log", "$env:TEMP\ad2.log", "$env:TEMP\ad3.log")
$outDir = "E:\DeepSeek Harness Work\SkipAd\app\src\main\assets\replay"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

function Parse-Trees([string[]]$lines) {
    $trees = New-Object System.Collections.ArrayList
    $cur = $null
    $snapPkg = ''; $snapMs = 0
    foreach ($raw in $lines) {
        $line = $raw.TrimEnd("`r")
        if ($line -match '\[TREE\]\s*═+\s*(.+?)\s*第\s*(\d+)\s*ms\s*快照') {
            $snapPkg = $Matches[1]; $snapMs = [int]$Matches[2]
            $cur = $null
            continue
        }
        if ($line -match '^屏幕\s*(\d+)x(\d+)\s+根窗口\s*pkg=(.*)$') {
            $cur = [pscustomobject]@{
                pkg = $snapPkg; ms = $snapMs; w = [int]$Matches[1]; h = [int]$Matches[2]
                nodes = New-Object System.Collections.ArrayList
            }
            [void]$trees.Add($cur)
            continue
        }
        if ($null -eq $cur) { continue }
        if ($line -match '^(\s*)(\S+)\s+\[(-?\d+),(-?\d+)\s*→\s*(-?\d+),(-?\d+)\](.*)$') {
            $indent = $Matches[1].Length
            $rest = $Matches[7]
            $node = [pscustomobject]@{
                d = [int]([math]::Floor($indent / 2))
                c = $Matches[2]
                l = [int]$Matches[3]; t = [int]$Matches[4]
                r = [int]$Matches[5]; b = [int]$Matches[6]
                k = $rest.Contains('可点')
                v = -not $rest.Contains('不可见')
                i = ''
                tx = ''
                ds = ''
            }
            if ($rest -match 'id=([^\s]+)') { $node.i = $Matches[1] }
            if ($rest -match 'text="(.*?)"(\s+desc=|$)') { $node.tx = $Matches[1] }
            if ($rest -match 'desc="(.*?)"\s*$') { $node.ds = $Matches[1] }
            [void]$cur.nodes.Add($node)
        }
    }
    return $trees
}

function Esc([string]$s) {
    if ($null -eq $s) { return '' }
    $s.Replace('\', '\\').Replace('"', '\"').Replace("`r", '').Replace("`n", ' ')
}

# 目标：真实广告 App（csv 里的 key -> 期望包含的 pkg 片段）
$want = [ordered]@{
    'xunlei-5s'    = 'com.xunlei'
    'zhihu-btnskip'= 'com.zhihu'
    'cloudmusic'   = 'com.netease.cloudmusic'
    'waimai-meituan' = 'com.sankuai.meituan.takeoutnew'
    'jrapp-jd'     = 'com.jd.jrapp'
    'netdisk'      = 'com.baidu.netdisk'
    'douyin-noskip'= 'com.ss.android.ugc.aweme'
    'intro-misclick' = 'com.qingkong.sky'
    'browser-plain' = 'com.android.browser'
}
$best = @{}

foreach ($f in $srcFiles) {
    if (-not (Test-Path $f)) { continue }
    $lines = [IO.File]::ReadAllLines($f, [Text.Encoding]::UTF8)
    foreach ($t in (Parse-Trees $lines)) {
        if ($t.nodes.Count -lt 3) { continue }
        foreach ($k in $want.Keys) {
            if ($t.pkg -notlike "*$($want[$k])*") { continue }
            $skip = $t.nodes | Where-Object { $_.tx -match '跳过|skip' -or $_.ds -match '跳过|skip' } | Select-Object -First 1
            $score = $t.nodes.Count + $(if ($skip) { 1000 } else { 0 })
            if (-not $best.ContainsKey($k) -or $score -gt $best[$k].score) {
                $best[$k] = @{ score = $score; tree = $t; hasSkip = [bool]$skip }
            }
        }
    }
}

"=== 选中夹具 ==="
foreach ($k in $best.Keys) {
    $b = $best[$k]; $t = $b.tree
    $nodesJson = ($t.nodes | ForEach-Object {
        $parts = @()
        $parts += "`"d`":$($_.d)"
        $parts += "`"c`":`"$(Esc $_.c)`""
        $parts += "`"r`":[$($_.l),$($_.t),$($_.r),$($_.b)]"
        if ($_.k) { $parts += "`"k`":true" }
        if (-not $_.v) { $parts += "`"v`":false" }
        if ($_.i) { $parts += "`"i`":`"$(Esc $_.i)`"" }
        if ($_.tx) { $parts += "`"t`":`"$(Esc $_.tx)`"" }
        if ($_.ds) { $parts += "`"s`":`"$(Esc $_.ds)`"" }
        '{' + ($parts -join ',') + '}'
    }) -join ",`n    "
    $json = @"
{
  "name": "$k",
  "pkg": "$(Esc $t.pkg)",
  "screen": [$($t.w), $($t.h)],
  "hasSkip": $($b.hasSkip.ToString().ToLower()),
  "nodes": [
    $nodesJson
  ]
}
"@
    $path = Join-Path $outDir "$k.json"
    [IO.File]::WriteAllText($path, $json, (New-Object System.Text.UTF8Encoding($false)))
    "{0,-16} <- {1}  {2}ms  节点={3}  有跳过={4}  {5} bytes" -f $k, $t.pkg, $t.ms, $t.nodes.Count, $b.hasSkip, (Get-Item $path).Length
}
