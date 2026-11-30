[CmdletBinding()]
param(
    [string]$Device = 'NX741J',
    [ValidateSet('arm64', 'x64', 'arm')]
    [string]$Abi = 'arm64'
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
Push-Location $projectRoot
try {
    $env:FLUTTER_STORAGE_BASE_URL = 'https://storage.googleapis.com'
    $env:PUB_HOSTED_URL = 'https://pub.dev'
    $abiMap = @{
        arm64 = 'arm64-v8a'
        x64   = 'x86_64'
        arm   = 'armeabi-v7a'
    }
    $env:BEECOUNT_APK_ABI = $abiMap[$Abi]

    $arguments = @('run', '--flavor', 'dev')
    if ($Device) { $arguments += @('-d', $Device) }
    Write-Host "flutter $($arguments -join ' ')" -ForegroundColor Cyan
    & flutter @arguments
    exit $LASTEXITCODE
}
finally {
    Pop-Location
}