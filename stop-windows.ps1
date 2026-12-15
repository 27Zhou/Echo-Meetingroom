# =============================================================================
# EchoMeetingRoom Windows 一键停止
#   结束应用进程 → 清理本项目的 ffmpeg/whisper 残留（释放摄像头/麦克风）
#   → 关闭本项目的便携 MariaDB
# =============================================================================
$ErrorActionPreference = 'Continue'
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $Root
$Parent = Split-Path $Root -Parent
$runDir = Join-Path $Root '.run'

function Info([string]$m) { Write-Host "  $m" }
function Ok([string]$m)   { Write-Host "  [OK] $m" -ForegroundColor Green }
function Warn([string]$m) { Write-Host "  [WARN] $m" -ForegroundColor Yellow }

Write-Host ""
Write-Host "==> EchoMeetingRoom Windows 停止" -ForegroundColor Cyan

# -----------------------------------------------------------------------------
# 1. 结束应用进程（按 PID 文件 + 命令行特征双重匹配，避免误杀其它 Java 程序）
# -----------------------------------------------------------------------------
$stopped = 0
$pidFile = Join-Path $runDir 'app.win.pid'
if (Test-Path $pidFile) {
    $appPid = (Get-Content $pidFile -Raw -ErrorAction SilentlyContinue)
    if ($appPid -match '^\d+$') {
        $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$($appPid.Trim())" -ErrorAction SilentlyContinue
        if ($proc -and $proc.CommandLine -match 'com\.meeting\.MainApp') {
            Stop-Process -Id $proc.ProcessId -Force -ErrorAction SilentlyContinue
            $stopped++
        }
    }
    Remove-Item $pidFile -Force -ErrorAction SilentlyContinue
}
$javaProcs = Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -and $_.CommandLine -match 'com\.meeting\.MainApp' }
foreach ($p in @($javaProcs)) {
    Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
    $stopped++
}
if ($stopped -gt 0) { Ok "已结束应用进程（$stopped 个）" } else { Info '应用未在运行' }

# -----------------------------------------------------------------------------
# 2. 清理本项目残留的 ffmpeg / whisper 进程
# -----------------------------------------------------------------------------
$killed = 0
$capture = @(Get-Process -Name ffmpeg, whisper-cli -ErrorAction SilentlyContinue)
foreach ($sp in $capture) {
    $cim = Get-CimInstance Win32_Process -Filter "ProcessId=$($sp.Id)" -ErrorAction SilentlyContinue
    $cmd = [string]$cim.CommandLine
    if (-not $cmd) { continue }
    if ($cmd.Contains($Root) -or
        $cmd -match 'data[/\\](videos|audio|tmp)' -or
        $cmd -match '-f mjpeg tcp://127\.0\.0\.1:' -or
        $cmd -match 'ggml-') {
        Stop-Process -Id $sp.Id -Force -ErrorAction SilentlyContinue
        $killed++
    }
}
if ($killed -gt 0) { Ok "已清理 $killed 个采集进程（摄像头/麦克风已释放）" } else { Info '没有残留采集进程' }

# -----------------------------------------------------------------------------
# 3. 关闭工作区便携 MariaDB（只匹配本项目 .tools\mariadb 下的进程）
# -----------------------------------------------------------------------------
$mariaProcs = Get-CimInstance Win32_Process -Filter "Name='mariadbd.exe' OR Name='mysqld.exe'" -ErrorAction SilentlyContinue |
    Where-Object {
        $_.ExecutablePath -and
        ($_.ExecutablePath -like "*$Parent\.tools\mariadb\*" -or
         $_.ExecutablePath -like "$Root\*")
    }
foreach ($mp in @($mariaProcs)) {
    Stop-Process -Id $mp.ProcessId -Force -ErrorAction SilentlyContinue
    Ok "已关闭便携 MariaDB（PID=$($mp.ProcessId)）"
}

# 清理实例锁文件（进程已退出后文件仅剩占位作用）
$lock = Join-Path $Root 'data\.application.lock'
if (Test-Path $lock) { Remove-Item $lock -Force -ErrorAction SilentlyContinue }

Write-Host ""
exit 0
