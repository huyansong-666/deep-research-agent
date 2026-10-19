# =====================================================================
#  一键启动 Deep Research Agent 全栈
#
#  启动顺序：Docker daemon → Qdrant 容器 → Redis → 应用
#  任意一步已经在跑就跳过（幂等，可以反复执行）
#
#  用法：
#    .\scripts\start-all.ps1                 # 起全部，应用前台跑（看得到日志，Ctrl+C 停应用）
#    .\scripts\start-all.ps1 -SkipApp        # 只起依赖（Docker+Qdrant+Redis）
#    .\scripts\start-all.ps1 -Profile bench  # 用 bench profile（Mock 模型，用来压测）
#    .\scripts\start-all.ps1 -Background      # 应用也在后台跑
# =====================================================================
param(
    [switch]$SkipApp,
    [switch]$Background,
    [string]$Profile = 'local',
    [int]$Port = 8080
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot

$DOCKER = Join-Path $env:LOCALAPPDATA 'Programs\DockerDesktop\resources\bin\docker.exe'
$DOCKER_DESKTOP = Join-Path $env:LOCALAPPDATA 'Programs\DockerDesktop\Docker Desktop.exe'
$REDIS_HOME = 'C:\Program Files (x86)\redis\Redis-x64-5.0.9'
$REDIS_DATA = 'C:/tools/redis-data'
$JAVA_HOME_21 = 'C:\Users\hys06\.jdks\ms-21.0.12.1'
$JAR = 'target\deep-research-agent-1.0.0.jar'

function Test-Port([int]$p) {
    [bool](Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue)
}
function Step($n, $m) { Write-Host "`n[$n] $m" -ForegroundColor Cyan }
function Ok($m)   { Write-Host "    OK  $m" -ForegroundColor Green }
function Warn($m) { Write-Host "    --  $m" -ForegroundColor Yellow }

Write-Host '=========================================' -ForegroundColor White
Write-Host ' Deep Research Agent 一键启动' -ForegroundColor White
Write-Host '=========================================' -ForegroundColor White

# ---------------------------------------------------------------- 1. Docker
Step '1/4' 'Docker daemon'
$dockerUp = $false
if (Test-Path $DOCKER) {
    & $DOCKER info --format '{{.ServerVersion}}' *> $null
    $dockerUp = ($LASTEXITCODE -eq 0)
}
if ($dockerUp) {
    Ok "已在运行（$(& $DOCKER info --format '{{.ServerVersion}}'))"
} elseif (Test-Path $DOCKER_DESKTOP) {
    Warn '未运行，正在启动 Docker Desktop（首次可能要 1-2 分钟）...'
    Start-Process -FilePath $DOCKER_DESKTOP | Out-Null
    for ($i = 1; $i -le 30; $i++) {
        Start-Sleep -Seconds 6
        & $DOCKER info --format '{{.ServerVersion}}' *> $null
        if ($LASTEXITCODE -eq 0) { $dockerUp = $true; break }
        if ($i % 5 -eq 0) { Write-Host "      ...等待中 $($i*6)s" }
    }
    if ($dockerUp) { Ok 'Docker daemon 就绪' } else { throw 'Docker daemon 启动超时' }
} else {
    throw "找不到 Docker Desktop：$DOCKER_DESKTOP"
}

# ------------------------------------------------------------- 2. Qdrant
Step '2/4' 'Qdrant（Docker 容器）'
$running = & $DOCKER ps --filter 'name=^qdrant$' --format '{{.Names}}'
if ($running -eq 'qdrant') {
    Ok '容器 qdrant 已在运行（6333/6334）'
} else {
    $exists = & $DOCKER ps -a --filter 'name=^qdrant$' --format '{{.Names}}'
    if ($exists -eq 'qdrant') {
        & $DOCKER start qdrant | Out-Null
        Ok '已启动已存在的容器 qdrant'
    } else {
        Warn '容器不存在，从镜像创建...'
        & $DOCKER run -d --name qdrant -p 6333:6333 -p 6334:6334 `
            -v qdrant_storage:/qdrant/storage qdrant/qdrant:latest | Out-Null
        Ok '已创建并启动容器 qdrant'
    }
    Start-Sleep -Seconds 5
}
$q = try { (Invoke-WebRequest 'http://localhost:6333/readyz' -UseBasicParsing -TimeoutSec 5).StatusCode } catch { 0 }
if ($q -eq 200) { Ok 'Qdrant /readyz 通过' } else { Warn "Qdrant 还没就绪（可能需要几秒），继续" }

# -------------------------------------------------------------- 3. Redis
Step '3/4' 'Redis'
if (Test-Port 6379) {
    Ok '已在运行（6379）'
} elseif (Test-Path "$REDIS_HOME\redis-server.exe") {
    Warn '未运行，正在启动...'
    if (-not (Test-Path 'C:\tools\redis-data')) { New-Item -ItemType Directory -Force 'C:\tools\redis-data' | Out-Null }
    # 必须用 cmd /c start 拉起：实测直接 Start-Process 时进程活着但不监听 6379
    & cmd.exe /c "start `"redis`" /MIN `"$REDIS_HOME\redis-server.exe`" `"$REDIS_HOME\redis.windows.conf`" --dir $REDIS_DATA"
    Start-Sleep -Seconds 5
    if (Test-Port 6379) { Ok 'Redis 已启动' } else { Warn 'Redis 启动失败 —— 不致命，应用会降级到本地 Caffeine' }
} else {
    Warn "找不到 redis-server.exe —— 不致命，应用会降级到本地 Caffeine"
}

if ($SkipApp) {
    Write-Host "`n依赖已就绪（-SkipApp，未启动应用）" -ForegroundColor Green
    exit 0
}

# ---------------------------------------------------------------- 4. 应用
Step '4/4' "应用（profile=$Profile, port=$Port）"
if (Test-Port $Port) { throw "端口 $Port 已被占用，先停掉旧实例（.\scripts\stop-all.ps1）" }

if (-not (Test-Path $JAR)) {
    Warn "jar 不存在，先编译..."
    $env:JAVA_HOME = $JAVA_HOME_21
    & 'C:\Users\hys06\maven\apache-maven-3.9.4\bin\mvn.cmd' -B -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw 'Maven 构建失败' }
}

$java = Join-Path $JAVA_HOME_21 'bin\java.exe'
if (-not (Test-Path $java)) { $java = 'java' }

$javaArgs = @('-jar', $JAR, "--spring.profiles.active=$Profile", "--server.port=$Port")
if ($Background) {
    Start-Process -FilePath $java -ArgumentList $javaArgs -WorkingDirectory $repoRoot -WindowStyle Minimized | Out-Null
    for ($i = 1; $i -le 20; $i++) {
        Start-Sleep -Seconds 3
        if (Test-Port $Port) { break }
    }
    if (Test-Port $Port) {
        Write-Host "`n全部就绪，应用在后台运行。" -ForegroundColor Green
        Write-Host "  健康检查 : http://localhost:$Port/actuator/health"
        Write-Host "  指标     : http://localhost:$Port/actuator/prometheus"
        Write-Host "  停止     : .\scripts\stop-all.ps1"
    } else { throw '应用启动超时' }
} else {
    Write-Host ''
    Write-Host '全部就绪，应用以前台方式运行（Ctrl+C 停止应用）。' -ForegroundColor Green
    Write-Host "  健康检查 : http://localhost:$Port/actuator/health" -ForegroundColor Gray
    Write-Host "  调用示例 : curl -X POST http://localhost:$Port/api/research/run -H `"Content-Type: application/json`" -d '{\`"question\`":\`"Java 21 虚拟线程\`"}'" -ForegroundColor Gray
    Write-Host ''
    & $java @javaArgs
}
