[CmdletBinding()]
param(
    [ValidateSet('arm64', 'x64', 'arm')]
    [string]$Abi = 'arm64',
    [switch]$Profile,
    [switch]$WithPub
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location $projectRoot
try {
    # 官方源在当前网络下比 flutter-io.cn 镜像快一个数量级，且能复用 Gradle 缓存。
    $env:FLUTTER_STORAGE_BASE_URL = 'https://storage.googleapis.com'
    $env:PUB_HOSTED_URL = 'https://pub.dev'

    # 复用项目已有的 Beta 单 ABI 开关：Debug 只打包目标 ABI，避免三份 libflutter.so。
    $abiMap = @{
        arm64 = 'arm64-v8a'
        x64   = 'x86_64'
        arm   = 'armeabi-v7a'
    }
    $env:BEECOUNT_APK_ABI = $abiMap[$Abi]

    $mode = if ($Profile) { 'profile' } else { 'debug' }
    $arguments = @(
        'build', 'apk',
        "--$mode",
        '--flavor', 'dev',
        '--target-platform', "android-$Abi"
    )
    if (-not $WithPub) { $arguments += '--no-pub' }

    Write-Host "flutter $($arguments -join ' ')" -ForegroundColor Cyan
    & flutter @arguments
    exit $LASTEXITCODE
}
finally {
    Pop-Location
}