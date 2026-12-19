# Shared helpers for the scripts in this folder. Dot-source it: . "$PSScriptRoot\common.ps1"

$ProjectRoot = Split-Path -Parent $PSScriptRoot
$DefaultJavaHome = 'C:\Program Files\Android\Android Studio\jbr'

# Major Java version of a JDK folder, read from its "release" file. 0 if it cannot be told.
function Get-JavaMajor([string]$javaHome) {
    if ([string]::IsNullOrWhiteSpace($javaHome)) { return 0 }
    $release = Join-Path $javaHome 'release'
    if (-not (Test-Path $release)) { return 0 }
    $line = Select-String -Path $release -Pattern '^JAVA_VERSION="([^"]+)"' | Select-Object -First 1
    if ($null -eq $line) { return 0 }
    $version = $line.Matches[0].Groups[1].Value
    $parts = $version.Split('.')
    # Java 8 and older report "1.8.0_x".
    if ($parts[0] -eq '1' -and $parts.Length -gt 1) { return [int]$parts[1] }
    return [int]($parts[0] -replace '[^0-9].*$', '')
}

# Gradle for this project needs Java 17 or newer. Keep JAVA_HOME if it already is, otherwise
# use Android Studio's bundled JDK.
function Set-ProjectJavaHome {
    $current = Get-JavaMajor $env:JAVA_HOME
    if ($current -ge 17) {
        Write-Host "Using JAVA_HOME=$env:JAVA_HOME (Java $current)"
        return
    }
    $fallback = Get-JavaMajor $DefaultJavaHome
    if ($fallback -lt 17) {
        throw "No Java 17+ found. JAVA_HOME='$env:JAVA_HOME' is Java $current, and '$DefaultJavaHome' is missing or older. Install Android Studio or set JAVA_HOME to a JDK 17+."
    }
    $env:JAVA_HOME = $DefaultJavaHome
    Write-Host "Using JAVA_HOME=$env:JAVA_HOME (Java $fallback)"
}

# Runs the Gradle wrapper with the given arguments and returns its exit code.
function Invoke-Gradle([string[]]$arguments) {
    Write-Host "> gradlew $($arguments -join ' ')"
    $previous = $ErrorActionPreference
    # Gradle writes warnings to stderr; that must not stop the script.
    $ErrorActionPreference = 'Continue'
    try {
        # Out-Host: show Gradle's output instead of returning it from this function.
        & (Join-Path $ProjectRoot 'gradlew.bat') @arguments | Out-Host
        return $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
    }
}
