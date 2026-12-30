[CmdletBinding()]
param(
    [Parameter(Mandatory=$true)][ValidatePattern('^[a-z]+-service$')][string]$Service,
    [Parameter(Mandatory=$true)][int]$ExpectedProcessId,
    [Parameter(Mandatory=$true)][string]$JarPath,
    [Parameter(Mandatory=$true)][ValidatePattern('^[A-Fa-f0-9]{64}$')][string]$ExpectedJarSha256,
    [Parameter(Mandatory=$true)][ValidateRange(1024,65535)][int]$Port,
    [ValidateRange(1,120)][int]$TimeoutSeconds=60,
    [string]$EvidencePath
)
$ErrorActionPreference='Stop'
$jar=(Resolve-Path -LiteralPath $JarPath).Path
if([IO.Path]::GetFileName($jar) -notlike "$Service-*.jar"){throw 'Service and jar name mismatch'}
if((Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash -ne $ExpectedJarSha256){throw 'Unexpected runtime artifact hash'}
$process=Get-CimInstance Win32_Process -Filter "ProcessId=$ExpectedProcessId"
if(!$process -or $process.Name -ne 'java.exe' -or !$process.CommandLine.Replace('\','/').Contains($jar.Replace('\','/'))){throw 'Unexpected runtime process or jar'}
$uri="http://127.0.0.1:$Port/actuator/health"
Add-Type -AssemblyName System.Net.Http
$handler=[Net.Http.HttpClientHandler]::new()
$handler.AllowAutoRedirect=$false
$handler.UseProxy=$false
$client=[Net.Http.HttpClient]::new($handler)
$client.Timeout=[TimeSpan]::FromSeconds(2)
$client.DefaultRequestHeaders.ConnectionClose=$true
$clock=[Diagnostics.Stopwatch]::StartNew()
$attempts=0
$last='No response'
try {
    while($clock.Elapsed.TotalSeconds -lt $TimeoutSeconds) {
        $attempts++
        $current=Get-Process -Id $ExpectedProcessId -ErrorAction SilentlyContinue
        if(!$current -or $current.HasExited){throw "$Service process exited before readiness"}
        $response=$null
        try {
            $remaining=[Math]::Max(1,($TimeoutSeconds*1000)-[int]$clock.ElapsedMilliseconds)
            $cancel=[Threading.CancellationTokenSource]::new([Math]::Min(2000,$remaining))
            try {$response=$client.GetAsync($uri,$cancel.Token).GetAwaiter().GetResult()}
            finally {$cancel.Dispose()}
            # ReadAsString handles actuator's vendor JSON content type correctly in Windows PowerShell.
            $body=$response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
            $last="HTTP $([int]$response.StatusCode)"
            if([int]$response.StatusCode -eq 200) {
                $health=$body|ConvertFrom-Json
                if($health.status -eq 'UP') {
                    $listeners=@(Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue)
                    if($listeners.Count -ne 1 -or $listeners[0].OwningProcess -ne $ExpectedProcessId -or $listeners[0].LocalAddress -ne '127.0.0.1'){throw 'Readiness listener is not the expected loopback process'}
                    $proof=[ordered]@{service=$Service;pid=$ExpectedProcessId;uri=$uri;jarSha256=$ExpectedJarSha256;status='UP';httpStatus=200;attempts=$attempts;elapsedMs=$clock.ElapsedMilliseconds;readyAt=(Get-Date).ToUniversalTime().ToString('o')}
                    $json=$proof|ConvertTo-Json -Compress
                    if($EvidencePath){Add-Content -LiteralPath $EvidencePath -Value $json}
                    Write-Output $json
                    return
                }
                $last="HTTP 200 status=$($health.status)"
            }
        } catch {
            if($_.Exception.Message -eq 'Readiness listener is not the expected loopback process'){throw}
            $last=$_.Exception.Message
        } finally {if($response){$response.Dispose()}}
        $remaining=($TimeoutSeconds*1000)-[int]$clock.ElapsedMilliseconds
        if($remaining -gt 0){Start-Sleep -Milliseconds ([Math]::Min(200,$remaining))}
    }
    throw "$Service readiness deadline exceeded at $uri after $attempts attempts; last=$last"
} finally {$client.Dispose();$handler.Dispose()}
