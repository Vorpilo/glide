#Requires -Version 7.4

<#
.SYNOPSIS
Checks, tests and builds Glide for Windows and Android.

.DESCRIPTION
The finished programs are dist\Glide.exe and dist\Glide.apk. Every build starts
fresh and cleans up after itself, also when something fails, so nothing else is
left in the repository.

Green means passed, red means failed and grey means not done. The summary at
the end shows how far the build came.

.PARAMETER SkipAndroid
Builds only the Windows app.

.EXAMPLE
./build.ps1
#>
param([switch]$SkipAndroid)

$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true

$dist = Join-Path $PSScriptRoot 'dist'
$program = Join-Path $dist 'Glide.exe'
$app = Join-Path $dist 'Glide.apk'
$android = Join-Path $PSScriptRoot 'android'
$work = Join-Path ([IO.Path]::GetTempPath()) "glide-build-$(New-Guid)"

$cleanUp = {
    $leftovers = @($work) + ('.gradle', '.kotlin', 'build', 'app/build' | ForEach-Object { Join-Path $android $_ })
    $leftovers | Where-Object { Test-Path $_ } | Remove-Item -Recurse -Force
}

# Without a daemon, no program stays behind that still uses the files.
function Invoke-Gradle([string]$Task) {
    & "$android/gradlew.bat" --project-dir $android --no-daemon --console=plain --quiet $Task
}

$windowsSteps = @(
    @{
        Name = 'Checking the format'
        Run  = {
            $messy = gofmt -l .
            if ($messy) { throw "These files need gofmt: $($messy -join ', ')" }
        }
    }
    @{ Name = 'Checking the code'; Run = { go vet ./... } }
    @{ Name = 'Testing'; Run = { go test ./... } }
    @{
        Name = 'Building Glide.exe'
        Run  = {
            $built = Join-Path $work 'Glide.exe'
            go build -tags production -trimpath -ldflags '-w -s -H windowsgui' -o $built .
            New-Item -ItemType Directory $dist -Force | Out-Null
            Move-Item $built $program -Force
        }
    }
    @{ Name = 'Cleaning up'; Run = $cleanUp }
)
$androidSteps = @(
    @{ Name = 'Checking the code'; Run = { Invoke-Gradle lintDebug } }
    @{ Name = 'Testing'; Run = { Invoke-Gradle testDebugUnitTest } }
    @{
        Name = 'Building Glide.apk'
        Run  = {
            Invoke-Gradle assembleRelease
            Move-Item "$android/app/build/outputs/apk/release/app-release.apk" $app -Force
        }
    }
    @{ Name = 'Cleaning up'; Run = $cleanUp }
)
$parts = @(@{ Name = 'Windows app'; Steps = $windowsSteps; Result = $program })
if (-not $SkipAndroid) { $parts += @{ Name = 'Android app'; Steps = $androidSteps; Result = $app } }
$all = $parts.Steps

# Prints what a step says, in the colour that fits.
filter Write-Detail {
    $line = "$_".TrimEnd()
    $color = switch -Regex -CaseSensitive ($line) {
        '^ok\s' { 'Green'; break }
        '^\s*--- FAIL|^FAIL|^panic:|\.go:\d+' { 'Red'; break }
        '^e: |FAILED$|^BUILD FAILED|\.kts?:\d+|[Ee]rror: |went wrong:$' { 'Red'; break }
        '^w: |[Ww]arning: ' { 'Yellow'; break }
        '\[no test files\]$' { 'DarkGray'; break }
        default { 'Gray' }
    }
    # Go puts tabs between the result, the package and the time.
    $cells = $line -split '\s*\t'
    if ($cells.Count -eq 3) { $line = $cells[0].PadRight(6) + $cells[1].PadRight(44) + $cells[2] }
    if ($line) { Write-Host "      $line" -ForegroundColor $color }
}

function Write-Result([string]$Mark, [string]$Color, [string]$Text, [string]$Note) {
    Write-Host "  $($Mark.PadRight(4))  " -ForegroundColor $Color -NoNewline
    Write-Host $Text.PadRight(22) -NoNewline
    Write-Host $Note -ForegroundColor DarkGray
}

function Format-Time([TimeSpan]$Time) {
    if ($Time.TotalMinutes -lt 1) { return '{0:N1} s' -f $Time.TotalSeconds }
    '{0} min {1} s' -f [Math]::Floor($Time.TotalMinutes), $Time.Seconds
}

function Invoke-Step([hashtable]$Step) {
    Write-Host "`n[$($all.IndexOf($Step) + 1)/$($all.Count)] $($Step.Name)..." -ForegroundColor Cyan
    $start = $clock.Elapsed
    $Step.Result = 'FAIL'
    try {
        & $Step.Run 2>&1 | Write-Detail
    }
    catch {
        Write-Result 'FAIL' Red $Step.Name (Format-Time ($clock.Elapsed - $start))
        # The tool has said why already, so its exit code would tell nothing new.
        $why = $_.Exception -is [Management.Automation.NativeCommandExitException] ? 'See the red lines above.' : "$_"
        throw "$($Step.Name) failed. $why"
    }
    $Step.Result = 'PASS'
    $Step.Time = Format-Time ($clock.Elapsed - $start)
    Write-Result 'PASS' Green $Step.Name $Step.Time
}

$before = $env:GOCACHE, $env:GOTMPDIR
$clock = [Diagnostics.Stopwatch]::StartNew()
$failed = $null

Push-Location $PSScriptRoot
try {
    if (Get-Process glide -ErrorAction Ignore | Where-Object Path -EQ $program) {
        throw 'Glide is running from the dist folder. Close it and build again.'
    }
    $env:GOCACHE = (New-Item -ItemType Directory (Join-Path $work 'cache')).FullName
    $env:GOTMPDIR = (New-Item -ItemType Directory (Join-Path $work 'tmp')).FullName

    foreach ($part in $parts) {
        Write-Host "`n=== $($part.Name) ===" -ForegroundColor Magenta
        try {
            $part.Steps | Select-Object -SkipLast 1 | ForEach-Object { Invoke-Step $_ }
        }
        finally {
            Invoke-Step $part.Steps[-1]
        }
    }
}
catch {
    $failed = $_.Exception.Message
}
finally {
    Pop-Location
    $env:GOCACHE, $env:GOTMPDIR = $before
}

Write-Host "`n=== Summary ===" -ForegroundColor Magenta
foreach ($part in $parts) {
    Write-Host "`n$($part.Name)" -ForegroundColor Cyan
    foreach ($step in $part.Steps) {
        switch ($step.Result) {
            'PASS' { Write-Result 'PASS' Green $step.Name $step.Time }
            'FAIL' { Write-Result 'FAIL' Red $step.Name 'stopped here' }
            default { Write-Result '-' DarkGray $step.Name 'not done' }
        }
    }
}

if ($failed) {
    Write-Host "`nBUILD FAILED after $(Format-Time $clock.Elapsed)" -ForegroundColor Red
    Write-Host "$failed`n" -ForegroundColor Red
    exit 1
}
Write-Host "`nBUILD OK in $(Format-Time $clock.Elapsed)" -ForegroundColor Green
foreach ($file in Get-Item $parts.Result) {
    Write-Host ('{0} ({1:N1} MB)' -f $file.FullName, ($file.Length / 1MB))
}
Write-Host
