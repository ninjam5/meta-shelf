# Runs every check for the project: unit tests, screenshot tests, the debug and release APK builds,
# and lint. The release APK is part of the check because it is the file to hand to somebody else,
# and shrinking can break something a debug build never shows (see app/proguard-rules.pro).
# Exits non-zero if anything failed. Usage:  powershell -ExecutionPolicy Bypass -File scripts\verify.ps1

$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\common.ps1"

Set-Location $ProjectRoot
Set-ProjectJavaHome

# --continue: run every check even if an earlier one fails, so one run shows all problems.
# Nothing is excluded: testDebugUnitTest includes the screenshot tests in dev.questshelf.screenshots.
$gradleExit = Invoke-Gradle @('--continue', '--console=plain', ':app:testDebugUnitTest', ':app:assembleDebug', ':app:lintDebug', ':app:assembleRelease')

$problems = New-Object System.Collections.Generic.List[string]
if ($gradleExit -ne 0) { $problems.Add("Gradle exited with code $gradleExit") }

# ---- test results ----
$resultsDir = Join-Path $ProjectRoot 'app\build\test-results\testDebugUnitTest'
$tests = 0; $failed = 0; $skipped = 0; $screenshotTests = 0
$failedNames = New-Object System.Collections.Generic.List[string]
if (Test-Path $resultsDir) {
    foreach ($file in Get-ChildItem $resultsDir -Filter 'TEST-*.xml') {
        [xml]$xml = Get-Content $file.FullName -Raw
        $suite = $xml.testsuite
        $tests += [int]$suite.tests
        $failed += [int]$suite.failures + [int]$suite.errors
        $skipped += [int]$suite.skipped
        if ($suite.name -like 'dev.questshelf.screenshots.*') { $screenshotTests += [int]$suite.tests }
        foreach ($case in $suite.testcase) {
            if ($case.failure -or $case.error) { $failedNames.Add("$($case.classname).$($case.name)") }
        }
    }
}
if ($tests -eq 0) { $problems.Add('No test results found') }
if ($failed -gt 0) { $problems.Add("$failed test(s) failed") }
if ($skipped -gt 0) { $problems.Add("$skipped test(s) were skipped or ignored; every test must run") }
if ($screenshotTests -eq 0) { $problems.Add('The screenshot tests did not run') }

# ---- screenshots ----
$shotDir = Join-Path $ProjectRoot 'docs\screenshots'
$shots = @()
if (Test-Path $shotDir) { $shots = @(Get-ChildItem $shotDir -Filter '*.png' | Sort-Object Name) }
if ($shots.Count -lt $screenshotTests) {
    $problems.Add("Expected $screenshotTests screenshots in docs\screenshots, found $($shots.Count)")
}

# ---- APK ----
$apk = Join-Path $ProjectRoot 'app\build\outputs\apk\debug\app-debug.apk'
if (-not (Test-Path $apk)) { $problems.Add('The debug APK was not built') }

# The release APK is the one to give away. Without a signing key (local.properties, keystore/) AGP
# names the output app-release-unsigned.apk; that is reported rather than failed, because a worktree
# legitimately has no key. An unsigned APK cannot be installed, so the line says which one it is.
$releaseApk = Join-Path $ProjectRoot 'app\build\outputs\apk\release\app-release.apk'
$releaseUnsigned = Join-Path $ProjectRoot 'app\build\outputs\apk\release\app-release-unsigned.apk'

# ---- lint ----
$lintXml = Join-Path $ProjectRoot 'app\build\reports\lint-results-debug.xml'
$lintErrors = 0; $lintWarnings = 0
if (Test-Path $lintXml) {
    [xml]$lint = Get-Content $lintXml -Raw
    foreach ($issue in $lint.issues.issue) {
        if ($issue.severity -eq 'Error' -or $issue.severity -eq 'Fatal') { $lintErrors++ }
        elseif ($issue.severity -eq 'Warning') { $lintWarnings++ }
    }
} else {
    $problems.Add('No lint report found')
}
if ($lintErrors -gt 0) { $problems.Add("Lint found $lintErrors error(s)") }

# ---- summary ----
Write-Host ''
Write-Host '==================== verify summary ===================='
Write-Host ("Tests:       {0} run, {1} failed, {2} skipped ({3} of them screenshot tests)" -f $tests, $failed, $skipped, $screenshotTests)
foreach ($name in $failedNames) { Write-Host "  FAILED: $name" }
Write-Host ("Screenshots: {0} PNG(s) in {1}" -f $shots.Count, $shotDir)
if (Test-Path $apk) {
    Write-Host ("APK:         {0} ({1:N1} MB)" -f $apk, ((Get-Item $apk).Length / 1MB))
} else {
    Write-Host 'APK:         not built'
}
if (Test-Path $releaseApk) {
    Write-Host ("Release APK: {0} ({1:N1} MB, signed with the release key)" -f $releaseApk, ((Get-Item $releaseApk).Length / 1MB))
} elseif (Test-Path $releaseUnsigned) {
    Write-Host ("Release APK: {0} ({1:N1} MB, UNSIGNED - no keystore on this machine; see local.properties)" -f $releaseUnsigned, ((Get-Item $releaseUnsigned).Length / 1MB))
} else {
    $problems.Add('The release APK was not built')
    Write-Host 'Release APK: not built'
}
Write-Host ("Lint:        {0} error(s), {1} warning(s)  (report: app\build\reports\lint-results-debug.html)" -f $lintErrors, $lintWarnings)

if ($problems.Count -gt 0) {
    Write-Host ''
    Write-Host 'RESULT: FAILED'
    foreach ($p in $problems) { Write-Host "  - $p" }
    exit 1
}
Write-Host 'RESULT: OK'
exit 0
