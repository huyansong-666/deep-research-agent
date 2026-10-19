# =====================================================================
#  跑框架压测（bench profile：Mock ChatModel + Mock EmbeddingModel）
#
#  用法：
#    .\scripts\bench.ps1                       # 默认 500 任务 / 50 并发
#    .\scripts\bench.ps1 -Total 1000 -Concurrency 100
#    .\scripts\bench.ps1 -Total 200 -Concurrency 20 -Port 8081
#
#  说明：压的是「调度框架本身」，不含真实模型与搜索的网络耗时。
#        必须同时替换 ChatModel 和 EmbeddingModel，否则向量路会真打
#        DashScope embedding 接口（1000 任务 ≈ 2000+ 次调用）触发 429，
#        压出来的数字不可信 —— bench profile 已经两者都打桩了。
# =====================================================================
param(
    [int]$Total = 500,
    [int]$Concurrency = 50,
    [int]$Port = 8081,
    [switch]$KeepServerRunning   # 传了就 bench.exit=false，跑完服务继续挂着
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot

$JAVA_HOME_21 = 'C:\Users\hys06\.jdks\ms-21.0.12.1'
$JAR = 'target\deep-research-agent-1.0.0.jar'
$java = Join-Path $JAVA_HOME_21 'bin\java.exe'
if (-not (Test-Path $java)) { $java = 'java' }

if (-not (Test-Path $JAR)) {
    Write-Host 'jar 不存在，先编译...' -ForegroundColor Yellow
    $env:JAVA_HOME = $JAVA_HOME_21
    & 'C:\Users\hys06\maven\apache-maven-3.9.4\bin\mvn.cmd' -B -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw 'Maven 构建失败' }
}

if (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue) {
    throw "端口 $Port 已被占用，换个 -Port 或先停掉旧实例"
}

$exitFlag = if ($KeepServerRunning) { 'false' } else { 'true' }
New-Item -ItemType Directory -Force 'bench-results' | Out-Null
$log = "bench-results\bench-$Total-$Concurrency.log"
$errLog = "$log.err"

Write-Host "跑压测：total=$Total concurrency=$Concurrency" -ForegroundColor Cyan
Write-Host "日志：$log" -ForegroundColor DarkGray

# 用 Start-Process 的重定向（直接写原始字节），而不是 PowerShell 的 *> 捕获：
# 后者会先用控制台编码去解码 JVM 的 stdout，中文会被写成乱码。
$jvmArgs = @(
    # JDK 18+ 里 file.encoding 默认已是 UTF-8，但【标准输出】的编码跟的是 Windows 控制台代码页
    # （中文系统是 GBK）。只设 file.encoding 不够，必须显式指定 stdout/stderr 编码，
    # 否则写进日志的中文是 GBK，读出来就是乱码。
    '-Dfile.encoding=UTF-8',
    '-Dstdout.encoding=UTF-8',
    '-Dstderr.encoding=UTF-8',
    '-jar', $JAR,
    '--spring.profiles.active=bench,local',
    '--spring.ai.mcp.client.enabled=false',
    "--server.port=$Port",
    "--bench.total=$Total",
    "--bench.concurrency=$Concurrency",
    "--bench.exit=$exitFlag"
)

$proc = Start-Process -FilePath $java -ArgumentList $jvmArgs `
    -WorkingDirectory $repoRoot -NoNewWindow -Wait -PassThru `
    -RedirectStandardOutput (Join-Path $repoRoot $log) `
    -RedirectStandardError (Join-Path $repoRoot $errLog)

Write-Host "`nJVM EXIT=$($proc.ExitCode)" -ForegroundColor DarkGray
Get-Content (Join-Path $repoRoot $log) -Tail 14 -Encoding UTF8
