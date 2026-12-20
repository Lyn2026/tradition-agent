#!/usr/bin/env pwsh
# 编译并启动 tradition-agent（默认 8088）
param(
    [switch]$SkipBuild,
    [int]$Port = 8088,
    [string]$Model = "nanbeige-agent"
)

$ErrorActionPreference = "Stop"
Set-Location $PSScriptRoot

if (-not $SkipBuild) {
    Write-Host ">> mvn package" -ForegroundColor Cyan
    mvn -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw "构建失败" }
}

# Ollama 没起就拉起来
try {
    Invoke-RestMethod "http://127.0.0.1:11434/api/tags" -TimeoutSec 3 | Out-Null
    Write-Host ">> Ollama 在线" -ForegroundColor Green
} catch {
    Write-Host ">> Ollama 未启动，正在拉起" -ForegroundColor Yellow
    $exe = Join-Path $env:LOCALAPPDATA "Programs\Ollama\ollama.exe"
    if (Test-Path $exe) {
        Start-Process $exe -ArgumentList "serve" -WindowStyle Hidden
        Start-Sleep -Seconds 6
    } else {
        throw "找不到 ollama.exe，请手动启动 ollama serve"
    }
}

$existing = (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue).OwningProcess
if ($existing) {
    Write-Host ">> 端口 $Port 已被进程 $existing 占用，先停掉" -ForegroundColor Yellow
    Stop-Process -Id $existing -Force
    Start-Sleep -Seconds 2
}

Write-Host ">> 启动服务 http://127.0.0.1:$Port" -ForegroundColor Cyan
& java "-Dserver.port=$Port" "-Dagent.model=$Model" -jar "target\tradition-agent.jar"
