<#
.SYNOPSIS
    Runs the k6 benchmarks against the application on this machine and the development PostgreSQL
    (docker-compose.yml), with temporary data that is created through the API and deleted afterwards.

.DESCRIPTION
    For each pool size: starts the packaged application (dev profile) with that pool, waits for it,
    warms it up, then runs every workload: one warm-up run, then -Repeats measured runs of
    -MeasureSeconds each. During each measured run it samples PostgreSQL's wait events every 100 ms;
    before and after it, it reads the connection pool's metrics and pg_stat_database. Then it stops the
    application. At the end it deletes exactly the rows the benchmark created, checks that every other
    row of rooms, seats, amenities and accounts is unchanged, and writes results.md.

    Safety: it refuses to start if temporary rows of an earlier run are left. It never changes demo
    rooms, seats or accounts; the administrator account only creates the temporary room. Passwords
    and tokens are never printed or written: the demo password is read from .env, the temporary
    accounts get a random password, and both reach k6 only through its environment.

    Prerequisites: Docker with the development database running (docker compose up -d --wait), the
    application packaged (.\mvnw.cmd -f backend\pom.xml package -DskipTests), k6 (see README.md), and
    the demo data seeded once (the administrator account must exist).

.EXAMPLE
    .\benchmarks\run-benchmarks.ps1 -K6 C:\tools\k6\k6.exe

.EXAMPLE
    # Pool sizes compared on the workloads that load the database most.
    .\benchmarks\run-benchmarks.ps1 -K6 k6 -PoolSizes 5,10,20,40 -Plan pool
#>
[CmdletBinding()]
param(
    [string]$K6 = 'k6',
    [int[]]$PoolSizes = @(20),
    [ValidateSet('full', 'pool', 'smoke')]
    [string]$Plan = 'full',
    [int]$Repeats = 3,
    [int]$MeasureSeconds = 30,
    [int]$WarmupSeconds = 15,
    [string]$OutDir,
    # Extra arguments for the application, for comparisons, such as --studyroom.booking.lock-timeout=0.
    [string[]]$AppArguments = @(),
    # Names the configuration in file names and in the report, such as lock-timeout-off.
    [string]$Variant = 'default',
    # Deletes the temporary rows an interrupted run left (room TMP-S14-*, accounts tmp-s14-*), then stops.
    [switch]$CleanupLeftovers,
    # Writes results.md again from -OutDir's raw/ and its .json files, without running anything.
    [switch]$ReportOnly
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$k6Dir = Join-Path $PSScriptRoot 'k6'
$backend = Join-Path $repo 'backend'
$jarName = 'target\study-room-reservation-0.1.0-SNAPSHOT.jar'
$baseUrl = 'http://localhost:8080'
$roomCode = 'TMP-S14-BENCH'
$emailPrefix = 'tmp-s14'
$adminEmail = 'admin@example.test'
$sampleIntervalSeconds = 0.1
$coolDownSeconds = 11   # PostgreSQL flushes idle backends' statistics within 10 s
if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot ('results\' + (Get-Date -Format 'yyyy-MM-dd-HHmm')) }
$rawDir = Join-Path $OutDir 'raw'
$workDir = Join-Path $OutDir 'work'      # logs and the fixture: git-ignored
New-Item -ItemType Directory -Force $rawDir, $workDir | Out-Null

# What runs, at which concurrency. 'pool' is for comparing pool sizes; 'smoke' checks the scripts.
$plans = @{
    full  = @(
        @{ Workload = 'single-seat'; Vus = @(20, 50, 100) },
        @{ Workload = 'independent-seats'; Vus = @(10, 50, 100) },
        @{ Workload = 'booking-cancellation'; Vus = @(50) },
        @{ Workload = 'availability'; Vus = @(50) },
        @{ Workload = 'moderate-traffic'; Vus = @(30) })
    pool  = @(
        @{ Workload = 'independent-seats'; Vus = @(100) },
        @{ Workload = 'single-seat'; Vus = @(100) },
        @{ Workload = 'booking-cancellation'; Vus = @(50) })
    smoke = @(
        @{ Workload = 'single-seat'; Vus = @(5) },
        @{ Workload = 'independent-seats'; Vus = @(5) },
        @{ Workload = 'booking-cancellation'; Vus = @(5) },
        @{ Workload = 'availability'; Vus = @(5) },
        @{ Workload = 'moderate-traffic'; Vus = @(5) })
}

Add-Type -AssemblyName System.Net.Http
$http = New-Object System.Net.Http.HttpClient
$http.Timeout = [TimeSpan]::FromSeconds(30)

# ---- Configuration from .env, never printed ----

$envFile = Join-Path $repo '.env'
if (-not (Test-Path $envFile)) { throw '.env is missing (see .env.example)' }
$envLines = Get-Content $envFile
function EnvValue([string]$Name) {
    $line = $envLines | Where-Object { $_ -like "$Name=*" } | Select-Object -First 1
    if (-not $line) { throw "$Name is missing from .env" }
    return $line.Substring($Name.Length + 1)
}
$pgUser = EnvValue 'POSTGRES_USER'
$pgDb = EnvValue 'POSTGRES_DB'
$adminPassword = EnvValue 'STUDYROOM_DEMO_PASSWORD'
$randomBytes = New-Object byte[] 18
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($randomBytes)
$benchPassword = 'Bench-' + [Convert]::ToBase64String($randomBytes)

# ---- Helpers ----

$utf8 = New-Object System.Text.UTF8Encoding $false
# UTF-8 without a BOM, with LF line endings like the rest of the repository (ConvertTo-Json writes CRLF).
function Write-Utf8([string]$Path, $Lines) {
    $text = ((@($Lines) -join "`n") -replace "`r`n", "`n").TrimEnd("`n") + "`n"
    [System.IO.File]::WriteAllText($Path, $text, $utf8)
}

function Sql([string]$Query, [switch]$ReadWrite) {
    $script = if ($ReadWrite) { $Query } else { "SET default_transaction_read_only = on;`n$Query" }
    $output = $script | docker exec -i studyroom-postgres psql -X -q -At -v ON_ERROR_STOP=1 -U $pgUser -d $pgDb -f -
    if ($LASTEXITCODE -ne 0) { throw "psql failed with exit code $LASTEXITCODE" }
    return $output
}

function Call([string]$Method, [string]$Path, [string]$Token, [string]$Json) {
    $request = New-Object System.Net.Http.HttpRequestMessage ([System.Net.Http.HttpMethod]::new($Method)), "$baseUrl$Path"
    if ($Token) { $request.Headers.Authorization = New-Object System.Net.Http.Headers.AuthenticationHeaderValue 'Bearer', $Token }
    if ($Json) { $request.Content = New-Object System.Net.Http.StringContent $Json, ([System.Text.Encoding]::UTF8), 'application/json' }
    try {
        $response = $http.SendAsync($request).GetAwaiter().GetResult()
    } catch {
        return [pscustomobject]@{ Status = 0; Body = $null }
    }
    $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
    $parsed = $null
    if ($body) { try { $parsed = $body | ConvertFrom-Json } catch { $parsed = $null } }
    return [pscustomobject]@{ Status = [int]$response.StatusCode; Body = $parsed }
}

# Rooms, seats, amenities and accounts other than the benchmark's own, as one hash: unchanged throughout.
$fingerprintSql = @"
SELECT md5(string_agg(t, '|' ORDER BY t)) FROM (
    SELECT 'r' || r::text AS t FROM room r WHERE r.code NOT LIKE 'TMP-S14-%'
    UNION ALL SELECT 's' || s::text FROM seat s JOIN room r ON r.id = s.room_id WHERE r.code NOT LIKE 'TMP-S14-%'
    UNION ALL SELECT 'a' || a::text FROM room_amenity a JOIN room r ON r.id = a.room_id WHERE r.code NOT LIKE 'TMP-S14-%'
    UNION ALL SELECT 'u' || u::text FROM app_user u WHERE u.email NOT LIKE 'tmp-s14-%@example.test') x;
"@

function Metric([string]$Name, [string]$Statistic, [string]$Token) {
    $reply = Call 'GET' "/actuator/metrics/$Name" $Token $null
    if ($reply.Status -eq 404) { return 0.0 }   # a meter that hasn't been used yet
    if ($reply.Status -ne 200) { throw "GET /actuator/metrics/$Name answered $($reply.Status)" }
    $measurement = $reply.Body.measurements | Where-Object { $_.statistic -eq $Statistic } | Select-Object -First 1
    if ($measurement) { return [double]$measurement.value } else { return 0.0 }
}

function Snapshot([string]$Token) {
    $pg = (Sql "SELECT xact_commit || ',' || xact_rollback || ',' || deadlocks || ',' || tup_inserted || ',' || tup_updated FROM pg_stat_database WHERE datname = current_database();").Split(',')
    return [ordered]@{
        acquireCount      = Metric 'hikaricp.connections.acquire' 'COUNT' $Token
        acquireSeconds    = Metric 'hikaricp.connections.acquire' 'TOTAL_TIME' $Token
        usageCount        = Metric 'hikaricp.connections.usage' 'COUNT' $Token
        usageSeconds      = Metric 'hikaricp.connections.usage' 'TOTAL_TIME' $Token
        poolTimeouts      = Metric 'hikaricp.connections.timeout' 'COUNT' $Token
        transientFailures = Metric 'studyroom.transient.failures' 'COUNT' $Token
        commits           = [double]$pg[0]
        rollbacks         = [double]$pg[1]
        deadlocks         = [double]$pg[2]
        inserted          = [double]$pg[3]
        updated           = [double]$pg[4]
    }
}

function Difference($Before, $After) {
    $calls = $After.acquireCount - $Before.acquireCount
    $uses = $After.usageCount - $Before.usageCount
    return [ordered]@{
        connectionAcquisitions   = $calls
        meanAcquireWaitMs        = $(if ($calls -gt 0) { 1000 * ($After.acquireSeconds - $Before.acquireSeconds) / $calls } else { 0 })
        meanConnectionHoldMs     = $(if ($uses -gt 0) { 1000 * ($After.usageSeconds - $Before.usageSeconds) / $uses } else { 0 })
        poolTimeouts             = $After.poolTimeouts - $Before.poolTimeouts
        transientFailures        = $After.transientFailures - $Before.transientFailures
        postgresCommits          = $After.commits - $Before.commits
        postgresRollbacks        = $After.rollbacks - $Before.rollbacks
        postgresDeadlocks        = $After.deadlocks - $Before.deadlocks
        postgresRowsInserted     = $After.inserted - $Before.inserted
        postgresRowsUpdated      = $After.updated - $Before.updated
    }
}

# Samples pg_stat_activity for the application's connections: how many are idle, waiting for the
# application inside a transaction, running, or waiting, and on what.
function Start-Sampler([string]$Output, [int]$Seconds) {
    $ticks = [int][math]::Ceiling($Seconds / $sampleIntervalSeconds)
    $sqlFile = "$Output.sql"
    $sampler = @'
SET default_transaction_read_only = on;
SELECT to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"') || ',' || coalesce(state, '-') || ',' || coalesce(wait_event_type, 'CPU') || ',' || coalesce(wait_event, '-') || ',' || count(*)
FROM pg_stat_activity
WHERE backend_type = 'client backend' AND application_name = 'study-room-reservation'
GROUP BY state, wait_event_type, wait_event
\watch i=INTERVAL c=TICKS
'@
    $sampler.Replace('INTERVAL', [string]$sampleIntervalSeconds).Replace('TICKS', [string]$ticks) |
        Set-Content -Path $sqlFile -Encoding ascii
    return Start-Process docker -ArgumentList 'exec', '-i', 'studyroom-postgres', 'psql', '-X', '-q', '-At', '-U', $pgUser, '-d', $pgDb, '-f', '-' `
        -RedirectStandardInput $sqlFile -RedirectStandardOutput $Output -RedirectStandardError "$Output.err" -NoNewWindow -PassThru
}

# The average number of the application's connections in each state over the measured window.
function Summarize-Samples([string]$Samples, [string]$From, [int]$Seconds) {
    $start = [DateTime]::Parse($From).ToUniversalTime()
    $end = $start.AddSeconds($Seconds)
    $ticks = @{}
    $totals = @{}
    foreach ($line in (Get-Content $Samples)) {
        $fields = $line.Split(',')
        if ($fields.Count -ne 5) { continue }
        $at = [DateTime]::Parse($fields[0]).ToUniversalTime()
        if ($at -lt $start -or $at -gt $end) { continue }
        $ticks[$fields[0]] = $true
        $key = if ($fields[1] -eq 'active') { "active: $($fields[2]) $($fields[3])" } else { $fields[1] }
        $totals[$key] = [double]$(if ($totals.ContainsKey($key)) { $totals[$key] } else { 0 }) + [double]$fields[4]
    }
    $count = $ticks.Count
    $result = [ordered]@{ samples = $count }
    foreach ($key in ($totals.Keys | Sort-Object)) {
        $result[$key] = $(if ($count -gt 0) { [math]::Round($totals[$key] / $count, 3) } else { 0 })
    }
    return $result
}

function Invoke-K6([string]$Script, [hashtable]$Variables, [string]$Name) {
    foreach ($key in $Variables.Keys) { Set-Item -Path "Env:$key" -Value ([string]$Variables[$key]) }
    try {
        $process = Start-Process $K6 -ArgumentList 'run', '--quiet', '--no-color', $Script -WorkingDirectory $k6Dir `
            -RedirectStandardOutput (Join-Path $workDir "$Name.out.txt") -RedirectStandardError (Join-Path $workDir "$Name.err.txt") `
            -NoNewWindow -PassThru -Wait
        if ($process.ExitCode -ne 0) { throw "k6 $Script failed with exit code $($process.ExitCode); see $workDir\$Name.err.txt" }
        return (Get-Content (Join-Path $workDir "$Name.out.txt")) -join "`n"
    } finally {
        foreach ($key in $Variables.Keys) { Remove-Item -Path "Env:$key" -ErrorAction SilentlyContinue }
    }
}

function Start-App([int]$Pool) {
    if (Get-NetTCPConnection -LocalPort 8080 -State Listen -ErrorAction SilentlyContinue) { throw 'Port 8080 is already in use' }
    $arguments = @('-jar', $jarName, '--spring.profiles.active=dev', "--spring.datasource.hikari.maximum-pool-size=$Pool",
        '--management.endpoints.web.exposure.include=health,metrics') + $AppArguments
    $process = Start-Process java -ArgumentList $arguments -WorkingDirectory $backend `
        -RedirectStandardOutput (Join-Path $workDir "app-pool$Pool.log") -RedirectStandardError (Join-Path $workDir "app-pool$Pool.err.log") `
        -NoNewWindow -PassThru
    $deadline = (Get-Date).AddSeconds(120)
    while ((Get-Date) -lt $deadline) {
        if ($process.HasExited) { throw "The application exited during startup; see $workDir\app-pool$Pool.log" }
        if ((Call 'GET' '/actuator/health' $null $null).Status -eq 200) { return $process }
        Start-Sleep -Milliseconds 500
    }
    throw 'The application did not become healthy within 120 seconds'
}

function Stop-App($Process) {
    if ($Process -and -not $Process.HasExited) { Stop-Process -Id $Process.Id -Force; $Process.WaitForExit() }
}

function Median([double[]]$Values) {
    $sorted = $Values | Sort-Object
    $n = $sorted.Count
    if ($n -eq 0) { return 0 }
    if ($n % 2 -eq 1) { return $sorted[[int](($n - 1) / 2)] }
    return ($sorted[$n / 2 - 1] + $sorted[$n / 2]) / 2
}

# ---- results.md, from the files in -OutDir ----

function Write-Report {
    $environment = Get-Content (Join-Path $OutDir 'environment.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $afterRuns = Get-Content (Join-Path $OutDir 'after.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $results = @(Get-ChildItem $rawDir -Filter '*.json' | Sort-Object Name | ForEach-Object { Get-Content $_.FullName -Raw -Encoding UTF8 | ConvertFrom-Json })
    $reservationsAfter = $afterRuns.reservationsAfter
    $deadlocksTotal = $afterRuns.databaseDeadlocksSinceStatisticsReset

    $md = New-Object System.Collections.Generic.List[string]
    $md.Add("# Benchmark results: $(Split-Path -Leaf $OutDir)")
    $md.Add('')
    $md.Add('Measured by `benchmarks/run-benchmarks.ps1` (see `benchmarks/README.md` for the method). Medians of ' +
        "$($environment.repeats) runs of $($environment.measureSeconds) s each, the range in brackets; each configuration was warmed up first. " +
        'One laptop, with k6, the application and PostgreSQL competing for it: these numbers compare configurations ' +
        'on this machine and say nothing about production capacity.')
    $md.Add('')
    $md.Add('## Environment')
    $md.Add('')
    foreach ($property in $environment.PSObject.Properties) {
        $value = if ("$($property.Value)" -eq '') { 'none' } else { "$($property.Value)" }
        $md.Add("- **$($property.Name)**: $value")
    }
    $md.Add('')
    $md.Add('## Results')
    $md.Add('')
    $md.Add('| Variant | Pool | Workload | VUs | Requests | Throughput (req/s) | ok | 409 | 503 | 500 | Network errors | avg ms | p50 ms | p95 ms | p99 ms | Mean wait for a connection (ms) | Mean connection hold (ms) | Pool timeouts | Transient failures |')
    $md.Add('|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|')
    $groups = $results | Group-Object { "$($_.variant)|$($_.poolSize)|$($_.workload)|$($_.vus)" }
    foreach ($group in $groups) {
        $runs = $group.Group
        $first = $runs[0]
        function Cell([scriptblock]$Pick, [string]$Format) {
            $values = [double[]]@($runs | ForEach-Object $Pick)
            $median = Median $values
            $low = ($values | Measure-Object -Minimum).Minimum
            $high = ($values | Measure-Object -Maximum).Maximum
            if ($low -eq $high) { return ($median.ToString($Format)) }
            return "$($median.ToString($Format)) [$($low.ToString($Format))-$($high.ToString($Format))]"
        }
        $md.Add("| $($first.variant) | $($first.poolSize) | $($first.workload) | $($first.vus) | " +
            (Cell { $_.requests } '0') + ' | ' + (Cell { $_.throughputPerSecond } '0.0') + ' | ' +
            (Cell { $_.outcomes.ok } '0') + ' | ' + (Cell { $_.outcomes.conflict } '0') + ' | ' +
            (Cell { $_.outcomes.busy + $_.outcomes.unavailable } '0') + ' | ' + (Cell { $_.outcomes.server_error } '0') + ' | ' +
            (Cell { $_.outcomes.network_error } '0') + ' | ' + (Cell { $_.latencyMs.avg } '0.0') + ' | ' +
            (Cell { $_.latencyMs.p50 } '0.0') + ' | ' + (Cell { $_.latencyMs.p95 } '0.0') + ' | ' + (Cell { $_.latencyMs.p99 } '0.0') + ' | ' +
            (Cell { $_.server.meanAcquireWaitMs } '0.00') + ' | ' + (Cell { $_.server.meanConnectionHoldMs } '0.00') + ' | ' +
            (Cell { $_.server.poolTimeouts } '0') + ' | ' + (Cell { $_.server.transientFailures } '0') + ' |')
    }
    $md.Add('')
    $md.Add('Throughput counts every measured request, 409s included; the endpoint tables in `raw/` split them. ' +
        '"503" is SERVER_BUSY (no free connection) plus TEMPORARILY_UNAVAILABLE; "500" any other server error. ' +
        'Latency is k6''s http_req_duration (sending, waiting, receiving).')
    $md.Add('')
    $md.Add('## Where the database connections spent their time')
    $md.Add('')
    $md.Add('The average number of the application''s connections in each state during the measured runs (median of the runs), sampled from pg_stat_activity every 100 ms. "idle": in the pool, unused. "idle in transaction": in use, waiting for the application between statements. "active: CPU -": running. "active: Lock ...": waiting for a lock. "active: IO WalSync": waiting for the commit to reach the disk.')
    $md.Add('')
    foreach ($group in $groups) {
        $runs = $group.Group
        $first = $runs[0]
        $keys = $runs | ForEach-Object { $_.postgresConnections.PSObject.Properties.Name } | Where-Object { $_ -ne 'samples' } | Sort-Object -Unique
        $cells = foreach ($key in $keys) {
            $value = Median ([double[]]@($runs | ForEach-Object { if ($_.postgresConnections.$key) { $_.postgresConnections.$key } else { 0 } }))
            if ($value -ge 0.005) { "$key $($value.ToString('0.00'))" }
        }
        $md.Add("- **$($first.variant), pool $($first.poolSize), $($first.workload), $($first.vus) VUs**: " + ($cells -join '; '))
    }
    $md.Add('')
    $md.Add("After the runs: every other row of rooms, seats, amenities and accounts unchanged; the reservation table back to $reservationsAfter rows; pg_stat_database reports $deadlocksTotal deadlocks in this database since its statistics were last reset.")
    Write-Utf8 (Join-Path $OutDir 'results.md') $md
    Write-Host "--- results: $(Join-Path $OutDir 'results.md')"
}

if ($ReportOnly) {
    Write-Report
    return
}

# ---- Preflight ----

if ($CleanupLeftovers) {
    $counts = Sql "SELECT (SELECT count(*) FROM room WHERE code LIKE 'TMP-S14-%') || ' rooms, ' || (SELECT count(*) FROM app_user WHERE email LIKE 'tmp-s14-%@example.test') || ' accounts';"
    Write-Host "Temporary rows left: $counts"
    $deleted = Sql -ReadWrite @"
BEGIN;
WITH gone AS (DELETE FROM reservation WHERE seat_id IN (SELECT s.id FROM seat s JOIN room r ON r.id = s.room_id WHERE r.code LIKE 'TMP-S14-%')
              OR user_id IN (SELECT id FROM app_user WHERE email LIKE 'tmp-s14-%@example.test') RETURNING 1)
SELECT 'reservations ' || count(*) FROM gone;
WITH gone AS (DELETE FROM seat WHERE room_id IN (SELECT id FROM room WHERE code LIKE 'TMP-S14-%') RETURNING 1) SELECT 'seats ' || count(*) FROM gone;
WITH gone AS (DELETE FROM room_amenity WHERE room_id IN (SELECT id FROM room WHERE code LIKE 'TMP-S14-%') RETURNING 1) SELECT 'amenities ' || count(*) FROM gone;
WITH gone AS (DELETE FROM room WHERE code LIKE 'TMP-S14-%' RETURNING 1) SELECT 'rooms ' || count(*) FROM gone;
WITH gone AS (DELETE FROM app_user WHERE email LIKE 'tmp-s14-%@example.test' RETURNING 1) SELECT 'accounts ' || count(*) FROM gone;
COMMIT;
"@
    Write-Host "Deleted: $($deleted -join ', ')"
    return
}

Write-Host '--- preflight'
if ((docker inspect -f '{{.State.Health.Status}}' studyroom-postgres) -ne 'healthy') { throw 'The development database (studyroom-postgres) is not healthy' }
if (-not (Test-Path (Join-Path $backend $jarName))) { throw "Package the application first: .\mvnw.cmd -f backend\pom.xml package -DskipTests" }
$k6Version = (& $K6 version) -join ' '
$leftovers = Sql "SELECT (SELECT count(*) FROM room WHERE code LIKE 'TMP-S14-%') + (SELECT count(*) FROM app_user WHERE email LIKE 'tmp-s14-%@example.test');"
if ([int]$leftovers -ne 0) { throw 'Temporary rows of an earlier benchmark are left; delete them first (see README.md)' }
$fingerprintBefore = Sql $fingerprintSql
$reservationsBefore = [int](Sql 'SELECT count(*) FROM reservation;')
$days = foreach ($ahead in 1..5) {
    $tz = [System.TimeZoneInfo]::FindSystemTimeZoneById('Pacific Standard Time')
    $date = [System.TimeZoneInfo]::ConvertTimeFromUtc([DateTime]::UtcNow, $tz).Date.AddDays($ahead)
    $offset = $tz.GetUtcOffset($date.AddHours(12))
    $sign = if ($offset -lt [TimeSpan]::Zero) { '-' } else { '+' }
    [ordered]@{ date = $date.ToString('yyyy-MM-dd'); offset = $sign + $offset.Duration().ToString('hh\:mm') }
}
$benchDays = ConvertTo-Json @($days) -Compress
Write-Host "k6: $k6Version; reservations before: $reservationsBefore; days: $benchDays"

# ---- The environment ----

$cpu = Get-CimInstance Win32_Processor | Select-Object -First 1
$schemes = @{ '381b4222-f694-41f0-9685-ff5bb260df2e' = 'Balanced'; '8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c' = 'High performance';
    'a1841308-3541-4fab-bc81-f71556f20b4a' = 'Power saver' }
$scheme = [regex]::Match(((powercfg /getactivescheme) -join ' '), '[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}').Value
$powerPlan = if ($schemes.ContainsKey($scheme)) { $schemes[$scheme] } else { "scheme $scheme" }
$os = Get-CimInstance Win32_OperatingSystem
$javaVersion = (cmd /c 'java -version 2>&1' | Select-Object -First 2) -join ' / '
$pgSettings = (Sql "SELECT string_agg(name || '=' || setting || coalesce(unit, ''), ', ' ORDER BY name) FROM pg_settings WHERE name IN ('max_connections', 'shared_buffers', 'synchronous_commit', 'wal_sync_method', 'deadlock_timeout', 'lock_timeout', 'work_mem', 'effective_io_concurrency');")
$environment = [ordered]@{
    date               = (Get-Date).ToString('o')
    cpu                = $cpu.Name.Trim()
    cores              = $cpu.NumberOfCores
    logicalProcessors  = $cpu.NumberOfLogicalProcessors
    memoryGB           = [math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory / 1GB, 1)
    os                 = "$([System.Environment]::OSVersion.VersionString), $(if ([System.Environment]::Is64BitOperatingSystem) { '64-bit' } else { '32-bit' })"
    powerPlan          = $powerPlan
    java               = $javaVersion
    docker             = (docker version --format '{{.Server.Version}} ({{.Server.Os}}/{{.Server.Arch}})')
    dockerVm           = (docker info --format '{{.NCPU}} CPUs, {{.MemTotal}} bytes, {{.OperatingSystem}}, kernel {{.KernelVersion}}')
    postgres           = (Sql 'SELECT version();')
    postgresSettings   = $pgSettings
    k6                 = $k6Version
    clientAndServer    = 'k6, the application (one JVM, default flags) and Docker Desktop share this one machine'
    poolSizes          = $PoolSizes
    connectionTimeout  = '5000 ms (application.yml)'
    lockTimeout        = '2s (application.yml)'
    plan               = $Plan
    variant            = $Variant
    appArguments       = ($AppArguments -join ' ')
    repeats            = $Repeats
    measureSeconds     = $MeasureSeconds
    warmupSeconds      = $WarmupSeconds
}
Write-Utf8 (Join-Path $OutDir 'environment.json') ($environment | ConvertTo-Json)

# ---- The runs ----

$fixtureFile = Join-Path $workDir 'fixture.json'
$app = $null
try {
    foreach ($pool in $PoolSizes) {
        Write-Host "--- pool size $pool"
        $app = Start-App $pool
        $adminLogin = Call 'POST' '/api/v1/auth/login' $null (@{ email = $adminEmail; password = $adminPassword } | ConvertTo-Json -Compress)
        if ($adminLogin.Status -ne 200) { throw "The administrator's login answered $($adminLogin.Status)" }
        $adminToken = $adminLogin.Body.accessToken

        if (-not (Test-Path $fixtureFile)) {
            $out = Invoke-K6 'setup-fixture.js' @{ BASE_URL = $baseUrl; FIXTURE_OUT = $fixtureFile; BENCH_DAYS = $benchDays;
                BENCH_PASSWORD = $benchPassword; ADMIN_EMAIL = $adminEmail; ADMIN_PASSWORD = $adminPassword;
                EMAIL_PREFIX = $emailPrefix; ROOM_CODE = $roomCode } 'setup-fixture'
            Write-Host "  $out"
            if ((Sql $fingerprintSql) -ne $fingerprintBefore) { throw 'Rows other than the benchmark''s changed during the setup' }
        }
        $fixture = Get-Content $fixtureFile -Raw -Encoding UTF8 | ConvertFrom-Json
        $common = @{ BASE_URL = $baseUrl; FIXTURE = $fixtureFile; BENCH_DAYS = $benchDays; BENCH_PASSWORD = $benchPassword; POOL_SIZE = $pool;
            VARIANT = $Variant }

        # The JVM's first warm-up, on the busiest path, before anything is measured.
        Invoke-K6 'independent-seats.js' ($common + @{ VUS = 20; DURATION_SECONDS = 20; LABEL = 'jvm-warmup' }) "$Variant-pool$pool-jvm-warmup" | Out-Null

        foreach ($entry in $plans[$Plan]) {
            foreach ($vus in $entry.Vus) {
                $script = "$($entry.Workload).js"
                $config = "$Variant-pool$pool-$($entry.Workload)-$($vus)vus"
                Invoke-K6 $script ($common + @{ VUS = $vus; DURATION_SECONDS = $WarmupSeconds; LABEL = 'warmup' }) "$config-warmup" | Out-Null
                Start-Sleep -Seconds $coolDownSeconds
                for ($repeat = 1; $repeat -le $Repeats; $repeat++) {
                    $name = "$config-run$repeat"
                    $resultFile = Join-Path $rawDir "$name.json"
                    $before = Snapshot $adminToken
                    $samples = Join-Path $workDir "$name.samples.csv"
                    $sampler = Start-Sampler $samples ($MeasureSeconds + 30)
                    $line = Invoke-K6 $script ($common + @{ VUS = $vus; DURATION_SECONDS = $MeasureSeconds; LABEL = "run $repeat";
                        RESULT_FILE = $resultFile }) $name
                    Stop-Process -Id $sampler.Id -Force -ErrorAction SilentlyContinue
                    Start-Sleep -Seconds $coolDownSeconds
                    $after = Snapshot $adminToken
                    $result = Get-Content $resultFile -Raw -Encoding UTF8 | ConvertFrom-Json
                    $result | Add-Member -NotePropertyName repeat -NotePropertyValue $repeat
                    $result | Add-Member -NotePropertyName server -NotePropertyValue (Difference $before $after)
                    $result | Add-Member -NotePropertyName postgresConnections -NotePropertyValue (Summarize-Samples $samples $result.measuredFrom $MeasureSeconds)
                    Write-Utf8 $resultFile ($result | ConvertTo-Json -Depth 8)
                    $left = [int](Sql "SELECT count(*) FROM reservation r JOIN app_user u ON u.id = r.user_id WHERE u.email LIKE 'tmp-s14-bench-%' AND r.status IN ('CONFIRMED', 'CHECKED_IN');")
                    if ($left -ne 0) { throw "$name left $left reservations of benchmark students active" }
                    Write-Host "  $line"
                }
            }
        }
        Stop-App $app
        $app = $null
    }
} finally {
    Stop-App $app
    # ---- Cleanup: exactly what the benchmark created ----
    if (Test-Path $fixtureFile) {
        $fixture = Get-Content $fixtureFile -Raw -Encoding UTF8 | ConvertFrom-Json
        $emails = @($fixture.students) + @($fixture.holders)
        foreach ($email in $emails) {
            if ($email -notmatch '^tmp-s14-(bench-\d{3}|hold-\d{2})@example\.test$') { throw "Unexpected email in the fixture: $email" }
        }
        $emailList = ($emails | ForEach-Object { "'$_'" }) -join ', '
        $room = [long]$fixture.room
        $expected = Sql "SELECT (SELECT count(*) FROM room WHERE id = $room AND code = '$roomCode') || ',' || (SELECT count(*) FROM seat WHERE room_id = $room) || ',' || (SELECT count(*) FROM app_user WHERE email IN ($emailList));"
        Write-Host "--- cleanup: room, seats, accounts found: $expected"
        if ($expected -ne "1,$($fixture.seats.Count),$($emails.Count)") { throw "Not deleting anything: the temporary rows aren't exactly the fixture's ($expected)" }
        # One transaction, in foreign-key order: the reservations, then the seats, the room, the accounts.
        $deleted = Sql -ReadWrite @"
BEGIN;
WITH gone AS (DELETE FROM reservation WHERE seat_id IN (SELECT id FROM seat WHERE room_id = $room)
              OR user_id IN (SELECT id FROM app_user WHERE email IN ($emailList)) RETURNING 1)
SELECT 'reservations ' || count(*) FROM gone;
WITH gone AS (DELETE FROM seat WHERE room_id = $room RETURNING 1) SELECT 'seats ' || count(*) FROM gone;
WITH gone AS (DELETE FROM room_amenity WHERE room_id = $room RETURNING 1) SELECT 'amenities ' || count(*) FROM gone;
WITH gone AS (DELETE FROM room WHERE id = $room AND code = '$roomCode' RETURNING 1) SELECT 'rooms ' || count(*) FROM gone;
WITH gone AS (DELETE FROM app_user WHERE email IN ($emailList) RETURNING 1) SELECT 'accounts ' || count(*) FROM gone;
COMMIT;
"@
        Write-Host "  deleted: $($deleted -join ', ')"
    }
    Remove-Variable adminPassword, benchPassword -ErrorAction SilentlyContinue
}

$fingerprintAfter = Sql $fingerprintSql
$reservationsAfter = [int](Sql 'SELECT count(*) FROM reservation;')
$deadlocksTotal = Sql 'SELECT deadlocks FROM pg_stat_database WHERE datname = current_database();'
$afterRuns = [ordered]@{ otherRowsUnchanged = ($fingerprintAfter -eq $fingerprintBefore); reservationsBefore = $reservationsBefore;
    reservationsAfter = $reservationsAfter; databaseDeadlocksSinceStatisticsReset = $deadlocksTotal }
Write-Utf8 (Join-Path $OutDir 'after.json') ($afterRuns | ConvertTo-Json)
Write-Host "--- after: other rows unchanged: $($afterRuns.otherRowsUnchanged); reservations: $reservationsAfter (before: $reservationsBefore); database deadlocks since its statistics were reset: $deadlocksTotal"
if ($fingerprintAfter -ne $fingerprintBefore) { throw 'Rows other than the benchmark''s changed' }
if ($reservationsAfter -ne $reservationsBefore) { throw 'The reservation table is not back to its earlier count' }
Write-Report
