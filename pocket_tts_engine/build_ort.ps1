<#
.SYNOPSIS
  Builds ONNX Runtime for Android with QNN, NNAPI, and XNNPACK execution
  providers all enabled. Output is a single AAR at libs/onnxruntime-release.aar
  consumed by the pocket_tts_engine Gradle module via a flatDir repo.

.DESCRIPTION
  This is a one-time setup. The build takes 30-60 minutes the first time and
  produces ~15 GB of intermediates under ort_build/. Subsequent runs are no-ops
  unless -Force is passed or the output AAR is missing.

  Why a custom build at all:
    * The Maven `onnxruntime-android` AAR has XNNPACK + NNAPI but no QNN.
    * The Maven `onnxruntime-android-qnn` AAR has QNN but no XNNPACK + no NNAPI.
    * They both ship libonnxruntime.so so they can't be combined.
  This script produces a single AAR with all three EPs.

.PARAMETER OrtVersion
  ONNX Runtime version, e.g. "1.25.0". Maps to a git tag (v1.25.0).

.PARAMETER QnnSdkRoot
  Path to the Qualcomm AI Engine Direct SDK version directory - the one
  containing include/, lib/, bin/. e.g. "C:\Qualcomm\AIStack\QAIRT\2.42.0".
  If omitted, falls back to the QNN_SDK_ROOT environment variable.

  Download: https://qpm.qualcomm.com/main/tools/details/qualcomm_ai_engine_direct
  (Qualcomm developer account required.)

.PARAMETER AndroidNdkPath
  Path to Android NDK r26+. Defaults to ANDROID_NDK_HOME env var.

.PARAMETER AndroidSdkPath
  Path to Android SDK root. Defaults to ANDROID_HOME env var.

.PARAMETER Force
  Force rebuild even if libs/onnxruntime-release.aar exists.

.EXAMPLE
  .\build_ort.ps1 -QnnSdkRoot "C:\Qualcomm\AIStack\QAIRT\2.42.0"

.EXAMPLE
  $env:
  .\build_ort.ps1
#>


[CmdletBinding()]
param(
    [string]$OrtVersion     = "1.25.0",
    [string]$QnnSdkRoot     = "C:\Users\Arveen\Documents\v2.45.0\qairt\2.45.0.260326",
    [string]$AndroidNdkPath = "C:\Users\Arveen\AppData\Local\Android\Sdk\ndk\28.2.13676358",
    [string]$AndroidSdkPath = "C:\Users\Arveen\AppData\Local\Android\Sdk",
    [switch]$Force
)

$ErrorActionPreference = "Stop"

# -- Paths -------------------------------------------------------------------
$ProjectRoot = $PSScriptRoot
$BuildRoot   = Join-Path $ProjectRoot "ort_build"
$OrtRepo     = Join-Path $BuildRoot  "onnxruntime"
$LibsDir     = Join-Path $ProjectRoot "libs"
$FinalAar    = Join-Path $LibsDir    "onnxruntime-release.aar"

# -- Skip if already built ---------------------------------------------------
if ((Test-Path $FinalAar) -and -not $Force) {
    Write-Host "ORT AAR already at $FinalAar - skipping build." -ForegroundColor Green
    Write-Host "Pass -Force to rebuild." -ForegroundColor DarkGray
    exit 0
}

# -- Prereq checks -----------------------------------------------------------
function Require-Cmd($name) {
    if (-not (Get-Command $name -ErrorAction SilentlyContinue)) {
        throw "Missing required tool: $name. Install it and ensure it's on PATH."
    }
}
Require-Cmd "git"
Require-Cmd "python"
Require-Cmd "java"

if (-not $QnnSdkRoot) {
    Write-Host @"
ERROR: QNN SDK path not provided.

Download the Qualcomm AI Engine Direct SDK from:
  https://qpm.qualcomm.com/main/tools/details/qualcomm_ai_engine_direct

After extracting, pass the version dir:
  .\build_ort.ps1 -QnnSdkRoot "C:\Qualcomm\AIStack\QAIRT\2.42.0"

Or set QNN_SDK_ROOT in your environment.
"@ -ForegroundColor Red
    exit 1
}
if (-not (Test-Path $QnnSdkRoot)) {
    throw "QNN SDK path does not exist: $QnnSdkRoot"
}
if (-not (Test-Path (Join-Path $QnnSdkRoot "include"))) {
    throw "QNN SDK path missing include/ subdirectory. Did you point to the version dir? e.g. C:\Qualcomm\AIStack\QAIRT\2.42.0"
}

if (-not $AndroidNdkPath) {
    throw "Android NDK path not set. Pass -AndroidNdkPath or set ANDROID_NDK_HOME env var."
}
if (-not (Test-Path $AndroidNdkPath)) {
    throw "Android NDK not found: $AndroidNdkPath"
}

if (-not $AndroidSdkPath) {
    throw "Android SDK path not set. Pass -AndroidSdkPath or set ANDROID_HOME env var."
}
if (-not (Test-Path $AndroidSdkPath)) {
    throw "Android SDK not found: $AndroidSdkPath"
}

Write-Host ""
Write-Host "Build configuration:" -ForegroundColor Cyan
Write-Host "  ORT version : v$OrtVersion"
Write-Host "  QNN SDK     : $QnnSdkRoot"
Write-Host "  Android NDK : $AndroidNdkPath"
Write-Host "  Android SDK : $AndroidSdkPath"
Write-Host "  Build dir   : $BuildRoot"
Write-Host "  Output AAR  : $FinalAar"
Write-Host ""

# -- Clone or update ORT -----------------------------------------------------
New-Item -ItemType Directory -Force -Path $BuildRoot | Out-Null

if (-not (Test-Path $OrtRepo)) {
    Write-Host "Cloning ONNX Runtime v$OrtVersion (with submodules)..." -ForegroundColor Cyan
    git clone --recursive --branch "v$OrtVersion" --depth 1 `
        https://github.com/microsoft/onnxruntime.git $OrtRepo
    if ($LASTEXITCODE -ne 0) { throw "git clone failed" }
} else {
    Write-Host "Reusing clone at $OrtRepo" -ForegroundColor Cyan
    Push-Location $OrtRepo
    try {
        $currentTag = git describe --tags --exact-match 2>$null
        if ($currentTag -ne "v$OrtVersion") {
            Write-Host "Switching from '$currentTag' to v$OrtVersion..."
            git fetch --depth 1 origin "refs/tags/v${OrtVersion}:refs/tags/v${OrtVersion}"
            git checkout "v$OrtVersion"
            git submodule update --init --recursive --depth 1
        }
    } finally {
        Pop-Location
    }
}

# -- Install Python build deps -----------------------------------------------
Write-Host "Installing Python build dependencies..." -ForegroundColor Cyan
python -m pip install --quiet --upgrade pip setuptools wheel
$reqFiles = @(
    (Join-Path $OrtRepo "requirements.txt"),
    (Join-Path $OrtRepo "tools\ci_build\requirements.txt"),
    (Join-Path $OrtRepo "tools\ci_build\github\linux\python\requirements.txt")
)
foreach ($req in $reqFiles) {
    if (Test-Path $req) {
        python -m pip install --quiet -r $req
    }
}

# -- Run the build -----------------------------------------------------------
Push-Location $OrtRepo
try {
    Write-Host ""
    Write-Host "Building ORT for Android arm64-v8a (this takes 30-60 min)..." -ForegroundColor Cyan
    Write-Host "EPs enabled: QNN (HTP), NNAPI, XNNPACK" -ForegroundColor DarkGray
    Write-Host ""

    # Notes on the flags:
    #   --android_api 26     matches the module's minSdk
    #   --use_qnn static_lib statically links the QNN EP into libonnxruntime.so
    #                        so the AAR doesn't need the QNN EP as a separate
    #                        shared lib. Backend libs (libQnnHtp.so etc.) still
    #                        come from the qnn-runtime AAR at runtime.
    #   --build_java         produces the AAR. Without this, only the .so.
    #   --skip_tests         the test suite would tack on ~30 more minutes.
    $buildArgs = @(
        "--android",
        "--android_sdk_path", $AndroidSdkPath,
        "--android_ndk_path", $AndroidNdkPath,
        "--android_abi",      "arm64-v8a",
        "--android_api",      "26",
        "--config",           "Release",
        "--parallel",
        "--skip_tests",
        "--build_shared_lib",
        "--build_java",
        "--use_qnn",          "static_lib",
        "--qnn_home",         $QnnSdkRoot,
        "--use_nnapi",
        "--use_xnnpack"
    )

    & .\build.bat @buildArgs
    if ($LASTEXITCODE -ne 0) {
        throw "ORT build failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

# -- Locate and copy the AAR -------------------------------------------------
# Different ORT versions emit the AAR at slightly different paths. Find the
# newest one anywhere under build/.
$candidates = Get-ChildItem -Path (Join-Path $OrtRepo "build") `
    -Filter "onnxruntime-*.aar" -Recurse -ErrorAction SilentlyContinue |
    Where-Object { $_.FullName -match "outputs[\\/]aar" } |
    Sort-Object LastWriteTime -Descending

if (-not $candidates) {
    throw "Build succeeded but no AAR found under $OrtRepo\build. Inspect the build log."
}

$aarSource = $candidates[0].FullName
New-Item -ItemType Directory -Force -Path $LibsDir | Out-Null
Copy-Item $aarSource $FinalAar -Force

Write-Host ""
Write-Host "[OK] Built: $FinalAar" -ForegroundColor Green
Write-Host "  Source: $aarSource" -ForegroundColor DarkGray
Write-Host ""
Write-Host "Next: rebuild the Android module (./gradlew :pocket_tts_engine:assembleDebug)." -ForegroundColor Cyan
