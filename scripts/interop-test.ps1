# Runs the real Kotlin client against the real Rust host over loopback.
# Needs Rust, and a JDK in JAVA_HOME or on PATH.
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
$dir = Join-Path ([IO.Path]::GetTempPath()) ("lanclip-interop-" + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $dir | Out-Null
$env:LANCLIP_INTEROP_DIR = $dir
$hostProcess = $null
try {
    Push-Location (Join-Path $root 'windows-host')
    try {
        cargo test --locked --no-run
        if ($LASTEXITCODE -ne 0) { throw 'The host tests did not build' }
        $hostProcess = Start-Process cargo -NoNewWindow -PassThru -ArgumentList `
            'test', '--locked', '--lib', 'interop_with_the_kotlin_client', '--', '--ignored'
        # Reading the handle now keeps the exit code available later.
        $null = $hostProcess.Handle
    } finally { Pop-Location }

    $deadline = (Get-Date).AddSeconds(60)
    while (-not (Test-Path (Join-Path $dir 'qr.json'))) {
        if ($hostProcess.HasExited -or (Get-Date) -gt $deadline) { throw 'The host did not start' }
        Start-Sleep -Milliseconds 200
    }

    Push-Location $root
    try {
        .\gradlew.bat :app:testDebugUnitTest --tests '*HostInteropTest' --rerun --console=plain -q
        if ($LASTEXITCODE -ne 0) { throw 'The Kotlin client failed' }
    } finally { Pop-Location }

    if (-not $hostProcess.WaitForExit(30000)) { throw 'The host did not see the client finish' }
    if ($hostProcess.ExitCode -ne 0) { throw 'The host checks failed' }
    Write-Output 'Interop test passed'
} finally {
    if ($hostProcess -and -not $hostProcess.HasExited) {
        New-Item -ItemType File -Force -Path (Join-Path $dir 'done') | Out-Null
        $null = $hostProcess.WaitForExit(10000)
    }
    Remove-Item -Recurse -Force -LiteralPath $dir -ErrorAction SilentlyContinue
    Remove-Item Env:\LANCLIP_INTEROP_DIR
}
