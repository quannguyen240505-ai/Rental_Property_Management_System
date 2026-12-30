[CmdletBinding()]
param([string]$ExpectedRoot = (Split-Path -Parent $PSScriptRoot))
$ErrorActionPreference = 'Stop'
$ExpectedRoot = (Resolve-Path -LiteralPath $ExpectedRoot).Path
$services = @(
    @{Name='Auth';Port=8081}, @{Name='Property';Port=8082},
    @{Name='Rental';Port=8083}, @{Name='Billing';Port=8087},
    @{Name='Payment';Port=8089}
)
$listeners = @(Get-NetTCPConnection -State Listen -ErrorAction SilentlyContinue)
$rows = foreach ($service in $services) {
    $listener = $listeners | Where-Object LocalPort -eq $service.Port | Select-Object -First 1
    $source = 'NOT RUNNING'
    $processId = $null
    if ($listener) {
        $processId = $listener.OwningProcess
        $process = Get-CimInstance Win32_Process -Filter "ProcessId=$processId"
        if ($process.CommandLine -and $process.CommandLine.IndexOf($ExpectedRoot,[StringComparison]::OrdinalIgnoreCase) -ge 0) {
            $source = 'EXPECTED SOURCE'
        } else { $source = 'CHECK SOURCE IN STS' }
    }
    [pscustomobject]@{Service=$service.Name;Port=$service.Port;ProcessId=$processId;Source=$source}
}
$rows | Format-Table -AutoSize
Write-Host "Expected source: $ExpectedRoot"
Write-Host 'No processes or database records were changed. Billing local proxy expects BILLING_PORT=8087.'
