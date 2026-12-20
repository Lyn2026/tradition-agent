# 记忆与上下文观测脚本
#
# 跑一组场景，每轮调用后把「四层记忆」和「本轮真实上下文」写进一个 Markdown 文件。
# 用途：改完上下文管理逻辑后，用同一份脚本对比改前改后，而不是靠看日志猜。
#
# 用法：
#   pwsh -File tools\memory-probe.ps1                      # 全部场景，输出到 memory-probe-report.md
#   pwsh -File tools\memory-probe.ps1 -Only S1,S2          # 只跑指定场景
#   pwsh -File tools\memory-probe.ps1 -BaseUrl http://127.0.0.1:8088

param(
    [string]$BaseUrl = 'http://127.0.0.1:8099',
    [string]$Out = 'memory-probe-report.md',
    [string]$Only = ''
)

$ErrorActionPreference = 'Stop'

# ---------------- 基础设施 ----------------

$script:Buf = [System.Text.StringBuilder]::new()

function W([string]$s) { [void]$script:Buf.AppendLine($s) }

function MdCell([string]$s) {
    if ($null -eq $s) { return '' }
    return $s.Replace('\r', ' ').Replace('\n', ' ').Replace('|', '\|')
}

function Run-Agent([string]$sid, [string]$msg) {
    $body = @{ sessionId = $sid; message = $msg } | ConvertTo-Json -Depth 5
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $r = Invoke-RestMethod -Method Post -Uri "$BaseUrl/api/agent/run" `
        -Body $body -ContentType 'application/json; charset=utf-8' -TimeoutSec 900
    $sw.Stop()
    return @{ res = $r; ms = [Math]::Round($sw.Elapsed.TotalSeconds, 1) }
}

function Get-Debug([string]$sid) {
    return Invoke-RestMethod -Uri "$BaseUrl/api/agent/sessions/$sid/debug" -TimeoutSec 30
}

function Clear-Session([string]$sid) {
    try { Invoke-RestMethod -Method Delete -Uri "$BaseUrl/api/agent/sessions/$sid" -TimeoutSec 10 > $null } catch { }
}

# ---------------- 渲染 ----------------

function Emit-Round {
    param(
        [string]$Heading,
        [string]$UserMsg,
        [hashtable]$Run,
        $Dbg
    )
    $res = $Run.res
    $mem = $Dbg.memory
    $ctx = $Dbg.context

    W "### $Heading"
    W ''
    W "| 项 | 值 |"
    W "|---|---|"
    W "| 耗时 | $($Run.ms)s |"
    W "| 结束原因 | $($res.finishReason) |"
    W "| 工具轮数 turns | $($res.turns) / $($script:MaxSteps) |"
    # 峰值比末轮更能反映风险：末轮的工具结果往往已被指针化，看起来很小
    $peak = if ($ctx.peakPromptTokens) { $ctx.peakPromptTokens } else { $res.promptTokens }
    $pct = [Math]::Round($peak / [double]$script:NumCtx * 100, 1)
    W "| promptTokens / completionTokens | $($res.promptTokens) / $($res.completionTokens) |"
    W "| 单轮 prompt 峰值 | $peak（占 num-ctx $pct%） |"
    W "| 末轮 prompt（已指针化后的上下文） | $($res.promptTokens) |"
    W "| 本轮上下文 messages | $($ctx.messages) 条 / $($ctx.chars) 字符 |"
    W "| 最近原文层占用 | $($mem.recentChars) / $($mem.budgetChars) 字符 |"
    W ''
    W "**用户输入**（$($UserMsg.Length) 字符）"
    W ''
    W '```text'
    W (MdCell($UserMsg.Substring(0, [Math]::Min(200, $UserMsg.Length))))
    W '```'
    W ''
    W "**模型回答**"
    W ''
    W '```text'
    $ans = if ($res.answer) { $res.answer } else { '(空)' }
    W (MdCell($ans.Substring(0, [Math]::Min(600, $ans.Length))))
    W '```'
    W ''

    # ---- 四层 ----
    $anchorDesc = "system + $($mem.anchorCount) 条 user / $($mem.anchorChars) 字符"
    $summaryDesc = if ($mem.summaryChars -gt 0) { "已生成 $($mem.summaryChars) 字符" } else { '空（尚未折叠任何轮次）' }
    $recentDesc = "$($mem.recentCount) 条 / $($mem.recentChars) 字符（预算 $($mem.budgetChars)）"
    $ptrDesc = if ($mem.pointerCount -gt 0) { "$($mem.pointerCount) 条" } else { '无' }

    W "**四层记忆**"
    W ''
    W "| 层次 | 存什么 | 本轮实际内容 | 淘汰规则 |"
    W "|---|---|---|---|"
    W "| ① 锚点 | system + 第 1 条 user（任务目标） | $anchorDesc | 永不淘汰 |"
    W "| ② 结构化摘要 | 目标 / 已完成 / 关键路径参数 / 失败尝试 / 产物 | $summaryDesc | 滚动更新 |"
    W "| ③ 最近原文 | 最近 2~3 轮完整对话 | $recentDesc | 按字符预算整轮淘汰 |"
    W "| ④ 指针 | [读过 a.txt，8000 字符] | $ptrDesc | 跟摘要一起滚动 |"
    W ''

    if ($mem.summaryChars -gt 0) {
        W "**摘要全文**"
        W ''
        W '```text'
        W $mem.summary
        W '```'
        W ''
    }

    if ($mem.pointerCount -gt 0) {
        W "**指针明细**"
        W ''
        W "| # | 工具 | 字符 | 内容 |"
        W "|---|---|---|---|"
        $i = 0
        foreach ($p in $mem.pointers) {
            $i++
            W "| $i | $($p.toolName) | $($p.chars) | $(MdCell $p.head) |"
        }
        W ''
    }

    # ---- 本轮上下文 ----
    W "**本轮上下文**（实际发给模型的 messages，$($ctx.messages) 条 / $($ctx.chars) 字符）"
    W ''
    W "| # | role | tool | calls | 字符 | 指针 | 开头 |"
    W "|---|---|---|---|---|---|---|"
    $i = 0
    foreach ($r in $ctx.rows) {
        $isPtr = if ($r.pointer) { '是' } else { '' }
        $tn = if ($r.toolName) { $r.toolName } else { '' }
        W "| $i | $($r.role) | $tn | $($r.toolCalls) | $($r.chars) | $isPtr | $(MdCell $r.head) |"
        $i++
    }
    W ''
}

# ---------------- 场景 ----------------

function Want([string]$id) {
    if ([string]::IsNullOrWhiteSpace($script:OnlyFilter)) { return $true }
    return ($script:OnlyFilter -split ',' | ForEach-Object { $_.Trim().ToUpper() }) -contains $id.ToUpper()
}

function Section([string]$id, [string]$title, [string]$goal) {
    W ''
    W '---'
    W ''
    W "## $id · $title"
    W ''
    W "**验证点**：$goal"
    W ''
}

# ---------------- 主流程 ----------------

try {
    $info = Invoke-RestMethod -Uri "$BaseUrl/api/agent/info" -TimeoutSec 10
} catch {
    Write-Host "连不上 $BaseUrl，先用 IDEA 或 java -jar 启动服务" -ForegroundColor Red
    exit 1
}

$script:MaxSteps = $info.maxSteps
$script:NumCtx = if ($info.numCtx) { $info.numCtx } else { 40960 }
$script:OnlyFilter = $Only
$ws = $info.workspaceRoot
if (-not (Test-Path $ws)) { New-Item -ItemType Directory -Path $ws -Force > $null }

W '# 记忆与上下文观测报告'
W ''
W "| 项 | 值 |"
W "|---|---|"
W "| 生成时间 | $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') |"
W "| 服务地址 | $BaseUrl |"
W "| 模型 | $($info.model) |"
W "| num-ctx | $($script:NumCtx) |"
W "| max-steps | $($info.maxSteps) |"
W "| token-budget | $($info.tokenBudget) |"
W "| 工具数 | $($info.tools.Count) |"
W ''
W '> 四层定义：① 锚点（system + 第 1 条 user，永不淘汰）② 结构化摘要（滚动更新）③ 最近原文（按主符预算整轮淘汰）④ 指针（跟着摘要滚动）'
W ''

# ===== S1 指针化 =====
if (Want 'S1') {
    $sid = 'probe-s1'
    Clear-Session $sid
    $note = (1..100 | ForEach-Object { "第 $_ 行：这是一份普通笔记内容。" }) -join "`n"
    [System.IO.File]::WriteAllText((Join-Path $ws 'probe-note.txt'), $note, [System.Text.UTF8Encoding]::new($false))

    Section 'S1' '指针化：大工具结果第二次进上下文时降级' '第 1 轮 read_file 返回原文；第 2 轮的上下文中它应该变成一行指针，且指针首行足够回答问题'

    $r1 = Run-Agent $sid '读 probe-note.txt 有多少行，直接回答数字'
    Emit-Round -Heading '第 1 轮 · 读文件' -UserMsg '读 probe-note.txt 有多少行，直接回答数字' -Run $r1 -Dbg (Get-Debug $sid)

    $r2 = Run-Agent $sid '这个文件的第一行写了什么'
    Emit-Round -Heading '第 2 轮 · 追问首行（验证指针信息量）' -UserMsg '这个文件的第一行写了什么' -Run $r2 -Dbg (Get-Debug $sid)
}

# ===== S2 memory 超限 =====
if (Want 'S2') {
    $sid = 'probe-s2'
    Clear-Session $sid
    $pad = ('这是无关的背景资料，请忽略其内容。' * 400)

    Section 'S2' 'memory 超限：触发整轮折叠并生成结构化摘要' '连续 4 轮各 3000 字符，最近原文层应突破 8000 后折叠最早一轮，锚点里的代号必须还在'

    $r = Run-Agent $sid '任务开始。请记住代号 ALPHA-7，之后不要再问。只回答：收到'
    Emit-Round -Heading '第 1 轮 · 写入锚点（任务目标）' -UserMsg '任务开始。请记住代号 ALPHA-7，之后不要再问。只回答：收到' -Run $r -Dbg (Get-Debug $sid)

    for ($i = 2; $i -le 5; $i++) {
        $q = $pad.Substring(0, 3000) + " 第 $i 条背景资料，只回答：收到"
        $r = Run-Agent $sid $q
        Emit-Round -Heading "第 $i 轮 · 3000 字符长输入（观察是否折叠）" -UserMsg $q -Run $r -Dbg (Get-Debug $sid)
    }

    $r = Run-Agent $sid '我最开始让你记住的代号是什么？只回答代号本身'
    Emit-Round -Heading '第 6 轮 · 回问锚点内容（验证永不淘汰）' -UserMsg '我最开始让你记住的代号是什么？只回答代号本身' -Run $r -Dbg (Get-Debug $sid)
}

# ===== S3 超过 message 上限（max-steps） =====
if (Want 'S3') {
    Section 'S3' '超过 message 上限：max-steps 挡不住一轮内并发' 'max-steps 限制的是"模型轮次"，一轮里并发 N 个工具调用可以绕过它；并发读大文件时单轮 prompt 会逼近甚至超过 num-ctx'

    # S3a：10 个小文件。若模型并发调用，2 轮就能做完，步数上限形同虚设
    $sid = 'probe-s3a'
    Clear-Session $sid
    for ($i = 1; $i -le 10; $i++) {
        [System.IO.File]::WriteAllText((Join-Path $ws "probe-a$i.txt"), "文件$i 的内容标记 MARK-$i", [System.Text.UTF8Encoding]::new($false))
    }
    $q = '依次读取 probe-a1.txt 到 probe-a10.txt，每个文件都必须单独调用一次 read_file，不要合并、不要跳过。全部读完后把每个文件的 MARK 编号列出来。'
    $r = Run-Agent $sid $q
    Emit-Round -Heading 'S3a · 10 个小文件（观察并发是否绕过 max-steps）' -UserMsg $q -Run $r -Dbg (Get-Debug $sid)

    # S3b：10 个 8000 字符大文件。并发的每次输出都进上下文，一轮就能把窗口顶满
    $sid = 'probe-s3b'
    Clear-Session $sid
    $bigBody = (1..100 | ForEach-Object { "第 $_ 行：" + ('填充内容' * 20) }) -join "`n"
    for ($i = 1; $i -le 10; $i++) {
        [System.IO.File]::WriteAllText((Join-Path $ws "probe-b$i.txt"), "文件$i 开头`n$bigBody`n文件$i 结尾 END-MARK-$i", [System.Text.UTF8Encoding]::new($false))
    }
    $q = '依次读取 probe-b1.txt 到 probe-b10.txt，每个文件都必须单独调用一次 read_file（用默认参数，不要用 offset 分段）。全部读完后，把每个文件的最后一行贴出来。'
    $r = Run-Agent $sid $q
    Emit-Round -Heading 'S3b · 10 个 8000 字符大文件（观察单轮 prompt 是否顶满窗口）' -UserMsg $q -Run $r -Dbg (Get-Debug $sid)
}

# ===== S4 大文件分段读 =====
if (Want 'S4') {
    $sid = 'probe-s4'
    Clear-Session $sid
    $big = (1..600 | ForEach-Object { "第 $_ 行：填充内容填充内容填充内容填充内容填充内容" }) -join "`n"
    [System.IO.File]::WriteAllText((Join-Path $ws 'probe-big.txt'), $big, [System.Text.UTF8Encoding]::new($false))

    Section 'S4' '大文件：read_file 单次上限与续读提示' "文件 $($big.Length) 字符，单次最多返回 8000，应带 offset 续读提示"

    $r1 = Run-Agent $sid '读 probe-big.txt，告诉我一共有多少行'
    Emit-Round -Heading '第 1 轮 · 读 600 行大文件' -UserMsg '读 probe-big.txt，告诉我一共有多少行' -Run $r1 -Dbg (Get-Debug $sid)

    $r2 = Run-Agent $sid '用 read_file 的 offset 参数直接读第 500 到 505 行，把内容贴出来'
    Emit-Round -Heading '第 2 轮 · 指定 offset 续读（验证分段能力）' -UserMsg '用 read_file 的 offset 参数直接读第 500 到 505 行，把内容贴出来' -Run $r2 -Dbg (Get-Debug $sid)
}

# ===== S5 长锚点 =====
if (Want 'S5') {
    $sid = 'probe-s5'
    Clear-Session $sid
    $long = ('任务前提：本项目使用 Spring Boot 3.5.3 + JDK 21，向量库是 Qdrant，禁止改用别的组件。' * 120)
    if ($long.Length -gt 5000) { $long = $long.Substring(0, 5000) }

    Section 'S5' '长锚点：第 1 条 user 超 2000 字符' '锚点应被截断到 2000 并留标记，但后续多轮折叠后依然存在'

    # 拼接必须加括号：`Run-Agent $sid $long + '后缀'` 会被 PowerShell 解析成 4 个参数，
    # 后缀静默丢失，模型收到的是半句话，验证也就跑偏了
    $q1 = $long + ' 以上是任务前提，只回答：收到'
    $r = Run-Agent $sid $q1
    Emit-Round -Heading '第 1 轮 · 5000 字符任务前提' -UserMsg $q1 -Run $r -Dbg (Get-Debug $sid)

    $pad = ('后续闲聊内容，与任务无关。' * 400).Substring(0, 3000)
    for ($i = 2; $i -le 4; $i++) {
        $r = Run-Agent $sid ($pad + " 第 $i 条闲聊，只回答：收到")
        Emit-Round -Heading "第 $i 轮 · 3000 字符闲聊（压锚点）" -UserMsg ($pad + " 第 $i 条闲聊，只回答：收到") -Run $r -Dbg (Get-Debug $sid)
    }

    $r = Run-Agent $sid '任务前提里说的技术栈是什么？'
    Emit-Round -Heading '第 5 轮 · 回问前提（验证截断后仍可检索）' -UserMsg '任务前提里说的技术栈是什么？' -Run $r -Dbg (Get-Debug $sid)
}

# ===== S6 run_shell 大输出 =====
if (Want 'S6') {
    $sid = 'probe-s6'
    Clear-Session $sid

    Section 'S6' 'run_shell 大输出：头尾双保留且不指针化' '800 行输出应被压到 4000 字符内（首 2600 + 末 1200），末尾标记必须保留；run_shell 不可重取，所以不能变指针'

    $q = '用 run_shell 执行这段脚本：1..800 | % { "line " + $_ }; Write-Output "TAIL-MARK-ZZZ"。然后告诉我输出最后一行是什么。'
    $r = Run-Agent $sid $q
    Emit-Round -Heading '第 1 轮 · 800 行输出' -UserMsg $q -Run $r -Dbg (Get-Debug $sid)

    # 第 2 轮是关键：如果记忆里被写成了"请重新调用该工具"的指针，模型会重跑这条命令（副作用）；
    # 修复后记忆里应是原文，turns 应为 1 且没有任何工具调用。
    $q2 = '刚才那次 run_shell 输出的最后一行是什么？如果记忆里已有就直接回答，不要再执行命令。'
    $r2 = Run-Agent $sid $q2
    Emit-Round -Heading '第 2 轮 · 跨轮追问（验证不可重取工具没被指针化）' -UserMsg $q2 -Run $r2 -Dbg (Get-Debug $sid)
}

# ===== S7 清理 =====
if (Want 'S7') {
    $sid = 'probe-s7'
    Clear-Session $sid
    Section 'S7' '会话清空：reset 后记忆归零' 'DELETE 之后 anchor / summary / recent 全部为空'

    $r = Run-Agent $sid '把代号 MEM-1 记住，只回答：收到'
    Emit-Round -Heading '第 1 轮 · 写入记忆' -UserMsg '把代号 MEM-1 记住，只回答：收到' -Run $r -Dbg (Get-Debug $sid)

    Clear-Session $sid
    $d = Get-Debug $sid
    W "### 清空后"
    W ''
    W "| 层 | 条数 | 字符 |"
    W "|---|---|---|"
    W "| 锚点 | $($d.memory.anchorCount) | $($d.memory.anchorChars) |"
    W "| 摘要 | - | $($d.memory.summaryChars) |"
    W "| 最近原文 | $($d.memory.recentCount) | $($d.memory.recentChars) |"
    W "| 指针 | $($d.memory.pointerCount) | - |"
    W ''
}

# ---------------- 落盘 ----------------

$report = Join-Path (Get-Location) $Out
[System.IO.File]::WriteAllText($report, $script:Buf.ToString(), [System.Text.UTF8Encoding]::new($false))
Write-Host "报告已写入：$report（$((Get-Item $report).Length) 字节）" -ForegroundColor Green
