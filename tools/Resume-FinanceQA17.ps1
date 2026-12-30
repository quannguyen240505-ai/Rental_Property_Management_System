[CmdletBinding()]
param([switch]$PreflightOnly)

$ErrorActionPreference = 'Stop'
$root = 'D:\RentalFinanceQA'
$repo = Split-Path -Parent $PSScriptRoot
$base = '133215e411f21fde9926d13605ebad1adb8b0075'
$registry = 'http://127.0.0.1:18761'
$gateway = 'http://127.0.0.1:18090'
$auth = 'http://127.0.0.1:18081'
$mysql = 'C:\Program Files\MySQL\MySQL Server 8.0\bin\mysql.exe'
$services = [ordered]@{
    'auth-service' = @(18081, 'qa02-auth-source', '5398bf719caaf62bfaf62e775b5d67b97280267c', 'rental_finance_qa02_auth')
    'property-service' = @(18082, 'qa03-property-source', '2de6baa571502149dcb430fd2e0b71e4d6771033', 'rental_finance_qa03_property')
    'rental-service' = @(18083, 'qa13-rental-source', 'b97645211b22290c5e0b757dbde84a40ff85bc0a', 'rental_finance_qa02_rental')
    'billing-service' = @(18084, 'qa02-finance-source', $base, 'rental_finance_qa02_billing')
    'payment-service' = @(18089, 'qa14-payment-security-source', $base, 'rental_finance_qa02_payment')
}
$registryArg = "--eureka.client.service-url.defaultZone=$registry/eureka/"

function Assert-Check($condition, [string]$message) {
    if (-not $condition) { throw $message }
}

function Listener([int]$port) {
    $rows = @(netstat -ano -p TCP | Select-String "^\s*TCP\s+\S+:$port\s+\S+\s+LISTENING\s+\d+\s*$")
    Assert-Check ($rows.Count -eq 1 -and $rows[0].Line -match "^\s*TCP\s+127\.0\.0\.1:$port\s+\S+\s+LISTENING\s+(\d+)\s*$") "Unexpected loopback listener on $port"
    [int]$Matches[1]
}

function Java-Listener([int]$port, [string]$jar, [string[]]$arguments) {
    $processId = Listener $port
    $process = Get-CimInstance Win32_Process -Filter "ProcessId=$processId"
    Assert-Check ($process.Name -eq 'java.exe' -and $process.CommandLine -and $process.CommandLine.Contains($jar)) "Unexpected Java runtime on $port"
    foreach ($argument in $arguments) {
        Assert-Check ($process.CommandLine.Contains($argument)) "Unexpected runtime configuration on $port"
    }
    $processId
}

function Get-Registrations {
    $snapshot = Invoke-RestMethod "$registry/eureka/apps" -Headers @{Accept='application/json'} -TimeoutSec 10
    $rows = @(foreach ($app in $snapshot.applications.application) {
        foreach ($instance in $app.instance) {
            [ordered]@{service=$app.name; status=$instance.status; ip=$instance.ipAddr; port=[int]$instance.port.'$'}
        }
    })
    Assert-Check ($rows.Count -eq $services.Count) 'Unexpected registry membership'
    foreach ($name in $services.Keys) {
        Assert-Check (@($rows | Where-Object { $_.service -eq $name -and $_.status -eq 'UP' -and $_.ip -eq '127.0.0.1' -and $_.port -eq $services[$name][0] }).Count -eq 1) "Invalid registry entry for $name"
    }
    $rows | Sort-Object { $_.service }
}

function Read-OwnerPassword {
    Add-Type -AssemblyName System.Windows.Forms
    $form = New-Object Windows.Forms.Form -Property @{ Text='Rental Finance QA17 - OWNER'; Width=430; Height=155; StartPosition='CenterScreen'; TopMost=$true }
    $label = New-Object Windows.Forms.Label -Property @{ Text='Enter the local QA password for owner'; Left=15; Top=12; Width=370 }
    $field = New-Object Windows.Forms.TextBox -Property @{ Left=15; Top=35; Width=380; UseSystemPasswordChar=$true }
    $ok = New-Object Windows.Forms.Button -Property @{ Text='Continue'; Left=230; Top=68; DialogResult='OK' }
    $cancel = New-Object Windows.Forms.Button -Property @{ Text='Cancel'; Left=320; Top=68; DialogResult='Cancel' }
    $form.Controls.AddRange(@($label, $field, $ok, $cancel))
    $form.AcceptButton = $ok
    $form.CancelButton = $cancel
    try {
        Assert-Check ($form.ShowDialog() -eq 'OK' -and $field.Text.Length -gt 0) 'OWNER password prompt cancelled'
        $field.Text
    } finally {
        $field.Clear()
        $form.Dispose()
    }
}

Add-Type -AssemblyName System.Net.Http
$handler = New-Object Net.Http.HttpClientHandler -Property @{ AllowAutoRedirect=$false; UseProxy=$false }
$http = [Net.Http.HttpClient]::new($handler)
$http.Timeout = [TimeSpan]::FromSeconds(15)

function Request([string]$url, [string]$token, [string]$payload) {
    $method = [Net.Http.HttpMethod]::Get
    if ($payload) { $method = [Net.Http.HttpMethod]::Post }
    $request = [Net.Http.HttpRequestMessage]::new($method, $url)
    try {
        if ($token) { $request.Headers.Authorization = [Net.Http.Headers.AuthenticationHeaderValue]::new('Bearer', $token) }
        if ($payload) { $request.Content = [Net.Http.StringContent]::new($payload, [Text.Encoding]::UTF8, 'application/json') }
        $response = $http.SendAsync($request).GetAwaiter().GetResult()
        try {
            @{status=[int]$response.StatusCode; body=$response.Content.ReadAsStringAsync().GetAwaiter().GetResult()}
        } finally { $response.Dispose() }
    } finally { $request.Dispose() }
}

function Read-Sql([string]$sql) {
    $previous = $env:MYSQL_PWD
    try {
        $env:MYSQL_PWD = $saved.DbPassword
        $rows = @($sql | & $mysql --no-defaults --protocol=TCP --host=127.0.0.1 --port=34780 "--user=$($saved.DbUser)" --batch --raw --skip-column-names)
        Assert-Check ($LASTEXITCODE -eq 0) 'Read-only QA database check failed'
        $rows
    } finally { $env:MYSQL_PWD = $previous }
}

try {
    Assert-Check ((git -C $repo branch --show-current) -eq 'finance/final-dec13') 'Unexpected backend branch'
    $pids = @{}
    $builds = [ordered]@{}
    foreach ($name in $services.Keys) {
        $port, $sourceDir, $sha, $schema = $services[$name]
        $source = Join-Path $root $sourceDir
        $jar = Join-Path $source "$name\target\$name-0.0.1-SNAPSHOT.jar"
        Assert-Check ((git -C $source rev-parse HEAD) -eq $sha) "Source checkpoint mismatch for $name"
        if ($name -ne 'payment-service') {
            Assert-Check ((git -C $source status --porcelain).Count -eq 0) "Unexpected source changes for $name"
        }
        $pids[$port] = Java-Listener $port $jar @('--eureka.client.enabled=true', $registryArg, "jdbc:mysql://127.0.0.1:34780/$schema")
        $builds[$name] = [ordered]@{sha=$sha; jarSha256=(Get-FileHash $jar).Hash}
    }
    Assert-Check ($builds['payment-service'].jarSha256 -eq '2885387348A97DD59BB189E2272881F7EAF52CCF852C1022379BF68CD1B2C996') 'Payment JAR hash mismatch'
    $patch = [ordered]@{}
    foreach ($path in @(
        'payment-service/src/main/java/com/rental/payment/config/SettlementWorkloadSecurityConfig.java',
        'payment-service/src/test/java/com/rental/payment/config/SettlementWorkloadHttpSecurityTest.java'
    )) {
        $patch[$path] = (Get-FileHash (Join-Path $repo $path)).Hash
        Assert-Check ($patch[$path] -eq (Get-FileHash (Join-Path "$root\qa14-payment-security-source" $path)).Hash) 'QA14 patch hash mismatch'
    }
    $finance = Join-Path $root 'qa02-finance-source'
    $gatewayJar = Join-Path $finance 'api-gateway\target\api-gateway-0.0.1-SNAPSHOT.jar'
    $registryJar = Join-Path $finance 'service-registry\target\service-registry-0.0.1-SNAPSHOT.jar'
    $config = Join-Path $root 'qa17-eureka-runtime\application.yml'
    $original = Join-Path $finance 'api-gateway\src\main\resources\application.yml'
    Assert-Check ((Get-FileHash $config).Hash -eq (Get-FileHash $original).Hash) 'Discovery config differs from Finance source'
    $configText = Get-Content $config -Raw
    foreach ($name in $services.Keys) { Assert-Check ($configText.Contains("lb://$($name.ToUpperInvariant())")) "Missing load-balanced route for $name" }
    $configUri = 'file:' + $config.Replace('\','/')
    $pids[18090] = Java-Listener 18090 $gatewayJar @('--eureka.client.enabled=true', $registryArg, "--spring.config.location=$configUri")
    $pids[18080] = Java-Listener 18080 $gatewayJar @('--eureka.client.enabled=false')
    $pids[18761] = Java-Listener 18761 $registryJar @()
    $pids[34780] = Listener 34780
    $builds['api-gateway'] = [ordered]@{sha=$base; jarSha256=(Get-FileHash $gatewayJar).Hash}
    $builds['service-registry'] = [ordered]@{sha=$base; jarSha256=(Get-FileHash $registryJar).Hash}
    Assert-Check ($builds['api-gateway'].jarSha256 -eq 'F22216F0F934AF64500174D2C65ACD7096CD0846B1F089E70913396392DDAEFF') 'Gateway JAR hash mismatch'
    foreach ($port in ($pids.Keys | Where-Object { $_ -ne 34780 })) {
        $health = Request "http://127.0.0.1:$port/actuator/health"
        Assert-Check ($health.status -eq 200 -and ($health.body | ConvertFrom-Json).status -eq 'UP') "Health check failed on $port"
    }
    $registrations = @(Get-Registrations)
    Write-Host 'Existing runtime verified. Eureka registration 5/5 PASS.'
    $fixture = Get-Content "$root\qa16-gateway-additional\fixture.json" -Raw | ConvertFrom-Json
    foreach ($field in @('Hold','Receipt','Room','Property','Tenant','Contract','Settlement','Checkout')) {
        Assert-Check ($fixture.$field -and [guid]$fixture.$field -ne [guid]::Empty) "Invalid QA16 fixture field $field"
    }
    $encrypted = (Get-Content "$root\qa15-runtime\credentials.dpapi" -Raw).Trim() | ConvertTo-SecureString
    $saved = [Net.NetworkCredential]::new('', $encrypted).Password | ConvertFrom-Json
    $identity = @(Read-Sql "SELECT CONCAT(@@port,'|',REPLACE(@@datadir,CHAR(92),'/'),'|',@@log_bin);")
    Assert-Check ($identity.Count -eq 1 -and $identity[0] -eq '34780|D:/RentalFinanceQA/mysql34780/data/|0') 'QA database identity mismatch'
    $fixtureRows = @(Read-Sql @"
SELECT (SELECT COUNT(*) FROM rental_finance_qa03_property.room_holds WHERE id=UUID_TO_BIN('$($fixture.Hold)')),
       (SELECT COUNT(*) FROM rental_finance_qa02_payment.deposit_receipts
        WHERE id='$($fixture.Receipt)' AND hold_id='$($fixture.Hold)' AND room_id='$($fixture.Room)'
          AND property_id='$($fixture.Property)' AND customer_id='$($fixture.Tenant)'
          AND amount=500000 AND status='OWNER_VERIFIED'),
       (SELECT COUNT(*) FROM rental_finance_qa02_payment.deposit_receipt_audit_logs WHERE receipt_id='$($fixture.Receipt)');
"@)
    Assert-Check ($fixtureRows.Count -eq 1 -and $fixtureRows[0] -match '^0\t1\t(\d+)$') 'Expected missing QA16 hold and matching Payment receipt'
    $auditCount = [int]$Matches[1]
    Write-Host "QA16 fixture verified by read-only SQL. Room Holds: 0; matching receipt: 1; audit rows: $auditCount."
    $client = 'billing-settlement-payment'
    $secret = $saved.ClientSecrets.$client
    Assert-Check ([bool]$secret) 'QA workload credential unavailable'
    $basic = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("${client}:$secret"))
    try {
        $issued = Invoke-RestMethod "$auth/oauth2/token" -Method Post -Headers @{Authorization="Basic $basic"} -ContentType 'application/x-www-form-urlencoded' -Body @{grant_type='client_credentials';audience='payment-service';scope='payment.deposits.read'} -TimeoutSec 15
    } catch { throw 'QA workload token request failed' }
    $verified = Request "http://127.0.0.1:18089/internal/deposits/$($fixture.Receipt)/verification" $issued.access_token
    Assert-Check ($verified.status -eq 200) "Direct Payment receipt verification returned $($verified.status)"
    $receipt = $verified.body | ConvertFrom-Json
    Assert-Check ($receipt.sourceReceiptId -eq $fixture.Receipt -and $receipt.holdId -eq $fixture.Hold -and
        $receipt.roomId -eq $fixture.Room -and $receipt.propertyId -eq $fixture.Property -and $receipt.customerId -eq $fixture.Tenant -and
        $receipt.amount -eq 500000 -and $receipt.status -eq 'OWNER_VERIFIED' -and $receipt.eligible -eq $true) 'Verified Payment receipt differs from QA16 fixture'
    Write-Host 'Direct Payment receipt identity and state match the QA16 fixture.'
    if ($PreflightOnly) { return }

    $password = Read-OwnerPassword
    try {
        $loginPayload = @{username='owner'; password=$password} | ConvertTo-Json -Compress
        $direct = Request "$auth/api/auth/login" -Payload $loginPayload
        $discovered = Request "$gateway/api/auth/login" -Payload $loginPayload
    } finally {
        $password = $null
        $loginPayload = $null
    }
    Assert-Check ($direct.status -eq 200 -and $discovered.status -eq 200) "OWNER login failed (direct $($direct.status), Discovery $($discovered.status))"
    $owner = $direct.body | ConvertFrom-Json
    $login = $discovered.body | ConvertFrom-Json
    Assert-Check ($owner.role -eq 'OWNER' -and $login.role -eq 'OWNER' -and $login.userId -and $login.userId -eq $owner.userId -and $login.accessToken) 'Auth Discovery OWNER identity mismatch'
    $token = $login.accessToken
    $paths = [ordered]@{
        property = "/api/rooms/$($fixture.Room)"
        rental = "/api/contracts/$($fixture.Contract)"
        billing = "/api/settlements/$($fixture.Settlement)/ledger"
    }
    $routes = [ordered]@{auth=[ordered]@{status=200; role='OWNER'; matchedDirectIdentity=$true}}
    foreach ($name in $paths.Keys) {
        $read = Request ($gateway + $paths[$name]) $token
        Assert-Check ($read.status -eq 200) "$name Discovery read returned $($read.status)"
        $data = $read.body | ConvertFrom-Json
        switch ($name) {
            property { Assert-Check ($data.id -eq $fixture.Room -and $data.status -eq 'AVAILABLE') 'Property fixture mismatch' }
            rental { Assert-Check ($data.id -eq $fixture.Contract -and $data.roomId -eq $fixture.Room -and $data.status -eq 'ENDED') 'Rental fixture mismatch' }
            billing { Assert-Check ($data.settlementId -eq $fixture.Settlement -and $data.contractId -eq $fixture.Contract -and $data.checkoutId -eq $fixture.Checkout -and $data.settlementStatus -eq 'COMPLETED' -and $null -ne $data.outstandingAmount -and $data.outstandingAmount -eq 0) 'Billing fixture mismatch' }
        }
        $routes[$name] = [ordered]@{status=$read.status; matchedFixture=$true}
        Write-Host "$name Discovery route PASS"
    }

    $propertyHold = Request "http://127.0.0.1:18082/api/room-holds/$($fixture.Hold)/deposit-eligibility" $token
    Assert-Check ($propertyHold.status -eq 404) 'Property eligibility did not return 404 for the missing hold'
    $known = "/api/deposit-receipts/$($fixture.Receipt)/history"
    $missingId = [guid]::NewGuid()
    $comparison = @(foreach ($port in @(18089,18080,18090)) {
        $origin = "http://127.0.0.1:$port"
        $byHold = Request "$origin/api/deposit-receipts?holdId=$($fixture.Hold)" $token
        Assert-Check ($byHold.status -eq 404 -and ($byHold.body | ConvertFrom-Json).code -eq 'HOLD_NOT_FOUND') "Unexpected by-hold response on $port"
        $history = Request ($origin + $known) $token
        Assert-Check ($history.status -eq 200 -and $history.body.TrimStart().StartsWith('[')) "History response is not a successful JSON array on $port"
        $historyJson = ConvertFrom-Json -InputObject ('{"entries":' + $history.body + '}')
        $entries = @($historyJson.entries)
        Assert-Check ($entries.Count -eq $auditCount) "History count mismatch on $port"
        if ($port -eq 18089) { $directHistory = $history.body }
        Assert-Check ($history.body -ceq $directHistory) "History differs from direct Payment on $port"
        $control = Request "$origin/api/deposit-receipts/$missingId/history" $token
        Assert-Check ($control.status -eq 404 -and ($control.body | ConvertFrom-Json).code -eq 'RECEIPT_NOT_FOUND') "History identity control failed on $port"
        [ordered]@{port=$port; byHoldStatus=404; byHoldCode='HOLD_NOT_FOUND'; historyStatus=200; historyRows=$entries.Count; historyMatchesDirect=$true; unknownReceiptStatus=404; unknownReceiptCode='RECEIPT_NOT_FOUND'}
    })
    $routes.payment = [ordered]@{status=200; matchedFixture=$true; verifiedReceiptAmount=500000; verifiedReceiptStatus='OWNER_VERIFIED'; historyRows=$auditCount}
    Write-Host 'Payment Discovery route PASS. History matches direct Payment; receipt identity and unknown receipt control verified.'

    $security = [ordered]@{
        missingToken = (Request ($gateway + $paths.billing)).status
        invalidToken = (Request ($gateway + $paths.billing) 'invalid-token').status
        userTokenOnInternalRoute = (Request "$gateway/internal/contracts/$($fixture.Contract)/checkout-context" $token).status
    }
    Assert-Check ($security.missingToken -eq 401 -and $security.invalidToken -eq 401 -and $security.userTokenOnInternalRoute -eq 403) "Discovery security assertions failed ($($security.Values -join ', '))"
    foreach ($port in $pids.Keys) { Assert-Check ((Listener $port) -eq $pids[$port]) "Runtime changed during QA17 on $port" }
    $registrations = @(Get-Registrations)
    $evidence = [ordered]@{
        checkedAtUtc=[DateTime]::UtcNow.ToString('o'); backendHead=(git -C $repo rev-parse HEAD)
        builds=$builds; paymentPatchSha256=$patch; mysqlPort=34780; registryPort=18761
        registrations=$registrations; registrationPassed=$registrations.Count; routes=$routes; routePassed=$routes.Count
        paymentComparison=$comparison; qa16RoomHoldRows=0; qa16MatchingReceiptRows=1; propertyEligibilityStatus=404
        security=$security; securityPassed=$security.Count; listenersUnchanged=$true
        dynamicGatewayWrite='NOT RUN'; rabbitMqNotificationE2E='NOT RUN'
    }
    $documents = Join-Path $repo 'docs\qa'
    $localEvidence = Join-Path $root ('qa17-eureka-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
    $evidenceFile = Join-Path $documents 'QA17_EUREKA_DISCOVERY_2026-12-18.json'
    Assert-Check (-not (Test-Path $evidenceFile) -and -not (Test-Path $localEvidence)) 'Evidence already exists'
    New-Item -ItemType Directory -Path $localEvidence | Out-Null
    $json = ($evidence | ConvertTo-Json -Depth 10) + "`n"
    $encoding = [Text.UTF8Encoding]::new($false)
    [IO.File]::WriteAllText((Join-Path $localEvidence 'discovery-summary.json'), $json, $encoding)
    [IO.File]::WriteAllText($evidenceFile, $json, $encoding)
    Write-Host 'QA17 PASS. Registration 5/5, Routing 5/5, Security 3/3.'
    Write-Host "Evidence saved in $localEvidence"
} finally {
    $http.Dispose()
}
