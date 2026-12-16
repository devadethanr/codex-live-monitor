# Install only the independent monitor. No Codex process or configuration changes.
param([int]$Port = 8765, [switch]$HidePreviews, [string]$CodexHome = "")
$ErrorActionPreference = 'Stop'
$source = Join-Path $PSScriptRoot '..\host\monitor.py'
$dest = Join-Path $env:LOCALAPPDATA 'AgentWatch'
New-Item -ItemType Directory -Path $dest -Force | Out-Null
Copy-Item -LiteralPath $source -Destination (Join-Path $dest 'monitor.py') -Force
$python = Get-Command python -ErrorAction SilentlyContinue
if (-not $python) { $python = Get-Command py -ErrorAction SilentlyContinue }
if (-not $python) { throw 'Python 3.10+ is required. Install it from python.org first.' }
Write-Host "Agent Watch installed in $dest. Keep this window open while monitoring."
$monitorArgs = @((Join-Path $dest 'monitor.py'), '--port', "$Port")
if ($HidePreviews) { $monitorArgs += '--hide-previews' }
if ($CodexHome) { $monitorArgs += @('--codex-home', $CodexHome) }
& $python.Source @monitorArgs
