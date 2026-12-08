# R4：Detector.kt 三段拆分（读节点 / 打分素材 / 打分+选目标）
# 原则：逐行复制，不重打一个字；只改 private -> internal；编码 UTF-8 无 BOM 保持原样。
$ErrorActionPreference = "Stop"
$dir = "E:\DeepSeek Harness Work\SkipAd\app\src\main\java\com\littlesauce\skipad"
$src = Join-Path $dir "Detector.kt"

$bytes = [IO.File]::ReadAllBytes($src)
$hasBom = ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)
$text = [Text.Encoding]::UTF8.GetString($bytes)
if ($hasBom) { $text = $text.Substring(1) }
$crlf = $text.Contains("`r`n")
$L = if ($crlf) { $text -split "`r`n" } else { $text -split "`n" }
"BOM=$hasBom CRLF=$crlf lines=$($L.Count)"

function Seg([int]$from, [int]$to) { return $L[($from-1)..($to-1)] }

# 行号断言（防止源码变动后切错位置）
$expect = @{
  130 = "    // ------------------------------------------------------------------ 阈值"
  132 = "    private const val MAX_NODES = 12000"
  306 = "    )"
  302 = "    @Volatile private var custDbgAt = 0L"
  406 = "    private class Ctx("
  534 = "    // ------------------------------------------------------------------ 遍历"
  608 = "    }.getOrNull()"
  1033 = "    private fun isOffscreen(r: Rect, w: Int, h: Int): Boolean {"
}
foreach ($k in $expect.Keys) {
  $actual = $L[$k-1].TrimEnd()
  if ($actual -ne $expect[$k].TrimEnd()) { throw "行 $k 断言失败：[$actual]" }
}

function ToInternal([string[]]$lines) {
  $out = foreach ($l in $lines) { $l -replace '^(\s*)private (const val|val|fun|var|class) ', '$1internal $2 ' }
  return [string[]]$out
}

$sep = if ($crlf) { "`r`n" } else { "`n" }

# ---------------- DetectorTables.kt ----------------
$tablesHeader = @(
  "package com.littlesauce.skipad",
  "",
  "import java.util.Locale",
  "",
  "/**",
  " * 开屏广告识别用的「打分素材」（R4 从 `Detector.kt` 原样搬出，一个字符都没改）。",
  " *",
  " * 分三类：",
  " *   1) 阈值常量（`MAX_NODES` / `BUDGET_MS` / `HINT_PASS` / `WEAK_PASS`）；",
  " *   2) 文本规则（`STRONG_CN` / `STRONG_EN` / 倒计时正则 / 危险词黑名单）；",
  " *   3) viewId 词表（整屏广告壳、弱佐证、自证 id、SDK 前缀 + 语义词、通用 id）。",
  " *",
  " * 这里是**同包顶层 internal 声明**，所以 `Detector` 里依旧直接按名字引用，",
  " * 调用点一行都不用改；将来调阈值/加词表也只动这个文件。",
  " */"
) + (ToInternal (Seg 130 301)) + (ToInternal (Seg 303 306))

# ---------------- DetectorTree.kt ----------------
$treeHeader = @(
  "package com.littlesauce.skipad",
  "",
  "import android.graphics.Rect",
  "import android.os.SystemClock",
  "import android.view.accessibility.AccessibilityNodeInfo",
  "",
  "/**",
  " * 「读节点」这一段（R4 从 `Detector.kt` 原样搬出）。",
  " *",
  " * 职责边界：只负责**把无障碍树读一遍**（遍历、折叠重复子树、节点指纹、越界过滤）",
  " * 以及遍历过程本身要攒的 `Ctx` 统计袋；**不做打分、不做取舍** ——",
  " * 打分在 `Detector.inspect`，选目标在 `Detector.decide`。",
  " *",
  " * 同包顶层 internal：`Ctx` / `walk` / `nodeSig` / `isOffscreen` 在 `Detector` 里",
  " * 依旧按名字直接用，调用点不变。",
  " */"
) + (ToInternal (Seg 406 608)) + @("") + (ToInternal (Seg 1032 1037))

# ---------------- 写两个新文件 ----------------
function WriteKt([string]$path, [string[]]$lines) {
  $body = ($lines -join $sep) + $sep
  [IO.File]::WriteAllText($path, $body, (New-Object Text.UTF8Encoding($false)))
}
WriteKt (Join-Path $dir "DetectorTables.kt") $tablesHeader
WriteKt (Join-Path $dir "DetectorTree.kt") $treeHeader

# ---------------- 从 Detector.kt 删掉搬走的行 ----------------
$drop = @()
$drop += (130..301)
$drop += (303..306)
$drop += (406..608)
$drop += (1032..1037)
$keep = New-Object 'System.Collections.Generic.List[string]'
for ($i = 1; $i -le $L.Count; $i++) { if ($drop -notcontains $i) { $keep.Add($L[$i-1]) } }
$newText = ($keep -join $sep)
# walk 已经搬到另一个文件，inspect 必须对它可见
$newText = $newText -replace '(?m)^(\s*)private fun inspect\(node: AccessibilityNodeInfo, ctx: Ctx\)', '$1internal fun inspect(node: AccessibilityNodeInfo, ctx: Ctx)'
[IO.File]::WriteAllText($src, $newText, (New-Object Text.UTF8Encoding($false)))

# ---------------- 校验 ----------------
$after = [IO.File]::ReadAllText($src, [Text.Encoding]::UTF8)
"Detector.kt lines: $($L.Count) -> $(($after -split $(if($crlf){"`r`n"}else{"`n"})).Count)"
"Detector.kt has BOM: $(([IO.File]::ReadAllBytes($src))[0] -eq 0xEF)"
"Detector.kt 残留 private class Ctx: $($after.Contains('private class Ctx'))"
"Detector.kt 残留 private fun walk: $($after.Contains('private fun walk'))"
"Detector.kt inspect internal: $($after.Contains('internal fun inspect(node: AccessibilityNodeInfo, ctx: Ctx)'))"
foreach ($f in "DetectorTables.kt","DetectorTree.kt") {
  $b = [IO.File]::ReadAllBytes((Join-Path $dir $f))
  $t = [Text.Encoding]::UTF8.GetString($b)
  "$f bytes=$($b.Length) bom=$($b[0] -eq 0xEF) lines=$(($t -split $(if($crlf){"`r`n"}else{"`n"})).Count) mojibake=$([regex]::Matches($t,'锛|鐨|灞').Count)"
}
