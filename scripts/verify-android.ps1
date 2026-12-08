<#
.SYNOPSIS
  PodWash Android verification for Windows PowerShell. Twin of scripts/verify-android.sh;
  keep the tier-to-task mapping identical.

.EXAMPLE
  scripts\verify-android.ps1                      # unit tier
  scripts\verify-android.ps1 focused :core:test --tests '*AdSpan*'
  scripts\verify-android.ps1 ui -Device R5CT1234
  scripts\verify-android.ps1 release
  scripts\verify-android.ps1 unit -DryRun

.NOTES
  Tiers: focused | unit | ui | release (see verify-android.sh for details).
  -AllowSkips tolerates skipped tests (never for a Done gate).
#>
[CmdletBinding(PositionalBinding = $false)]
param(
    [Parameter(Position = 0)]
    [ValidateSet('focused', 'unit', 'ui', 'release')]
    [string]$Tier = 'unit',
    [string]$Device = $env:ANDROID_SERIAL,
    [switch]$DryRun,
    [switch]$AllowSkips,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs = @()
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
Set-Location $repoRoot

$filtered = 0
switch ($Tier) {
    'focused' {
        if ($GradleArgs.Count -eq 0) {
            Write-Error "focused tier needs Gradle tasks, e.g. :core:test --tests '*Foo*'"
            exit 2
        }
        $tasks = @()
        $filtered = 1
    }
    'unit' { $tasks = @('unitTests') }
    'ui' {
        $tasks = @(':app:testDebugUnitTest')
        if ($Device) { $tasks += ':app:connectedDebugAndroidTest' }
    }
    'release' {
        $tasks = @(':app:verifyNoTestFixturesInRelease', ':app:assembleRelease', ':app:assembleInternal',
            ':app:bundleRelease', ':app:lintRelease', 'ktlintCheck')
    }
}
if ($Tier -ne 'focused' -and $GradleArgs.Count -gt 0) { $filtered = 1 }

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$runId = "android-verify-$stamp-$PID"
$resultsDir = Join-Path 'build' 'test-results'
$runDir = Join-Path $resultsDir $runId
$argv = @('-p', 'android', '--console=plain', '--continue', "-Ppodwash.verifyRunId=$runId") + $tasks + $GradleArgs
$gradlew = Join-Path 'android' 'gradlew.bat'

Write-Output "verify-android.ps1: tier=$Tier filtered=$filtered device=$(if ($Device) { $Device } else { 'none' })"
if ($DryRun) {
    Write-Output "verify-android.ps1: DRY_RUN argv: $gradlew $($argv -join ' ')"
    Write-Output "VERIFY RESULT: exit=0 total=0 passed=0 failed=0 skipped=0 filtered=$filtered tier=$Tier platform=android class=tests elapsed_s=0"
    exit 0
}

New-Item -ItemType Directory -Force (Join-Path $runDir 'junit') | Out-Null
$started = Get-Date
Write-Output "verify-android.ps1: RUN $runId -> $runDir"
$savedSerial = $env:ANDROID_SERIAL
if ($Device) { $env:ANDROID_SERIAL = $Device }
$log = Join-Path $runDir 'gradle.log'
# Windows PowerShell 5.1 wraps native stderr in error records; keep them as log text.
$ErrorActionPreference = 'Continue'
& $gradlew @argv 2>&1 | ForEach-Object { "$_" } | Out-File -FilePath $log -Encoding utf8
$gradleExit = $LASTEXITCODE
$ErrorActionPreference = 'Stop'
$env:ANDROID_SERIAL = $savedSerial
$elapsed = [int]((Get-Date) - $started).TotalSeconds
Select-String -Path $log -Pattern 'FAILED|FAILURE:|BUILD (SUCCESSFUL|FAILED)|^e: ' | Select-Object -Last 40 | ForEach-Object { $_.Line }

$total = 0; $failed = 0; $skipped = 0
Get-ChildItem -Path android -Recurse -Filter 'TEST-*.xml' -ErrorAction SilentlyContinue |
    Where-Object { $_.FullName -match '[\\/]build[\\/].*test-results[\\/]' -and $_.LastWriteTime -ge $started } |
    ForEach-Object {
        $module = ($_.FullName.Substring((Resolve-Path android).Path.Length + 1) -split '[\\/]')[0]
        Copy-Item $_.FullName (Join-Path $runDir "junit\$module-$($_.Name)")
        $suite = ([xml](Get-Content -Raw $_.FullName)).testsuite
        $total += [int]$suite.tests
        $failed += [int]$suite.failures + [int]$suite.errors
        $skipped += [int]$suite.skipped
    }
$passed = $total - $failed - $skipped

$finalExit = $gradleExit
if ($skipped -gt 0) {
    if ($AllowSkips -or $env:VERIFY_ALLOW_SKIPS -eq '1') {
        Write-Output "verify-android.ps1: WARNING: $skipped skipped test(s) allowed"
    } else {
        Write-Output "verify-android.ps1: FAIL: $skipped skipped test(s); mapped tests must run, not skip"
        if ($finalExit -eq 0) { $finalExit = 1 }
    }
}
if ($Tier -ne 'release' -and $finalExit -eq 0 -and $total -eq 0) {
    Write-Output 'verify-android.ps1: FAIL: no tests ran (stale or missing test reports)'
    $finalExit = 1
}
$class = if ($finalExit -ne 0 -and $failed -eq 0) { 'build' } else { 'tests' }

$result = "exit=$finalExit total=$total passed=$passed failed=$failed skipped=$skipped filtered=$filtered tier=$Tier platform=android class=$class elapsed_s=$elapsed"
Write-Output ''
Write-Output '============ ANDROID VERIFY SUMMARY ============'
Write-Output "  executed: $total   passed: $passed   failed: $failed   SKIPPED: $skipped"
Write-Output "  tier: $Tier   gradle exit: $gradleExit   elapsed_s: $elapsed"
if ($filtered -eq 1) { Write-Output '  NOTE: filtered run; a Done gate needs the unfiltered unit tier green.' }
Write-Output "  log: $log"
Write-Output '================================================'
Write-Output "VERIFY RESULT: $result"

$gitSha = (git rev-parse --short=12 HEAD 2>$null)
if (-not $gitSha) { $gitSha = 'unknown' }
$json = [ordered]@{
    run_id = $runId; exit = $finalExit; total = $total; passed = $passed; failed = $failed
    skipped = $skipped; filtered = $filtered; tier = $Tier; platform = 'android'; class = $class
    elapsed_s = $elapsed; git_sha = $gitSha; device = "$Device"; log = $log
} | ConvertTo-Json -Compress
$utf8 = New-Object System.Text.UTF8Encoding($false)
[IO.File]::WriteAllText((Join-Path $repoRoot (Join-Path $runDir 'result.json')), $json + "`n", $utf8)
Copy-Item (Join-Path $runDir 'result.json') (Join-Path $resultsDir 'android-latest.json') -Force
exit $finalExit
