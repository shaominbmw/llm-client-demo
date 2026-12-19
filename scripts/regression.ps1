# Regression check for the RAG project (4.3).
#
# What it does:
#   1. runs GoldenEvalDemo   (retrieval: Hit@K / MRR)
#   2. runs AnswerEvalDemo   (answer: faithfulness / relevance / context_precision / marker / refusal)
#   3. compares the structured results against doc/eval/baseline.json
#   4. fails (exit 1) when a metric drops more than its tolerance
#
# Usage (from repo root):
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts/regression.ps1
#   ... -SkipAnswer        skip the answer eval (saves ~8 min)
#   ... -UseExisting       compare the JSON files already in target/ without running anything
#   ... -UpdateBaseline    write the current results as the new baseline
#
# NOTE: keep this file ASCII-only. Windows PowerShell 5.1 reads .ps1 as ANSI.

param(
    [switch]$SkipAnswer,
    [switch]$UseExisting,
    [switch]$UpdateBaseline
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$mvn = 'D:\MySoftWare\IntelliJ-IDEA-Community\plugins\maven\lib\maven3\bin\mvn.cmd'
if (-not (Test-Path $mvn)) {
    $cmd = Get-Command mvn -ErrorAction SilentlyContinue
    if ($cmd) { $mvn = $cmd.Source } else { Write-Host 'mvn not found'; exit 2 }
}

$env:MAVEN_OPTS = '-Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8'
# 基线是「云端 deepseek 生成」的；llm.yaml 的 default 现在可能是 local。
# 回归默认固定用 deepseek 生成，避免换成本地模型后误报回归。
# （要评本地模型，自己设 LLM_DEFAULT=local 再跑，并另存基线）
if (-not $env:LLM_DEFAULT) { $env:LLM_DEFAULT = 'deepseek' }
if (-not $env:DEEPSEEK_API_KEY) {
    $k = (Get-ItemProperty 'HKCU:\Environment' -ErrorAction SilentlyContinue).DEEPSEEK_API_KEY
    if ($k) { $env:DEEPSEEK_API_KEY = $k }
}

$baselinePath = Join-Path $root 'doc\eval\baseline.json'
$goldenPath = Join-Path $root 'target\golden-eval.json'
$answerPath = Join-Path $root 'target\answer-eval-v1.json'

function Test-Url([string]$url) {
    $r = & curl.exe -sS --max-time 3 $url 2>$null
    return ($r -match 'ok')
}

if (-not $UseExisting) {
    foreach ($u in @('http://127.0.0.1:8001/health', 'http://127.0.0.1:8002/health')) {
        if (-not (Test-Url $u)) { Write-Host "service not ready: $u"; exit 2 }
    }
    Push-Location $root
    try {
        Write-Host '== compiling =='
        & $mvn -B -q test-compile *> 'target\regression-compile.log'
        if ($LASTEXITCODE -ne 0) { Write-Host "compile failed, exit=$LASTEXITCODE"; exit 2 }
        Write-Host '== running GoldenEvalDemo (retrieval) =='
        & $mvn -B -q exec:java '-Dexec.mainClass=com.wuxi.ai.rag.GoldenEvalDemo' '-Dexec.classpathScope=test' *> 'target\regression-golden.log'
        if ($LASTEXITCODE -ne 0) { Write-Host "GoldenEvalDemo failed, exit=$LASTEXITCODE"; exit 2 }
        if (-not $SkipAnswer) {
            Write-Host '== running AnswerEvalDemo (answer quality) =='
            & $mvn -B -q exec:java '-Dexec.mainClass=com.wuxi.ai.rag.AnswerEvalDemo' '-Dexec.classpathScope=test' *> 'target\regression-answer.log'
            if ($LASTEXITCODE -ne 0) { Write-Host "AnswerEvalDemo failed, exit=$LASTEXITCODE"; exit 2 }
        }
    } finally {
        Pop-Location
    }
}

if (-not (Test-Path $goldenPath)) { Write-Host "missing $goldenPath"; exit 2 }
$golden = Get-Content $goldenPath -Raw -Encoding UTF8 | ConvertFrom-Json
$gs = $golden.summary
$baseline = Get-Content $baselinePath -Raw -Encoding UTF8 | ConvertFrom-Json
$b = $baseline.retrieval
$t = $baseline.retrieval.tolerance

$rows = @()
$failed = $false

function Add-Check([string]$name, $cur, $base, $tol) {
    $status = 'OK'
    if ($null -eq $cur) { $status = 'MISSING' }
    elseif ([double]$cur -lt ([double]$base - [double]$tol)) { $status = 'REGRESSION' }
    $script:rows += [pscustomobject]@{
        metric = $name
        current = if ($null -eq $cur) { '-' } else { '{0:N3}' -f [double]$cur }
        baseline = '{0:N3}' -f [double]$base
        tolerance = '{0:N3}' -f [double]$tol
        status = $status
    }
    if ($status -eq 'REGRESSION' -or $status -eq 'MISSING') { $script:failed = $true }
}

Add-Check 'retrieval.hit1' $gs.hit1 $b.hit1 $t.hit1
Add-Check 'retrieval.hit3' $gs.hit3 $b.hit3 $t.hit3
Add-Check 'retrieval.hit5' $gs.hit5 $b.hit5 $t.hit5
Add-Check 'retrieval.mrr'  $gs.mrr  $b.mrr  $t.mrr

if (-not $SkipAnswer) {
    if (-not (Test-Path $answerPath)) { Write-Host "missing $answerPath"; exit 2 }
    $ans = Get-Content $answerPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $as = $ans.summary
    $ab = $baseline.answer
    $at = $baseline.answer.tolerance
    Add-Check 'answer.faithfulness'     $as.faithfulness     $ab.faithfulness     $at.faithfulness
    Add-Check 'answer.answerRelevance'  $as.answerRelevance  $ab.answerRelevance  $at.answerRelevance
    Add-Check 'answer.contextPrecision' $as.contextPrecision $ab.contextPrecision $at.contextPrecision
    Add-Check 'answer.markerHit'        $as.markerHit        $ab.markerHit        $at.markerHit
    Add-Check 'answer.refusalCorrect'   $as.refusalCorrect   $ab.refusalCorrect   $at.refusalCorrect
}

Write-Host ''
$rows | Format-Table -AutoSize | Out-String | Write-Host
Write-Host ("retrieval detail: hit1={0} hit3={1} hit5={2} mrr={3} avgMs={4}" -f $gs.hit1Count, $gs.hit3Count, $gs.hit5Count, $gs.mrr, $gs.avgMs)

if ($UpdateBaseline) {
    $cur = @{
        updatedAt = (Get-Date -Format 'yyyy-MM-dd')
        note = 'updated by scripts/regression.ps1 -UpdateBaseline'
        retrieval = @{
            hit1 = $gs.hit1; hit3 = $gs.hit3; hit5 = $gs.hit5; mrr = $gs.mrr; avgMs = $gs.avgMs
            tolerance = @{ hit1 = $t.hit1; hit3 = $t.hit3; hit5 = $t.hit5; mrr = $t.mrr }
        }
    }
    if (-not $SkipAnswer) {
        $cur.answer = @{
            faithfulness = $as.faithfulness; answerRelevance = $as.answerRelevance
            contextPrecision = $as.contextPrecision; markerHit = $as.markerHit
            refusalCorrect = $as.refusalCorrect
            tolerance = @{ faithfulness = $ab.tolerance.faithfulness; answerRelevance = $ab.tolerance.answerRelevance;
                           contextPrecision = $ab.tolerance.contextPrecision; markerHit = $ab.tolerance.markerHit;
                           refusalCorrect = $ab.tolerance.refusalCorrect }
        }
    }
    $cur | ConvertTo-Json -Depth 6 | Out-File $baselinePath -Encoding UTF8
    Write-Host "baseline updated: $baselinePath"
    exit 0
}

if ($failed) { Write-Host 'RESULT: REGRESSION DETECTED'; exit 1 }
Write-Host 'RESULT: PASS'
exit 0
