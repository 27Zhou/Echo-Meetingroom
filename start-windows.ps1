# =============================================================================
# EchoMeetingRoom Windows 一键启动（快速版）
#   - 自动定位 JDK 17+ / JavaFX / MySQL 驱动（不经过 Maven）
#   - 源码有改动时才用 javac 增量编译，否则直接启动
#   - 自动启动便携 MariaDB（纯英文短路径，避开中文路径 InnoDB 报错）
#   - 启动前清理上次崩溃/强杀遗留的 ffmpeg 进程，释放被占用的摄像头
# 用法：双击 一键启动.bat，或：
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\start-windows.ps1
# 可选参数：-Rebuild 强制重新编译；-NoCompile 跳过编译；-NoCameraProbe 跳过设备枚举
# =============================================================================
param(
    [switch]$Rebuild,
    [switch]$NoCompile,
    [switch]$NoCameraProbe,
    [switch]$NoPermissionPrompt,
    [int]$DbPort = 0
)

$ErrorActionPreference = 'Continue'
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $Root
$Parent = Split-Path $Root -Parent

function Info([string]$m) { Write-Host "  $m" }
function Ok([string]$m)   { Write-Host "  [OK] $m" -ForegroundColor Green }
function Warn([string]$m) { Write-Host "  [WARN] $m" -ForegroundColor Yellow }
function Fail([string]$m) { Write-Host "  [ERROR] $m" -ForegroundColor Red; exit 1 }

Write-Host ""
Write-Host "==> EchoMeetingRoom Windows 一键启动" -ForegroundColor Cyan

# -----------------------------------------------------------------------------
# 1. 定位 JDK 17+（优先工作区便携 JDK，其次系统安装目录）
# -----------------------------------------------------------------------------
function Get-JavaMajor([string]$exe) {
    try {
        $line = (cmd /c "`"$exe`" -version 2>&1" | Select-Object -First 1)
        if ($line -match '"1\.(\d+)') { return [int]$Matches[1] }
        if ($line -match '"(\d+)')    { return [int]$Matches[1] }
    } catch { }
    return 0
}

$jdkCandidates = @()
if ($env:ECHO_JAVA_HOME) { $jdkCandidates += $env:ECHO_JAVA_HOME }
if ($env:JAVA_HOME)      { $jdkCandidates += $env:JAVA_HOME }
foreach ($p in @(
        'C:\Program Files\Java\jdk-21',
        'C:\Program Files\Java\jdk-22',
        'C:\Program Files\Java\jdk-17')) {
    $jdkCandidates += $p
}
if (Test-Path 'C:\Program Files\Java') {
    Get-ChildItem 'C:\Program Files\Java' -Directory -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^jdk-(17|21|22)' } |
        ForEach-Object { $jdkCandidates += $_.FullName }
}
$onPath = Get-Command java -ErrorAction SilentlyContinue
if ($onPath) { $jdkCandidates += (Split-Path (Split-Path $onPath.Source -Parent) -Parent) }
$toolsJdk = Join-Path $Parent '.tools\jdk17'
if (Test-Path $toolsJdk) {
    Get-ChildItem $toolsJdk -Directory -ErrorAction SilentlyContinue |
        ForEach-Object { $jdkCandidates += $_.FullName }
}

# Windows 新版摄像头隐私校验会检查进程可执行文件路径：
# 如果 Java 运行在含中文等非 ASCII 字符的目录下，它启动的 ffmpeg 会被系统拒绝访问摄像头
# （Unable to BindToObject / E_ACCESSDENIED）。因此优先选英文路径的 JDK。
$validJdks = @()
foreach ($c in ($jdkCandidates | Where-Object { $_ } | Select-Object -Unique)) {
    $javaExe  = Join-Path $c 'bin\java.exe'
    $javacExe = Join-Path $c 'bin\javac.exe'
    if (-not (Test-Path $javaExe) -or -not (Test-Path $javacExe)) { continue }
    if ((Get-JavaMajor $javaExe) -ge 17) { $validJdks += $c }
}
$jdk = $null
foreach ($c in $validJdks) { if ($c -notmatch '[^\x00-\x7F]') { $jdk = $c; break } }
if (-not $jdk -and $validJdks.Count -gt 0) {
    # 只有中文路径的 JDK：复制到纯英文目录再使用
    $srcJdk = $validJdks[0]
    if ($srcJdk -match '[^\x00-\x7F]') {
        $dstJdk = Join-Path $env:LOCALAPPDATA 'EchoMeetingRoom\jdk'
        if (-not (Test-Path (Join-Path $dstJdk 'bin\javaw.exe'))) {
            Info "JDK 位于中文路径，正在复制到英文路径以便摄像头可访问：$dstJdk"
            New-Item -ItemType Directory -Force -Path $dstJdk | Out-Null
            robocopy $srcJdk $dstJdk /E /NFL /NDL /NJH /NJS /NP /XD jmods /XF src.zip | Out-Null
        }
        if (Test-Path (Join-Path $dstJdk 'bin\javaw.exe')) { $jdk = $dstJdk }
    }
    if (-not $jdk) { $jdk = $srcJdk }
}
if (-not $jdk) {
    Fail '找不到 JDK 17+（需要 bin\java.exe 与 bin\javac.exe）。请安装 JDK 17/21 或设置 JAVA_HOME。'
}
$env:JAVA_HOME = $jdk
$env:PATH = (Join-Path $jdk 'bin') + ';' + $env:PATH
if ($jdk -match '[^\x00-\x7F]') {
    Warn "当前 JDK 位于中文路径（$jdk），新版 Windows 可能拒绝其启动的 ffmpeg 访问摄像头；建议把 JDK 安装到英文路径。"
} else {
    Ok "JDK: $jdk"
}

# -----------------------------------------------------------------------------
# 2. 定位 JavaFX 21 与 MySQL 驱动 jar（本地 Maven 仓库，不走网络）
# -----------------------------------------------------------------------------
$m2Roots = @()
$settings = Join-Path $Parent '.tools\maven-settings.xml'
if (Test-Path $settings) {
    $raw = Get-Content $settings -Raw -Encoding UTF8
    if ($raw -match '<localRepository>\s*([^<]+?)\s*</localRepository>') {
        $m2Roots += $Matches[1].Trim()
    }
}
$m2Roots += @(
    (Join-Path $env:USERPROFILE '.m2\repository'),
    (Join-Path $Parent '.m2'),
    (Join-Path $Parent '.m2\repository')
)

$fxMods = @('javafx-base', 'javafx-controls', 'javafx-graphics', 'javafx-swing')
$fxJars = $null
foreach ($r in ($m2Roots | Where-Object { $_ -and (Test-Path $_) } | Select-Object -Unique)) {
    $base = Join-Path $r 'org\openjfx'
    if (-not (Test-Path $base)) { continue }
    foreach ($ver in @('21.0.2', '21.0.6', '21.0.1', '17.0.10')) {
        $cand = @()
        foreach ($mod in $fxMods) {
            $jar = Join-Path $base "$mod\$ver\$mod-$ver-win.jar"
            if (Test-Path $jar) { $cand += $jar }
        }
        if ($cand.Count -eq $fxMods.Count) { $fxJars = $cand; break }
    }
    if ($fxJars) { break }
}
if (-not $fxJars) {
    foreach ($r in ($m2Roots | Where-Object { $_ -and (Test-Path $_) } | Select-Object -Unique)) {
        $base = Join-Path $r 'org\openjfx'
        if (-not (Test-Path $base)) { continue }
        $cand = @()
        foreach ($mod in $fxMods) {
            $found = Get-ChildItem (Join-Path $base $mod) -Recurse -Filter "$mod-*-win.jar" -ErrorAction SilentlyContinue |
                Sort-Object FullName -Descending | Select-Object -First 1
            if ($found) { $cand += $found.FullName }
        }
        if ($cand.Count -eq $fxMods.Count) { $fxJars = $cand; break }
    }
}
if (-not $fxJars) {
    Fail '找不到 JavaFX jar（javafx-base/controls/graphics/swing 的 *-win.jar）。请先执行一次 mvn compile 或检查 .m2 仓库。'
}

$mysqlJar = $null
foreach ($r in ($m2Roots | Where-Object { $_ -and (Test-Path $_) } | Select-Object -Unique)) {
    $base = Join-Path $r 'com\mysql'
    if (-not (Test-Path $base)) { continue }
    $found = Get-ChildItem $base -Recurse -Filter 'mysql-connector-j-*.jar' -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if ($found) { $mysqlJar = $found.FullName; break }
}
if (-not $mysqlJar) {
    Fail '找不到 mysql-connector-j-*.jar。请先执行一次 mvn compile 下载依赖。'
}
Ok "JavaFX: $([IO.Path]::GetFileName($fxJars[0]))，MySQL 驱动已就绪"

# -----------------------------------------------------------------------------
# 3. 编译（仅在源码有更新时调用 javac，秒级完成）
# -----------------------------------------------------------------------------
$classes = Join-Path $Root 'target\classes'
$runDir  = Join-Path $Root '.run'
$stamp   = Join-Path $runDir 'build.stamp'
New-Item -ItemType Directory -Force -Path $classes, $runDir | Out-Null

$srcRoot = Join-Path $Root 'src\main\java'
$sources = @(Get-ChildItem $srcRoot -Recurse -Filter '*.java' -ErrorAction SilentlyContinue)
if ($sources.Count -eq 0) { Fail "找不到源码目录：$srcRoot" }
$newest = ($sources | Sort-Object LastWriteTime -Descending | Select-Object -First 1).LastWriteTime

$mainClass = Join-Path $classes 'com\meeting\MainApp.class'
$needCompile = $Rebuild -or (-not (Test-Path $mainClass))
if (-not $needCompile) {
    if (Test-Path $stamp) {
        $stampRaw = (Get-Content $stamp -Raw -ErrorAction SilentlyContinue)
        if ($stampRaw -match '^\d+$') {
            if ($newest.Ticks -gt [long]$stampRaw.Trim()) { $needCompile = $true }
        } elseif ($newest -gt (Get-Item $stamp).LastWriteTime) {
            $needCompile = $true
        }
    } elseif ($newest -gt (Get-Item $mainClass).LastWriteTime) {
        $needCompile = $true
    }
}

if ($needCompile -and -not $NoCompile) {
    Info "检测到源码更新，正在编译（$($sources.Count) 个文件）…"
    $mp = $fxJars -join ';'
    $javacExe = Join-Path $jdk 'bin\javac.exe'
    & $javacExe -encoding UTF-8 --release 17 `
        --module-path $mp --add-modules javafx.controls,javafx.swing `
        -cp $mysqlJar -d $classes $sources.FullName 2>&1 | Out-Host
    if ($LASTEXITCODE -ne 0) { Fail "编译失败（exit=$LASTEXITCODE）" }
    (Get-Date).Ticks | Set-Content -Path $stamp -Encoding ASCII
    Ok '编译完成'
} else {
    Ok '已是最新编译结果，跳过编译'
}

# 同步资源文件（styles/app.css 等）
$resRoot = Join-Path $Root 'src\main\resources'
if (Test-Path $resRoot) {
    Get-ChildItem $resRoot -Recurse -File -ErrorAction SilentlyContinue | ForEach-Object {
        $rel = $_.FullName.Substring($resRoot.Length).TrimStart('\')
        $dst = Join-Path $classes $rel
        if (-not (Test-Path $dst) -or (Get-Item $dst).LastWriteTime -lt $_.LastWriteTime) {
            New-Item -ItemType Directory -Force -Path (Split-Path $dst) | Out-Null
            Copy-Item $_.FullName $dst -Force
        }
    }
}

# -----------------------------------------------------------------------------
# 4. 若应用已在运行，直接提示并退出
# -----------------------------------------------------------------------------
$pidFile = Join-Path $runDir 'app.win.pid'
if (Test-Path $pidFile) {
    $oldPid = (Get-Content $pidFile -Raw -ErrorAction SilentlyContinue)
    if ($oldPid -match '^\d+$') {
        $proc = Get-CimInstance Win32_Process -Filter "ProcessId=$($oldPid.Trim())" -ErrorAction SilentlyContinue
        if ($proc -and $proc.CommandLine -match 'com\.meeting\.MainApp') {
            Ok "应用已在运行（PID=$($oldPid.Trim())），无需重复启动"
            exit 0
        }
    }
}

# -----------------------------------------------------------------------------
# 5. 清理上次异常退出遗留的 ffmpeg / whisper 进程（释放摄像头占用）
# -----------------------------------------------------------------------------
$stale = @(Get-Process -Name ffmpeg, whisper-cli -ErrorAction SilentlyContinue)
if ($stale.Count -gt 0) {
    $killed = 0
    foreach ($sp in $stale) {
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
    if ($killed -gt 0) {
        Start-Sleep -Milliseconds 150
        Ok "已清理 $killed 个上次遗留的采集进程（释放摄像头/麦克风）"
    }
}

# -----------------------------------------------------------------------------
# 6. FFmpeg / Whisper 与设备探测
# -----------------------------------------------------------------------------
$ffmpegExe = $null
foreach ($c in @(
        $env:ECHO_FFMPEG,
        (Join-Path $Root 'tools\ffmpeg\ffmpeg.exe'),
        (Join-Path $Root 'tools\ffmpeg\bin\ffmpeg.exe'))) {
    if ($c -and (Test-Path $c)) { $ffmpegExe = (Resolve-Path $c).Path; break }
}
if (-not $ffmpegExe) {
    $cmdFf = Get-Command ffmpeg.exe -ErrorAction SilentlyContinue
    if ($cmdFf) { $ffmpegExe = $cmdFf.Source }
}
if ($ffmpegExe) {
    # 新版 Windows 摄像头隐私校验对含中文等非 ASCII 字符的可执行文件路径会失败，
    # FFmpeg 会报 Unable to BindToObject(E_ACCESSDENIED)。项目位于中文目录时，
    # 自动把 ffmpeg/ffprobe 复制到纯英文的本地目录再执行。
    if ($ffmpegExe -match '[^\x00-\x7F]') {
        $asciiDir = Join-Path $env:LOCALAPPDATA 'EchoMeetingRoom\tools\ffmpeg'
        New-Item -ItemType Directory -Force -Path $asciiDir | Out-Null
        $srcFfmpeg = $ffmpegExe
        $dstFfmpeg = Join-Path $asciiDir 'ffmpeg.exe'
        Copy-Item $srcFfmpeg $dstFfmpeg -Force -ErrorAction SilentlyContinue
        $srcProbe = Join-Path (Split-Path $srcFfmpeg -Parent) 'ffprobe.exe'
        if (Test-Path $srcProbe) {
            Copy-Item $srcProbe (Join-Path $asciiDir 'ffprobe.exe') -Force -ErrorAction SilentlyContinue
        }
        if (Test-Path $dstFfmpeg) {
            Info "检测到中文路径，已把 FFmpeg 复制到英文路径：$dstFfmpeg"
            $ffmpegExe = $dstFfmpeg
        }
    }
    $env:ECHO_FFMPEG = $ffmpegExe
    $ffprobe = Join-Path (Split-Path $ffmpegExe -Parent) 'ffprobe.exe'
    if (Test-Path $ffprobe) { $env:ECHO_FFPROBE = $ffprobe }
    Ok "FFmpeg: $ffmpegExe"
} else {
    Warn '未找到 FFmpeg（录像/摄像头功能不可用，界面仍可运行）'
}

$whisperBin = Join-Path $Root 'tools\whisper\whisper-cli.exe'
$whisperModel = Join-Path $Root 'tools\whisper\models\ggml-base-q5_1.bin'
if ((Test-Path $whisperBin) -and (Test-Path $whisperModel)) {
    $env:ECHO_WHISPER_BIN = $whisperBin
    $env:ECHO_WHISPER_MODEL = $whisperModel
}

# -----------------------------------------------------------------------------
# 6.1 摄像头权限申请（Windows 桌面应用需在系统隐私设置中授权）
# -----------------------------------------------------------------------------
function Get-CameraPermissionStatus {
    try {
        $policy = (Get-ItemProperty 'HKLM:\SOFTWARE\Policies\Microsoft\Windows\AppPrivacy' -ErrorAction SilentlyContinue).LetAppsAccessCamera
        if ($policy -eq 2) { return 'Denied' }
        $base = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\webcam'
        $webcam = (Get-ItemProperty $base -ErrorAction SilentlyContinue).Value
        $nonPackaged = (Get-ItemProperty "$base\NonPackaged" -ErrorAction SilentlyContinue).Value
        if ($webcam -eq 'Deny' -or $nonPackaged -eq 'Deny') { return 'Denied' }
        if ($webcam -eq 'Allow' -or $nonPackaged -eq 'Allow') { return 'Allowed' }
        return 'Unknown'
    } catch {
        return 'Unknown'
    }
}

$camPermission = Get-CameraPermissionStatus
if ($camPermission -eq 'Denied') {
    Warn '系统当前未允许桌面应用访问摄像头，正在申请摄像头权限…'
    if (-not $NoPermissionPrompt) {
        try { Start-Process 'ms-settings:privacy-webcam' } catch { }
    }
    Info '请在设置中开启「摄像头访问」与「允许桌面应用访问你的相机」，再回到应用点击摄像头开关'
} elseif ($camPermission -eq 'Allowed') {
    Ok '摄像头权限: 已允许'
} else {
    Info '摄像头权限: 未能读取系统隐私设置（将按设备实际可用性处理）'
}

if ($ffmpegExe -and -not $NoCameraProbe -and -not $env:ECHO_CAMERA_DEVICE) {
    try {
        $devOut = cmd /c "`"$ffmpegExe`" -hide_banner -list_devices true -f dshow -i dummy 2>&1"
        $cam = $null; $mic = $null; $fallbackCam = $null
        foreach ($line in $devOut) {
            if ($line -match '"([^"]+)"\s*\(([^)]*)\)') {
                $name = $Matches[1].Trim()
                $tags = $Matches[2].ToLowerInvariant()
                if ($tags -match '\bvideo\b') {
                    if (-not $cam) { $cam = $name }
                    if ($name -notmatch 'obs|virtual|virtual camera') { $cam = $name; break }
                } elseif ($tags -match '\baudio\b') {
                    if (-not $mic -and $name -match 'microphone|麦克风|\bmic\b' -and $name -notmatch 'stereo mix|立体声|steam|virtual|cable') {
                        $mic = $name
                    }
                } elseif (-not $tags.Contains('audio') -and -not $fallbackCam) {
                    if ($name -notmatch 'obs|virtual') { $fallbackCam = $name }
                }
            }
        }
        if (-not $cam -and $fallbackCam) { $cam = $fallbackCam }
        if ($cam) {
            $env:ECHO_CAMERA_DEVICE = $cam
            Ok "摄像头: $cam"
        } else {
            Remove-Item Env:ECHO_CAMERA_DEVICE -ErrorAction SilentlyContinue
            Warn '暂未枚举到摄像头（可能被其他程序占用），启动后会自动重试'
        }
        if ($mic) {
            $env:ECHO_MIC_DEVICE = $mic
            Ok "麦克风: $mic"
        } else {
            Remove-Item Env:ECHO_MIC_DEVICE -ErrorAction SilentlyContinue
        }
    } catch {
        Remove-Item Env:ECHO_CAMERA_DEVICE -ErrorAction SilentlyContinue
    }
}

# -----------------------------------------------------------------------------
# 7. 数据库（优先复用已运行实例，否则拉起工作区便携 MariaDB）
# -----------------------------------------------------------------------------
function Test-TcpPort([int]$port) {
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $ar = $client.BeginConnect('127.0.0.1', $port, $null, $null)
        if (-not $ar.AsyncWaitHandle.WaitOne(150)) { return $false }
        $client.EndConnect($ar)
        return $true
    } catch {
        return $false
    } finally {
        try { $client.Close() } catch { }
    }
}

function Get-ShortPath([string]$p) {
    if ($p -notmatch '[^\x00-\x7F]') { return $p }
    try {
        $fso = New-Object -ComObject Scripting.FileSystemObject
        if (Test-Path $p -PathType Container) { return $fso.GetFolder($p).ShortPath }
        return $fso.GetFile($p).ShortPath
    } catch {
        return $p
    }
}

$mariaHome = $null
if ($env:ECHO_MARIADB_HOME -and (Test-Path (Join-Path $env:ECHO_MARIADB_HOME 'bin\mariadbd.exe'))) {
    $mariaHome = $env:ECHO_MARIADB_HOME
} else {
    $mariaTools = Join-Path $Parent '.tools\mariadb'
    if (Test-Path $mariaTools) {
        $candDirs = @(Get-ChildItem $mariaTools -Directory -ErrorAction SilentlyContinue |
            Where-Object { Test-Path (Join-Path $_.FullName 'bin\mariadbd.exe') })
        if ($candDirs.Count -gt 0) { $mariaHome = $candDirs[0].FullName }
    }
}
$mysqlClient = if ($mariaHome) { Join-Path $mariaHome 'bin\mysql.exe' } else { $null }

function Test-DbLogin([int]$port) {
    if (-not $mysqlClient -or -not (Test-Path $mysqlClient)) { return $false }
    $out = cmd /c "`"$mysqlClient`" --no-defaults --protocol=TCP --host=127.0.0.1 --port=$port --user=root --password=123456 -e `"SELECT 1`" 2>nul"
    return ($LASTEXITCODE -eq 0)
}

if (-not $env:ECHO_DB_URL) {
    if ($DbPort -le 0) {
        if ($env:ECHO_DB_PORT -match '^\d+$') { $DbPort = [int]$env:ECHO_DB_PORT } else { $DbPort = 13306 }
    }
    $reusePort = 0
    foreach ($p in @($DbPort, 13306, 3306, 13307, 13308, 13309)) {
        if (Test-TcpPort $p) {
            # 能连通且账号密码匹配就复用；否则视为被别的程序占用
            if (-not $mysqlClient -or (Test-DbLogin $p)) { $reusePort = $p; break }
        }
    }
    if ($reusePort -gt 0) {
        $DbPort = $reusePort
        Ok "复用已运行的数据库（127.0.0.1:$DbPort）"
    } else {
        if (-not $mariaHome) {
            Fail '未找到可用的 MySQL/MariaDB，且工作区 .tools\mariadb 下没有便携 MariaDB。'
        }
        # 选一个空闲端口
        $port = $DbPort
        foreach ($p in @($DbPort, 13306, 13307, 13308, 13309, 13310)) {
            if (-not (Test-TcpPort $p)) { $port = $p; break }
        }
        $DbPort = $port
        $dataDir = Join-Path $mariaHome 'data'
        if (-not (Test-Path (Join-Path $dataDir 'mysql'))) {
            Info '初始化便携 MariaDB 数据目录…'
            & (Join-Path $mariaHome 'bin\mariadb-install-db.exe') --no-defaults `
                "--basedir=$mariaHome" "--datadir=$dataDir" 2>&1 | Out-Host
        }
        $tmpDir = Join-Path $mariaHome 'tmp'
        New-Item -ItemType Directory -Force -Path $tmpDir | Out-Null
        $shortBase = Get-ShortPath $mariaHome
        $shortData = Get-ShortPath $dataDir
        $shortTmp  = Get-ShortPath $tmpDir
        $mariaOut = Join-Path $runDir 'mariadb.out.log'
        $mariaErr = Join-Path $runDir 'mariadb.err.log'
        Info "启动便携 MariaDB（127.0.0.1:$DbPort）…"
        $mariaArgs = @(
            '--no-defaults',
            "--basedir=$shortBase",
            "--datadir=$shortData",
            "--tmpdir=$shortTmp",
            "--port=$DbPort",
            '--bind-address=127.0.0.1',
            '--console'
        )
        Start-Process -FilePath (Join-Path $mariaHome 'bin\mariadbd.exe') `
            -ArgumentList $mariaArgs -WorkingDirectory $shortTmp -WindowStyle Hidden `
            -RedirectStandardOutput $mariaOut -RedirectStandardError $mariaErr | Out-Null

        $ready = $false
        for ($i = 0; $i -lt 60; $i++) {
            Start-Sleep -Milliseconds 200
            if ((Test-TcpPort $DbPort) -and (Test-DbLogin $DbPort)) { $ready = $true; break }
        }
        if (-not $ready) {
            Fail "MariaDB 启动失败，请查看日志：$mariaErr"
        }
        # 首次初始化时导入表结构（已有 meeting_lite 数据则跳过）
        $hasDb = cmd /c "`"$mysqlClient`" --no-defaults --protocol=TCP --host=127.0.0.1 --port=$DbPort --user=root --password=123456 -N -B -e `"SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='meeting_lite' AND table_name='users'`" 2>nul"
        if (($hasDb -join '').Trim() -eq '0') {
            $initSql = Join-Path $Root 'sql\init.sql'
            if (Test-Path $initSql) {
                Info '导入 sql\init.sql …'
                cmd /c "`"$mysqlClient`" --no-defaults --protocol=TCP --host=127.0.0.1 --port=$DbPort --user=root --password=123456 --default-character-set=utf8mb4 < `"$initSql`"" | Out-Null
            }
        }
        Ok "数据库已就绪（127.0.0.1:$DbPort）"
    }

    $env:ECHO_DB_URL = "jdbc:mysql://127.0.0.1:$DbPort/meeting_lite?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=10000"
    $env:ECHO_DB_USER = 'root'
    $env:ECHO_DB_PASSWORD = '123456'
}

# -----------------------------------------------------------------------------
# 8. 直接以 java 启动 JavaFX（不经 Maven，启动最快）
# -----------------------------------------------------------------------------
$modulePath = $fxJars -join ';'
$classPath = "$classes;$mysqlJar"
# JavaFX 默认把原生库解压到用户目录 ~/.openjfx/cache，部分机器/安全软件会让该目录不可写
# （报 QuantumRenderer: no suitable pipeline found）。统一放到项目 .run 下，可写且后续启动免解压。
$fxCacheDir = Join-Path $runDir 'javafx-cache'
New-Item -ItemType Directory -Force -Path $fxCacheDir | Out-Null
$argLine = '-Dfile.encoding=UTF-8 -Djavafx.cachedir="' + $fxCacheDir + '" --module-path "' +
    $modulePath + '" --add-modules javafx.controls,javafx.swing -cp "' + $classPath +
    '" com.meeting.MainApp'

$javaw = Join-Path $jdk 'bin\javaw.exe'
if (-not (Test-Path $javaw)) { $javaw = Join-Path $jdk 'bin\java.exe' }
$outLog = Join-Path $runDir 'app.out.log'
$errLog = Join-Path $runDir 'app.err.log'

try {
    $appProc = Start-Process -FilePath $javaw -ArgumentList $argLine -WorkingDirectory $Root `
        -PassThru -RedirectStandardOutput $outLog -RedirectStandardError $errLog
} catch {
    Fail "启动 Java 失败：$($_.Exception.Message)"
}
Set-Content -Path $pidFile -Value $appProc.Id -Encoding ASCII

$sw.Stop()
Ok "应用已启动（PID=$($appProc.Id)，总耗时 $([math]::Round($sw.Elapsed.TotalSeconds, 1)) 秒）"
Info "日志目录：$runDir"
Info "停止应用：双击 停止.bat"
Write-Host ""
exit 0
