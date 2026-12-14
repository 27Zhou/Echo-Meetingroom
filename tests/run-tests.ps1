<#
    EchoMeetingRoom 可移植测试入口
    ------------------------------------------------------------------
    在任何一台机器上（Windows + JDK17 + 项目源码）都能跑：
        1) 自动定位项目目录、JDK、Maven、MySQL 驱动
        2) 编译（可 -SkipBuild 跳过）
        3) 运行 TestRunner：逐条打印 PASS/FAIL/SKIP
        4) 生成 报告\测试报告-<时间戳>.html / .md，并复制一份 latest.*

    用法：
        powershell -ExecutionPolicy Bypass -File .\run-tests.ps1
        powershell -ExecutionPolicy Bypass -File .\run-tests.ps1 -SkipBuild -Open
        powershell -ExecutionPolicy Bypass -File .\run-tests.ps1 -Project "D:\code\Echo-Meetingroom"

    退出码：0 全过 / 1 有失败 / 2 环境不满足
#>
param(
    [string]$Project = '',
    [switch]$SkipBuild,
    [switch]$Open
)

$ErrorActionPreference = 'Continue'
$Base = $PSScriptRoot
$ReportDir = Join-Path $Base '报告'
New-Item -ItemType Directory -Force -Path $ReportDir | Out-Null

function Say($msg) { Write-Host $msg }
function Step($msg) { Write-Host ''; Write-Host ('■ ' + $msg) }

Say '=============================================='
Say '  EchoMeetingRoom 测试（可移植入口）'
Say '=============================================='

# ---------- 1. 定位项目 ----------
Step '定位项目目录'
$candidates = @()
if ($Project) { $candidates += $Project }
$candidates += (Join-Path (Split-Path $Base -Parent) 'Echo-Meetingroom')
$candidates += (Join-Path $Base '..\Echo-Meetingroom')
$candidates += (Join-Path $Base '..')
$proj = $null
foreach ($c in $candidates) {
    if ($c -and (Test-Path (Join-Path $c 'pom.xml'))) { $proj = (Resolve-Path $c).Path; break }
}
if (-not $proj) {
    Say '[ABORT] 找不到含 pom.xml 的项目目录'
    Say '        用 -Project "项目路径" 指定，或把本文件夹放在项目同级'
    exit 2
}
Say ('  项目: ' + $proj)
$projParent = Split-Path $proj -Parent

# ---------- 2. 定位 JDK 17+ ----------
Step '定位 JDK 17+'

function Get-JavaMajor([string]$exe) {
    try {
        $line = (cmd /c "`"$exe`" -version 2>&1" | Select-Object -First 1)
        if ($line -match '"1\.(\d+)') { return [int]$Matches[1] }
        if ($line -match '"(\d+)') { return [int]$Matches[1] }
    } catch { }
    return 0
}

$jdkCandidates = @()
$jdkCandidates += (Join-Path $projParent '.tools\jdk17\jdk-17.0.21.1+2')
$jdkCandidates += (Join-Path (Split-Path $Base -Parent) '.tools\jdk17\jdk-17.0.21.1+2')
$jdkCandidates += (Join-Path $Base '..\.tools\jdk17\jdk-17.0.21.1+2')
if ($env:JAVA_HOME) { $jdkCandidates += $env:JAVA_HOME }
$onPath = Get-Command java -ErrorAction SilentlyContinue
if ($onPath) { $jdkCandidates += (Split-Path (Split-Path $onPath.Source -Parent) -Parent) }

$jdk = $null
$javaExe = $null
$verLine = ''
foreach ($c in $jdkCandidates) {
    if (-not $c) { continue }
    $exe = Join-Path $c 'bin\java.exe'
    if (-not (Test-Path $exe)) { continue }
    $major = Get-JavaMajor $exe
    $verLine = (cmd /c "`"$exe`" -version 2>&1" | Select-Object -First 1)
    if ($major -ge 17) { $jdk = $c; $javaExe = $exe; break }
    if (-not $jdk) { Say ('  跳过 JDK ' + $major + '：' + $c) }
}
if (-not $jdk) {
    Say '[ABORT] 找不到 JDK 17+。请设置 JAVA_HOME，或把 JDK17 放到工作区 .tools\jdk17\'
    Say '        本测试器需要 JDK 17+（编译目标 release 17）'
    exit 2
}
Say ('  JDK: ' + $jdk)
Say ('  版本: ' + $verLine)
$env:JAVA_HOME = $jdk
$env:PATH = (Join-Path $jdk 'bin') + ';' + $env:PATH

# ---------- 3. 编译 ----------
if (-not $SkipBuild) {
    Step '编译项目（mvn -o compile）'
    $mvn = $null
    foreach ($c in @(
            (Join-Path $projParent '.tools\apache-maven-3.9.9\bin\mvn.cmd'),
            (Join-Path (Split-Path $Base -Parent) '.tools\apache-maven-3.9.9\bin\mvn.cmd'),
            (Join-Path $Base '..\.tools\apache-maven-3.9.9\bin\mvn.cmd'))) {
        if (Test-Path $c) { $mvn = $c; break }
    }
    if (-not $mvn) {
        $mc = Get-Command mvn -ErrorAction SilentlyContinue
        if ($mc) { $mvn = $mc.Source }
    }
    if (-not $mvn) {
        Say '[WARN] 找不到 Maven，跳过编译（要求 target\classes 已存在）'
    } else {
        $settings = Join-Path $projParent '.tools\maven-settings.xml'
        if (-not (Test-Path $settings)) {
            $settings = Join-Path (Split-Path $Base -Parent) '.tools\maven-settings.xml'
        }
        $argsList = @('-B', 'compile')
        if (Test-Path $settings) { $argsList += @('-s', $settings) }
        Push-Location $proj
        & $mvn @argsList 2>&1 | Out-Host
        $code = $LASTEXITCODE
        Pop-Location
        if ($code -ne 0) {
            Say ('[WARN] 编译失败（exit=' + $code + '），继续使用已有 target\classes')
        }
    }
}
if (-not (Test-Path (Join-Path $proj 'target\classes'))) {
    Say '[ABORT] 没有 target\classes，请先编译（去掉 -SkipBuild）'
    exit 2
}

# ---------- 4. 定位 MySQL 驱动 ----------
Step '定位 MySQL 驱动'
$jar = $null
$roots = @(
    (Join-Path $projParent '.m2'),
    (Join-Path (Split-Path $Base -Parent) '.m2'),
    (Join-Path $Base '..\.m2'),
    (Join-Path $env:USERPROFILE '.m2\repository')
)
foreach ($r in $roots) {
    if (-not (Test-Path $r)) { continue }
    $found = Get-ChildItem $r -Recurse -Filter 'mysql-connector-j-*.jar' -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($found) { $jar = $found.FullName; break }
}
if (-not $jar) {
    $found = Get-ChildItem (Split-Path $Base -Parent) -Recurse -Filter 'mysql-connector-j-*.jar' -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($found) { $jar = $found.FullName }
}
if (-not $jar) { Say '[ABORT] 找不到 mysql-connector-j-*.jar（先跑一次 mvn compile 会自动下载）'; exit 2 }
Say ('  驱动: ' + $jar)

# ---------- 5. 数据库探测 ----------
Step '数据库探测'
$dbUp = (Test-NetConnection -ComputerName 127.0.0.1 -Port 3306 -InformationLevel Quiet -WarningAction SilentlyContinue)
if ($dbUp) {
    Say '  127.0.0.1:3306 可连接'
} else {
    Say '  [WARN] 3306 不可连接：数据库相关用例会被标记 SKIP'
    Say '         （可用环境变量 ECHO_DB_URL / ECHO_DB_USER / ECHO_DB_PASSWORD 指向其它实例）'
}

# ---------- 6. 运行测试 ----------
Step '运行测试（下面逐条输出过程）'
$runner = Join-Path $Base 'TestRunner.java'
if (-not (Test-Path $runner)) { Say '[ABORT] 缺少 TestRunner.java'; exit 2 }
$cp = (Join-Path $proj 'target\classes') + ';' + $jar

Push-Location $proj
& $javaExe '-Dfile.encoding=UTF-8' '-cp' $cp $runner '--out' $ReportDir 2>&1 | Out-Host
$exit = $LASTEXITCODE
Pop-Location

# ---------- 7. 收尾 ----------
Step '结果'
$latest = Join-Path $ReportDir 'latest.html'
if (Test-Path $latest) {
    Say ('  HTML 报告: ' + $latest)
    Say ('  MD   报告: ' + (Join-Path $ReportDir 'latest.md'))
    if ($Open) { Start-Process $latest }
} else {
    Say '  [WARN] 未生成报告'
}
Say ('  退出码: ' + $exit + '（0=全过，1=有失败，2=环境问题）')
exit $exit
