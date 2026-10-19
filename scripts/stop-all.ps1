# =====================================================================
#  停止 Deep Research Agent 全栈
#
#  用法：
#    .\scripts\stop-all.ps1              # 停应用 + Qdrant 容器 + Redis
#    .\scripts\stop-all.ps1 -WithDocker  # 连 Docker Desktop 一起关
# =====================================================================
param(
    [switch]$WithDocker,
    [int]$Port = 8080
)

$ErrorActionPreference = 'Continue'
$repoRoot = Split-Path -Parent $PSScriptRoot
$DOCKER = Join-Path $env:LOCALAPPDATA 'Programs\DockerDesktop\resources\bin\docker.exe'

function Step($m) { Write-Host "`n$m" -ForegroundColor Cyan }

# ---------------------------------------------------------------- 应用
Step '停止应用（Java）'
$killed = 0
Get-CimInstance Win32_Process -Filter "Name='java.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -like '*deep-research-agent*' } |
    ForEach-Object {
        Write-Host "    杀掉 java PID $($_.ProcessId)"
        Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue
        $killed++
    }
if ($killed -eq 0) { Write-Host '    没有正在运行的应用实例' -ForegroundColor DarkGray }

# -------------------------------------------------------------- Qdrant
Step '停止 Qdrant 容器'
if (Test-Path $DOCKER) {
    & $DOCKER info *> $null
    if ($LASTEXITCODE -eq 0) {
        $running = & $DOCKER ps --filter 'name=^qdrant$' --format '{{.Names}}'
        if ($running -eq 'qdrant') {
            & $DOCKER stop qdrant | Out-Null
            Write-Host '    容器 qdrant 已停止（数据保留在 volume qdrant_storage，下次 start 直接复用）' -ForegroundColor DarkGray
        } else {
            Write-Host '    容器 qdrant 本来就没在跑' -ForegroundColor DarkGray
        }
    } else {
        Write-Host '    Docker daemon 没在运行，跳过' -ForegroundColor DarkGray
    }
} else {
    Write-Host '    找不到 docker CLI，跳过' -ForegroundColor DarkGray
}

# --------------------------------------------------------------- Redis
Step '停止 Redis'
$redis = Get-Process redis-server -ErrorAction SilentlyContinue
if ($redis) {
    $redis | ForEach-Object { Write-Host "    杀掉 redis-server PID $($_.Id)"; Stop-Process -Id $_.Id -Force }
} else {
    Write-Host '    Redis 本来就没在跑' -ForegroundColor DarkGray
}

# -------------------------------------------------------------- Docker
if ($WithDocker) {
    Step '停止 Docker Desktop'
    Get-Process 'Docker Desktop', 'com.docker.backend', 'com.docker.build' -ErrorAction SilentlyContinue |
        ForEach-Object { Write-Host "    杀掉 $($_.ProcessName) PID $($_.Id)"; Stop-Process -Id $_.Id -Force -ErrorAction SilentlyContinue }
    Write-Host '    注意：WSL 的 docker-desktop 发行版可能还残留，可用 `wsl --shutdown` 彻底关掉' -ForegroundColor DarkGray
}

Write-Host "`n全部停止完成。" -ForegroundColor Green
Write-Host "数据保留：Qdrant 向量在 Docker volume qdrant_storage；Redis 快照在 C:\tools\redis-data" -ForegroundColor DarkGray
