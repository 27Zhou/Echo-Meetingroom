$ErrorActionPreference = "Stop"

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$WhisperDir = Join-Path $Root "tools\whisper"
$SourceDir = Join-Path $WhisperDir "whisper.cpp"
$ModelDir = Join-Path $WhisperDir "models"
$ModelPath = Join-Path $ModelDir "ggml-base-q5_1.bin"
$ModelUrl = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin"

foreach ($Tool in @("git", "cmake")) {
    if (-not (Get-Command $Tool -ErrorAction SilentlyContinue)) {
        throw "Missing $Tool. Install Git, CMake, and Visual Studio C++ Build Tools first."
    }
}

New-Item -ItemType Directory -Force -Path $WhisperDir, $ModelDir | Out-Null

if (-not (Test-Path (Join-Path $SourceDir ".git"))) {
    git clone --depth 1 https://github.com/ggml-org/whisper.cpp.git $SourceDir
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to clone whisper.cpp."
    }
}

$BuildDir = Join-Path $SourceDir "build"
cmake -S $SourceDir -B $BuildDir -A x64 `
    -DCMAKE_BUILD_TYPE=Release `
    -DWHISPER_BUILD_TESTS=OFF `
    -DWHISPER_BUILD_EXAMPLES=ON `
    -DWHISPER_BUILD_SERVER=OFF
if ($LASTEXITCODE -ne 0) {
    throw "CMake configuration failed."
}

cmake --build $BuildDir --config Release --target whisper-cli --parallel 2
if ($LASTEXITCODE -ne 0) {
    throw "Building whisper-cli failed."
}

$Candidates = @(
    (Join-Path $BuildDir "bin\Release\whisper-cli.exe"),
    (Join-Path $BuildDir "bin\whisper-cli.exe")
)
$BuiltBinary = $Candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $BuiltBinary) {
    throw "Build completed but whisper-cli.exe was not found under $BuildDir."
}
Copy-Item $BuiltBinary (Join-Path $WhisperDir "whisper-cli.exe") -Force

if (-not (Test-Path $ModelPath) -or (Get-Item $ModelPath).Length -lt 10000000) {
    $TempModel = "$ModelPath.download"
    try {
        Invoke-WebRequest -Uri $ModelUrl -OutFile $TempModel
        if ((Get-Item $TempModel).Length -lt 10000000) {
            throw "Downloaded model file is unexpectedly small."
        }
        Move-Item $TempModel $ModelPath -Force
    }
    finally {
        if (Test-Path $TempModel) {
            Remove-Item $TempModel -Force
        }
    }
}

Write-Host "whisper.cpp is ready:"
Write-Host "  Binary: $(Join-Path $WhisperDir 'whisper-cli.exe')"
Write-Host "  Model:  $ModelPath"
