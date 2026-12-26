# Builds Hop once, by the rules in AGENTS.md. It runs from the build folder (sync.sh puts it there):
#   powershell -ExecutionPolicy Bypass -File ...\scratchpad\hop-build\tools\build.ps1
$ErrorActionPreference = 'Stop'
$build = Split-Path -Parent $PSScriptRoot
if ((Split-Path -Leaf $build) -ne 'hop-build') { throw "Run it from the build folder (hop-build), not from $build." }

# One build at a time.
$lock = New-Object System.Threading.Mutex($false, 'Local\HopBuild')
if (-not $lock.WaitOne(0)) { throw 'Another Hop build is running.' }
try {
    # WSL -> build folder, 120 s at most. If WSL hangs this stops here: no retry and no wsl --shutdown.
    $target = '/mnt/' + $build.Substring(0, 1).ToLower() + $build.Substring(2).Replace('\', '/')
    $wsl = Start-Process wsl.exe -NoNewWindow -PassThru -ArgumentList `
        "-d Ubuntu-24.04 -u aidem1262 -- timeout 110 bash /home/aidem1262/Proyectos/Hop/android/tools/sync.sh `"$target`""
    $null = $wsl.Handle # keeps the exit code readable after it ends
    if (-not $wsl.WaitForExit(120000)) {
        Stop-Process -Id $wsl.Id -ErrorAction SilentlyContinue
        throw 'WSL did not answer in 120 s. Stopped; nothing was retried or restarted.'
    }
    if ($wsl.ExitCode -ne 0) { throw "The copy from WSL failed (code $($wsl.ExitCode))." }

    $properties = Join-Path $build 'local.properties'
    if (-not (Test-Path $properties)) {
        $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
        if (-not (Test-Path $sdk)) { throw "No Android SDK in $sdk. Set ANDROID_HOME." }
        [IO.File]::WriteAllText($properties, 'sdk.dir=' + $sdk.Replace('\', '/') + "`n")
    }

    # In the foreground, tests and APK in the same run; --no-daemon leaves nothing behind.
    Write-Host 'Building. The first time can take several minutes (it downloads the libraries).'
    Push-Location $build
    try {
        & .\gradlew.bat --no-daemon --no-parallel :app:testDebugUnitTest :app:assembleRelease
        if ($LASTEXITCODE -ne 0) { throw "Gradle failed (code $LASTEXITCODE)." }
    } finally { Pop-Location }
    Write-Host "APK: $build\app\build\outputs\apk\release\app-release.apk"
} finally {
    $lock.ReleaseMutex()
    $lock.Dispose()
}
