<#
.SYNOPSIS
  Reads Rookie Sideloader's mirror key (X-API-Key) out of a Rookie binary.

.DESCRIPTION
  The key is not in Rookie's source: Properties/ApiKey.cs is an empty placeholder that build.cmd
  fills at build time and scrubs afterwards. It is, however, present in the released binary as
  assembly metadata, so it can be read back with no contact with the mirror operator.

  Why this script reads bytes instead of loading the assembly: Windows Defender often blocks
  loading Rookie's executable ("contains a virus or potentially unwanted software" - Rookie's own
  README documents these false positives), so [Assembly]::LoadFile is not dependable. The
  assembly-metadata blob stores the name and the value next to each other, so one scan finds it.

  The value is masked unless -Reveal is given, so it does not end up in a log or a terminal
  capture by accident. Nothing is written to disk.

.EXAMPLE
  .\scripts\find-rsl-key.ps1 -Reveal
  .\scripts\find-rsl-key.ps1 -Path "$env:LOCALAPPDATA\...\AndroidSideloader.exe"
#>
param(
  [string]$Path = "C:\RSL\AndroidSideloader.exe",
  [switch]$Reveal
)

$candidates = @()
if (Test-Path $Path) { $candidates += $Path }
else { Write-Warning "no file at $Path" }

# Common places a current Rookie may have put the app, plus a downloaded copy.
foreach ($extra in @(
    "C:\RSL\Sideloader Launcher.exe",
    (Join-Path $env:TEMP "AndroidSideloader.exe")
  )) {
  if ((Test-Path $extra) -and ($candidates -notcontains $extra)) { $candidates += $extra }
}

$needle = [System.Text.Encoding]::ASCII.GetBytes("API_KEY")
$found = $false

foreach ($file in $candidates) {
  $bytes = $null
  try { $bytes = [System.IO.File]::ReadAllBytes($file) } catch { Write-Warning "could not read $file : $($_.Exception.Message)"; continue }
  for ($i = 0; $i -lt $bytes.Length - $needle.Length; $i++) {
    $ok = $true
    for ($j = 0; $j -lt $needle.Length; $j++) { if ($bytes[$i + $j] -ne $needle[$j]) { $ok = $false; break } }
    if (-not $ok) { continue }
    $found = $true
    # The metadata blob stores "length, name, length, value": the byte before the name is its
    # length (7 for API_KEY) and the byte after it is the value's length. Reading those two is
    # exact; scanning for printable text would also pick up the length byte, which is '@' for a
    # 64-character value.
    $value = ""
    $nameLength = if ($i -gt 0) { $bytes[$i - 1] } else { 0 }
    $valueLength = if ($i + $needle.Length -lt $bytes.Length) { $bytes[$i + $needle.Length] } else { 0 }
    if ($nameLength -eq $needle.Length -and $valueLength -gt 0 -and $valueLength -lt 0x80 -and
        ($i + $needle.Length + $valueLength) -lt $bytes.Length) {
      $value = [System.Text.Encoding]::ASCII.GetString($bytes, $i + $needle.Length + 1, $valueLength)
    } else {
      $sb = New-Object System.Text.StringBuilder
      $k = $i + $needle.Length + 1
      while ($k -lt $bytes.Length -and $bytes[$k] -ge 32 -and $bytes[$k] -lt 127) {
        [void]$sb.Append([char]$bytes[$k]); $k++
      }
      $value = $sb.ToString()
    }
    Write-Host "file:  $file"
    Write-Host "name:  API_KEY"
    if ([string]::IsNullOrWhiteSpace($value)) {
      Write-Host "value: (empty - this build ships no key, so the mirror will not answer it)"
    } else {
      $classes = if ($value -match '^[0-9a-f]+$') { "lowercase hex" } elseif ($value -match '^[A-Za-z0-9]+$') { "letters and digits" } else { "mixed" }
      if ($Reveal) { Write-Host "value: $value" }
      else { Write-Host ("value: {0}...{1}  ({2} chars, {3}; pass -Reveal to see it)" -f $value.Substring(0, 4), $value.Substring($value.Length - 2), $value.Length, $classes) }
      Write-Host "use:   node scripts/probe-vrp-mirror.mjs --api-key <value>"
    }
  }
}

if (-not $found) {
  Write-Host "No API_KEY found in: $($candidates -join ', ')"
  Write-Host "An older Rookie (before 3.3, April 2026) has no key at all; a current AndroidSideloader.exe does."
}
