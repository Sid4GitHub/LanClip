<#
.SYNOPSIS
    Installs the LanClip host for the current user. Keep this file next to lanclip-host.exe.
.PARAMETER Autostart
    Starts LanClip when you sign in.
.PARAMETER SkipFirewall
    Leaves the firewall alone. Otherwise Windows asks for administrator approval once.
.PARAMETER Uninstall
    Removes the program, autostart and firewall rule. Pairing, settings and logs are kept in
    %LOCALAPPDATA%\LanClip.
#>
param(
    [switch]$Autostart,
    [switch]$SkipFirewall,
    [switch]$Uninstall,
    [string]$Destination = (Join-Path $env:LOCALAPPDATA 'Programs\LanClip')
)
$ErrorActionPreference = 'Stop'
$ruleName = 'LanClip Local Wi-Fi Bridge (Private)'
$runKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
$exe = Join-Path $Destination 'lanclip-host.exe'

function Invoke-Elevated([string]$Command) {
    $encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes("`$ErrorActionPreference = 'Stop'; $Command"))
    $process = Start-Process powershell.exe -Verb RunAs -WindowStyle Hidden -Wait -PassThru `
        -ArgumentList '-NoProfile', '-EncodedCommand', $encoded
    if ($process.ExitCode -ne 0) { throw 'The firewall change failed' }
}

if (Get-Process lanclip-host -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exe }) {
    throw 'LanClip is running. Choose Exit in its tray menu, then run this again.'
}
$removeRule = "Get-NetFirewallRule -DisplayName '$ruleName' -ErrorAction SilentlyContinue | Remove-NetFirewallRule"

if ($Uninstall) {
    Remove-ItemProperty -Path $runKey -Name LanClip -ErrorAction SilentlyContinue
    Remove-Item -LiteralPath $exe -ErrorAction SilentlyContinue
    if (-not $SkipFirewall) { Invoke-Elevated $removeRule }
    Write-Output 'LanClip was removed.'
    return
}

$source = Join-Path $PSScriptRoot 'lanclip-host.exe'
if (-not (Test-Path -LiteralPath $source)) { throw "lanclip-host.exe was not found next to this script" }
New-Item -ItemType Directory -Force -Path $Destination | Out-Null
Copy-Item -LiteralPath $source -Destination $exe -Force

if ($Autostart) {
    if (-not (Test-Path $runKey)) { New-Item -Path $runKey | Out-Null }
    Set-ItemProperty -Path $runKey -Name LanClip -Value "`"$exe`""
}
if (-not $SkipFirewall) {
    # By program, so it also covers another port if 54821 is taken. Private networks only.
    $program = $exe.Replace("'", "''")
    Invoke-Elevated "$removeRule; New-NetFirewallRule -DisplayName '$ruleName' -Direction Inbound -Action Allow -Protocol TCP -Program '$program' -Profile Private | Out-Null"
}
Write-Output "LanClip was installed to $exe"
