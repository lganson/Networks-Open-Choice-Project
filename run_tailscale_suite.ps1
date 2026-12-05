param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$ReceiverHost,

    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$ExtraArgs
)

$ErrorActionPreference = "Stop"

$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole(
    [Security.Principal.WindowsBuiltInRole]::Administrator
)
if (-not $isAdmin) {
    Write-Warning "PowerShell is not elevated. Windows Clumsy OS-level injection requires running PowerShell as Administrator (or pass --no-os-netem)."
}

if (-not (Test-Path "bin")) {
    New-Item -ItemType Directory -Path "bin" | Out-Null
}
javac -d bin (Get-ChildItem -Path rdt\src -Recurse -Filter *.java).FullName
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

java -cp bin test.TailscaleExperimentRunner --host $ReceiverHost @ExtraArgs
