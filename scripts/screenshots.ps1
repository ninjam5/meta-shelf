# Renders the app's screens again into docs\screenshots, even if nothing changed.
# Usage:  powershell -ExecutionPolicy Bypass -File scripts\screenshots.ps1

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\common.ps1"

Set-Location $ProjectRoot
Set-ProjectJavaHome

# --rerun: render even when Gradle thinks the test task is up to date.
$exit = Invoke-Gradle @('--console=plain', ':app:testDebugUnitTest', '--tests', 'dev.questshelf.screenshots.*', '--rerun')

$shotDir = Join-Path $ProjectRoot 'docs\screenshots'
Write-Host ''
if (Test-Path $shotDir) {
    Get-ChildItem $shotDir -Filter '*.png' | Sort-Object Name | ForEach-Object {
        Write-Host ("{0,-40} {1,8:N0} KB  {2}" -f $_.Name, ($_.Length / 1KB), $_.LastWriteTime)
    }
}
if ($exit -ne 0) {
    Write-Host "RESULT: FAILED (Gradle exited with code $exit)"
    exit $exit
}
Write-Host "RESULT: OK, screenshots are in $shotDir"
exit 0
