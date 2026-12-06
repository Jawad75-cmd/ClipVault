# Creates a verified official Gradle 8.9 wrapper JAR (the only artifact omitted from source archive).
# Run from PowerShell with: powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\setup-gradle-wrapper.ps1
$ErrorActionPreference = 'Stop'
$expected = '498495120a03b9a6ab5d155f5de3c8f0d986a449153702fb80fc80e134484f17'
$destination = Join-Path $PSScriptRoot 'gradle\wrapper\gradle-wrapper.jar'
$temporary = "$destination.download"
try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -Uri 'https://services.gradle.org/distributions/gradle-8.9-wrapper.jar' -OutFile $temporary -UseBasicParsing
    $actual = (Get-FileHash -Algorithm SHA256 -LiteralPath $temporary).Hash.ToLowerInvariant()
    if ($actual -ne $expected) { throw "Gradle wrapper checksum mismatch. Expected $expected got $actual. Nothing will be installed." }
    Move-Item -Force -LiteralPath $temporary -Destination $destination
    Write-Host 'Verified Gradle 8.9 wrapper installed. Open this project in Android Studio and sync.' -ForegroundColor Green
} finally {
    if (Test-Path -LiteralPath $temporary) { Remove-Item -Force -LiteralPath $temporary }
}
