# Finance QA restart and HTTP transport

Use these helpers only with isolated loopback QA services. They do not change application state or retry a business write automatically. Existing database fixtures, credentials and environment-specific launchers stay outside Git.

`recovery-http.cjs` provides:

- `requestJson(url, options)`: finite HTTP deadline, a fresh connection per request, no redirect following, no implicit retry, and network errors carrying method/URL/elapsed time. Diagnostic events exclude headers and request bodies.
- `runCommand(executable, arguments, options)`: asynchronous child execution with an explicit deadline and file-backed output. It rejects launch errors, timeouts and nonzero exits. It does not block Node's event loop while a service restarts.

Call `await runCommand(...)`; do not use `spawnSync` around a long-running restart. On Windows, a launcher can have a zero status alongside an `ETIMEDOUT` error while inherited pipe handles remain open. Ignoring the error and blocking the event loop also leaves cached HTTP connection events unprocessed. A following write can hit an old socket and fail with `ECONNRESET` before reaching the restarted application.

The launcher should call `Wait-FinanceService.ps1` after starting Java, supplying the expected process ID, service jar and its previously recorded SHA-256. It accepts only a loopback listener owned by that process, a matching artifact, and HTTP 200 with health `UP`. Polling and individual requests have finite deadlines. A TCP connection alone is not readiness. Actuator's vendor JSON is decoded as text instead of passing a Windows PowerShell byte array to `ConvertFrom-Json`.

Example launcher integration:

```powershell
& "$toolRoot\Wait-FinanceService.ps1" -Service 'billing-service' `
    -ExpectedProcessId $javaProcess.Id -JarPath $jar `
    -ExpectedJarSha256 $recordedArtifactHash -Port $qaBillingPort `
    -TimeoutSeconds 60 -EvidencePath $readinessLog
```

After readiness, explicitly retry the same idempotent settlement operation and verify its durable ACK and ledger invariants. Never invent a new operation ID, change database status directly, or retry a non-idempotent write just because transport failed.

Affected helper regression:

```powershell
node --test tools/finance/recovery-http.test.cjs
```

The test requires loopback access. A sandbox `EACCES` is an environment restriction; preserve that evidence and run with the authorized loopback permissions rather than weakening assertions.
