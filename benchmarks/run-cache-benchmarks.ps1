<#
.SYNOPSIS
    Benchmarks the Redis availability cache (Step 17): caching off against caching on, on equivalent
    workloads, on this machine, against the development PostgreSQL and Redis of docker-compose.yml,
    with temporary data created through the API and deleted afterwards.

.DESCRIPTION
    Two instances of the packaged application run side by side, identical but for one setting:
    caching off on port 8080, caching on on port 8081 (both: the dev profile, a pool of 20, the
    lifecycle job off, a fixed 256 MB heap, the metrics endpoint exposed to administrators). Only
    one is under load at a time, and their measured runs alternate (ABBA), so whatever drifts on this
    machine during the session falls on both.

    Experiments (-Only picks some):
      hot          A. Everyone asks the same question (1, 10, 50, 100 VUs). Caching on starts warm.
      diverse      B. About 5,000 different questions (10, 50 VUs). Caching on starts cold.
      passes       Cold and warm passes over a fixed list of 440 questions, each asked once per pass.
      mixed        C. Reads, bookings and cancellations, with read-your-writes checks (50 VUs).
      contention   D. One seat, everyone booking it (50 VUs).
      independent  E. A seat each, booked and cancelled (50 VUs).
      overhead     The after-commit invalidation's cost: bookings (and the mixed load) with caching
                   off, and on with Redis normal, slowed by -RedisLatencyMs (netem), stopped, paused.
      outage       G. A constant load through a Redis outage: stopped and started, paused and resumed.
      multi        F. Two instances sharing PostgreSQL and Redis, caching on and caching off.

    Around every measured run it records: k6's outcomes and latencies; the application's metrics (the
    connection pool, availability queries that reached PostgreSQL, cache lookups and invalidations,
    the after-commit phase, Redis commands, errors); pg_stat_database; Redis INFO; the CPU time of the
    PostgreSQL and Redis containers (their cgroups), of the JVM and of k6; and, during the run,
    pg_stat_activity every 100 ms and the pool's active and pending connections every 500 ms. Tokens
    are issued by the runner before measuring and reach k6 only through its environment, so no login
    falls into a run.

    Safety: nothing but the temporary rows (room TMP-S17-BENCH, accounts tmp-s17-*) is ever written,
    and every other row of rooms, seats, amenities and accounts is checked unchanged at the end. Demo
    rooms are read, never changed. The Redis keys it touches are the cache's own
    (studyroom:availability:*). Passwords and tokens are never printed or written. Redis is left
    running and healthy, without injected latency.

    Prerequisites: Docker with the development database and Redis (docker compose up -d --wait, then
    docker compose up -d --wait redis), STUDYROOM_REDIS_PASSWORD in .env, the application packaged,
    k6, the demo data seeded once (the administrator account must exist), ports 8080 to 8083 free.

.EXAMPLE
    .\benchmarks\run-cache-benchmarks.ps1 -K6 C:\tools\k6\k6.exe

.EXAMPLE
    # A quick check of every experiment: 5 VUs, 5-second runs, one round.
    .\benchmarks\run-cache-benchmarks.ps1 -K6 k6 -Plan smoke

.EXAMPLE
    # Two builds compared back to back: -Jar names another jar, relative to backend\ (no spaces).
    .\benchmarks\run-cache-benchmarks.ps1 -K6 k6 -Only overhead -Jar target\before.jar -OutDir benchmarks\results\before
#>
[CmdletBinding()]
param(
    [string]$K6 = 'k6',
    [ValidateSet('full', 'smoke')]
    [string]$Plan = 'full',
    [string[]]$Only = @(),
    [int]$Repeats = 3,
    [int]$MeasureSeconds = 30,
    [int]$WarmupSeconds = 15,
    [int]$OutageSeconds = 100,
    [int]$RedisLatencyMs = 20,
    [string]$OutDir,
    [string]$Jar = 'target\study-room-reservation-0.1.0-SNAPSHOT.jar',
    [switch]$CleanupLeftovers,
    [switch]$ReportOnly
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$k6Dir = Join-Path $PSScriptRoot 'k6'
$backend = Join-Path $repo 'backend'
$jarName = $Jar   # relative to backend\, without spaces (Start-Process doesn't quote arguments)
$roomCode = 'TMP-S17-BENCH'
$emailPrefix = 'tmp-s17'
$adminEmail = 'admin@example.test'
$netemImage = 'studyroom-bench-netem'
$jvmOptions = @('-Xms256m', '-Xmx256m')
$sampleIntervalSeconds = 0.1
$coolDownSeconds = 11   # PostgreSQL flushes idle backends' statistics within 10 s
$ttlSeconds = 15        # studyroom.cache.availability-ttl, application.yml
if ($Plan -eq 'smoke') {
    $Repeats = 1; $MeasureSeconds = 5; $WarmupSeconds = 3; $OutageSeconds = 30
}
if (-not $OutDir) { $OutDir = Join-Path $PSScriptRoot ('results\' + (Get-Date -Format 'yyyy-MM-dd-HHmm') + '-cache') }
$rawDir = Join-Path $OutDir 'raw'
$workDir = Join-Path $OutDir 'work'      # logs, the fixture, k6's output, the samples: git-ignored
New-Item -ItemType Directory -Force $rawDir, $workDir | Out-Null

$instances = @{
    off  = [ordered]@{ Name = 'off'; Port = 8080; Cache = $false; AppName = 'studyroom-bench-off' }
    on   = [ordered]@{ Name = 'on'; Port = 8081; Cache = $true; AppName = 'studyroom-bench-on' }
    onB  = [ordered]@{ Name = 'on-b'; Port = 8082; Cache = $true; AppName = 'studyroom-bench-on-b' }
    offB = [ordered]@{ Name = 'off-b'; Port = 8083; Cache = $false; AppName = 'studyroom-bench-off-b' }
}
foreach ($instance in $instances.Values) { $instance.Base = "http://localhost:$($instance.Port)" }

$comparisons = [ordered]@{
    hot         = @{ Script = 'availability-hot.js'; Vus = @(1, 10, 50, 100); Cache = 'warm' }
    diverse     = @{ Script = 'availability-diverse.js'; Vus = @(10, 50); Cache = 'cold' }
    mixed       = @{ Script = 'mixed-reads-bookings.js'; Vus = @(50); Cache = 'cold' }
    contention  = @{ Script = 'single-seat.js'; Vus = @(50); Cache = 'cold' }
    independent = @{ Script = 'independent-seats.js'; Vus = @(50); Cache = 'cold' }
}
if ($Plan -eq 'smoke') { foreach ($entry in $comparisons.Values) { $entry.Vus = @(5) } }
$allExperiments = @('hot', 'diverse', 'passes', 'mixed', 'contention', 'independent', 'overhead', 'outage', 'multi')
$selected = if ($Only.Count -gt 0) { $Only } else { $allExperiments }
foreach ($name in $selected) { if ($allExperiments -notcontains $name) { throw "Unknown experiment: $name" } }
$vusOf = @{ passes = $(if ($Plan -eq 'smoke') { 5 } else { 10 }); overhead = $(if ($Plan -eq 'smoke') { 5 } else { 50 });
    outage = $(if ($Plan -eq 'smoke') { 5 } else { 20 }); multi = $(if ($Plan -eq 'smoke') { 6 } else { 50 }) }

Add-Type -AssemblyName System.Net.Http
$http = New-Object System.Net.Http.HttpClient
$http.Timeout = [TimeSpan]::FromSeconds(30)
$utf8 = New-Object System.Text.UTF8Encoding $false

# UTF-8 without a BOM, with LF line endings like the rest of the repository (ConvertTo-Json writes CRLF).
function Write-Utf8([string]$Path, $Lines) {
    $text = ((@($Lines) -join "`n") -replace "`r`n", "`n").TrimEnd("`n") + "`n"
    [System.IO.File]::WriteAllText($Path, $text, $utf8)
}

function Median([double[]]$Values) {
    $sorted = @($Values | Sort-Object)
    $n = $sorted.Count
    if ($n -eq 0) { return 0 }
    if ($n % 2 -eq 1) { return $sorted[[int](($n - 1) / 2)] }
    return ($sorted[$n / 2 - 1] + $sorted[$n / 2]) / 2
}

# ---------------------------------------------------------------------------------------------
# results.md, from the files in -OutDir
# ---------------------------------------------------------------------------------------------

function Format-Cell($Runs, [scriptblock]$Pick, [string]$Format) {
    $values = [double[]]@($Runs | ForEach-Object $Pick)
    if ($values.Count -eq 0) { return '-' }
    $median = Median $values
    $low = ($values | Measure-Object -Minimum).Minimum
    $high = ($values | Measure-Object -Maximum).Maximum
    if ($low -eq $high) { return $median.ToString($Format) }
    return "$($median.ToString($Format)) [$($low.ToString($Format))-$($high.ToString($Format))]"
}

function Format-Change([double]$Off, [double]$On, [switch]$HigherIsBetter) {
    if ($Off -eq 0) { return '-' }
    $change = 100 * ($On - $Off) / $Off
    $word = if ($HigherIsBetter) { if ($change -ge 0) { 'more' } else { 'less' } } else { if ($change -le 0) { 'lower' } else { 'higher' } }
    return "$([math]::Abs($change).ToString('0.0')) % $word"
}

function Describe-Action($Action) {
    if ($null -eq $Action.issuedSecond) { return "$($Action.action) at $($Action.second) s" }   # results recorded before the change
    if ($Action.action -like 'Redis healthy*') { return "$($Action.action) at $($Action.issuedSecond) s" }
    $exit = if ($null -ne $Action.exitCode -and $Action.exitCode -ne 0) { " (exit code $($Action.exitCode))" } else { '' }
    $done = if ($null -ne $Action.doneSecond) { ", done at $($Action.doneSecond) s" } else { ', still running at the end' }
    return "$($Action.action): issued at $($Action.issuedSecond) s$done$exit"
}

function Write-Report {
    $environment = Get-Content (Join-Path $OutDir 'environment.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $afterRuns = Get-Content (Join-Path $OutDir 'after.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $results = @(Get-ChildItem $rawDir -Filter '*.json' | Sort-Object Name | ForEach-Object { Get-Content $_.FullName -Raw -Encoding UTF8 | ConvertFrom-Json })
    $md = New-Object System.Collections.Generic.List[string]
    $md.Add("# Cache benchmark results: $(Split-Path -Leaf $OutDir)")
    $md.Add('')
    $md.Add('Measured by `benchmarks/run-cache-benchmarks.ps1` (method: `benchmarks/README.md`; analysis: ' +
        '`docs/performance/redis-benchmark.md`). Each cell is the median of the measured rounds, their range in brackets. ' +
        'One laptop runs k6, the application and Docker Desktop at once: the numbers compare caching off and on ' +
        'on this machine, measured the same way, and say nothing about production capacity.')
    $md.Add('')
    $md.Add('## Environment')
    $md.Add('')
    foreach ($property in $environment.PSObject.Properties) {
        $value = if ("$($property.Value)" -eq '') { 'none' } else { "$($property.Value)" }
        $md.Add("- **$($property.Name)**: $value")
    }

    $comparisonRuns = @($results | Where-Object { $_.experiment -in @('hot', 'diverse', 'mixed', 'contention', 'independent') })
    if ($comparisonRuns.Count -gt 0) {
        $md.Add('')
        $md.Add('## Caching off against caching on')
        $md.Add('')
        $md.Add('"Hit %" is hits among the lookups that reached the cache; "PG queries/req" is availability queries that ' +
            'reached PostgreSQL per measured request; "hold" is how long a request held a database connection, on average; ' +
            '"pending max" the most requests waiting for a connection in any 500 ms sample; CPU in cores (CPU seconds per second).')
        $md.Add('')
        $md.Add('| Experiment | VUs | Cache | Requests | req/s | ok | 409 | 503 | 500 | avg ms | p50 ms | p95 ms | p99 ms | Hit % | PG queries/req | Invalidations | Cache errors | Conn wait ms | Conn hold ms | Pending max | PG CPU | Redis CPU | JVM CPU |')
        $md.Add('|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|')
        foreach ($group in ($comparisonRuns | Group-Object { "$($_.experiment)|$('{0:D4}' -f [int]$_.vus)|$($_.mode)" } | Sort-Object Name)) {
            $runs = $group.Group; $first = $runs[0]
            $md.Add("| $($first.experiment) | $($first.vus) | $($first.mode) | " +
                (Format-Cell $runs { $_.requests } '0') + ' | ' + (Format-Cell $runs { $_.throughputPerSecond } '0.0') + ' | ' +
                (Format-Cell $runs { $_.outcomes.ok } '0') + ' | ' + (Format-Cell $runs { $_.outcomes.conflict } '0') + ' | ' +
                (Format-Cell $runs { $_.outcomes.busy + $_.outcomes.unavailable } '0') + ' | ' + (Format-Cell $runs { $_.outcomes.server_error } '0') + ' | ' +
                (Format-Cell $runs { $_.latencyMs.avg } '0.00') + ' | ' + (Format-Cell $runs { $_.latencyMs.p50 } '0.00') + ' | ' +
                (Format-Cell $runs { $_.latencyMs.p95 } '0.00') + ' | ' + (Format-Cell $runs { $_.latencyMs.p99 } '0.00') + ' | ' +
                $(if ($first.mode -eq 'on') { Format-Cell $runs { 100 * $_.app.hitRate } '0.0' } else { '-' }) + ' | ' +
                (Format-Cell $runs { $_.app.availabilityQueriesPerRequest } '0.000') + ' | ' +
                (Format-Cell $runs { $_.app.invalidationsDone } '0') + ' | ' + (Format-Cell $runs { $_.app.cacheErrors } '0') + ' | ' +
                (Format-Cell $runs { $_.app.meanAcquireWaitMs } '0.00') + ' | ' + (Format-Cell $runs { $_.app.meanConnectionHoldMs } '0.00') + ' | ' +
                (Format-Cell $runs { $_.pool.pendingMax } '0') + ' | ' + (Format-Cell $runs { $_.cpu.postgresCores } '0.00') + ' | ' +
                (Format-Cell $runs { $_.cpu.redisCores } '0.00') + ' | ' + (Format-Cell $runs { $_.cpu.jvmCores } '0.00') + ' |')
        }
        $md.Add('')
        $md.Add('### The change from caching off to caching on, from the medians')
        $md.Add('')
        $md.Add('| Experiment | VUs | req/s off -> on | avg ms off -> on | p50 ms off -> on | p95 ms off -> on | p99 ms off -> on | PG queries/req off -> on |')
        $md.Add('|---|---|---|---|---|---|---|---|')
        foreach ($group in ($comparisonRuns | Group-Object { "$($_.experiment)|$('{0:D4}' -f [int]$_.vus)" } | Sort-Object Name)) {
            $off = @($group.Group | Where-Object { $_.mode -eq 'off' }); $on = @($group.Group | Where-Object { $_.mode -eq 'on' })
            if ($off.Count -eq 0 -or $on.Count -eq 0) { continue }
            function Pair([scriptblock]$Pick, [string]$Format, [switch]$HigherIsBetter) {
                $a = Median ([double[]]@($off | ForEach-Object $Pick)); $b = Median ([double[]]@($on | ForEach-Object $Pick))
                return "$($a.ToString($Format)) -> $($b.ToString($Format)) ($(Format-Change $a $b -HigherIsBetter:$HigherIsBetter))"
            }
            $md.Add("| $($off[0].experiment) | $($off[0].vus) | " + (Pair { $_.throughputPerSecond } '0.0' -HigherIsBetter) + ' | ' +
                (Pair { $_.latencyMs.avg } '0.00') + ' | ' + (Pair { $_.latencyMs.p50 } '0.00') + ' | ' + (Pair { $_.latencyMs.p95 } '0.00') + ' | ' +
                (Pair { $_.latencyMs.p99 } '0.00') + ' | ' + (Pair { $_.app.availabilityQueriesPerRequest } '0.000') + ' |')
        }
        $md.Add('')
        $md.Add('### Per endpoint (medians)')
        $md.Add('')
        $md.Add('| Experiment | VUs | Cache | Endpoint | Requests | ok | 409 | p50 ms | p95 ms | p99 ms |')
        $md.Add('|---|---|---|---|---|---|---|---|---|---|')
        foreach ($group in ($comparisonRuns | Group-Object { "$($_.experiment)|$('{0:D4}' -f [int]$_.vus)|$($_.mode)" } | Sort-Object Name)) {
            $runs = $group.Group; $first = $runs[0]
            foreach ($endpoint in @($first.endpoints.PSObject.Properties.Name)) {
                $md.Add("| $($first.experiment) | $($first.vus) | $($first.mode) | $endpoint | " +
                    (Format-Cell $runs { $_.endpoints.$endpoint.requests } '0') + ' | ' + (Format-Cell $runs { $_.endpoints.$endpoint.outcomes.ok } '0') + ' | ' +
                    (Format-Cell $runs { $_.endpoints.$endpoint.outcomes.conflict } '0') + ' | ' + (Format-Cell $runs { $_.endpoints.$endpoint.latencyMs.p50 } '0.00') + ' | ' +
                    (Format-Cell $runs { $_.endpoints.$endpoint.latencyMs.p95 } '0.00') + ' | ' + (Format-Cell $runs { $_.endpoints.$endpoint.latencyMs.p99 } '0.00') + ' |')
            }
        }
        $md.Add('')
        $md.Add('### Cache, Redis and PostgreSQL detail (caching on; medians)')
        $md.Add('')
        $md.Add('| Experiment | VUs | Hits | Misses | Coalesced | Fallbacks | PG availability queries | PG query mean ms | MGET mean ms (client) | Redis commands | Redis used memory MB | After-commit mean ms | Stale reads | PG commits |')
        $md.Add('|---|---|---|---|---|---|---|---|---|---|---|---|---|---|')
        foreach ($group in ($comparisonRuns | Where-Object { $_.mode -eq 'on' } | Group-Object { "$($_.experiment)|$('{0:D4}' -f [int]$_.vus)" } | Sort-Object Name)) {
            $runs = $group.Group; $first = $runs[0]
            $md.Add("| $($first.experiment) | $($first.vus) | " + (Format-Cell $runs { $_.app.hits } '0') + ' | ' + (Format-Cell $runs { $_.app.misses } '0') + ' | ' +
                (Format-Cell $runs { $_.app.coalesced } '0') + ' | ' + (Format-Cell $runs { $_.app.fallbacks } '0') + ' | ' +
                (Format-Cell $runs { $_.app.availabilityQueries } '0') + ' | ' + (Format-Cell $runs { $_.app.availabilityQueryMeanMs } '0.00') + ' | ' +
                (Format-Cell $runs { $_.app.redisMgetMeanMs } '0.00') + ' | ' + (Format-Cell $runs { $_.redis.commands } '0') + ' | ' +
                (Format-Cell $runs { $_.redis.usedMemoryMB } '0.0') + ' | ' + (Format-Cell $runs { $_.app.afterCommitMeanMs } '0.00') + ' | ' +
                (Format-Cell $runs { $_.consistency.stale } '0') + ' | ' + (Format-Cell $runs { $_.postgres.commits } '0') + ' |')
        }
        $md.Add('')
        $md.Add('PostgreSQL commits per run, caching off, for comparison: ' + ((($comparisonRuns | Where-Object { $_.mode -eq 'off' } |
            Group-Object { "$($_.experiment) $($_.vus) VUs" } | ForEach-Object { "$($_.Name): $((Median ([double[]]@($_.Group | ForEach-Object { $_.postgres.commits }))).ToString('0'))" }) -join '; ')) + '.')
    }

    $passRuns = @($results | Where-Object { $_.experiment -eq 'passes' })
    if ($passRuns.Count -gt 0) {
        $md.Add('')
        $md.Add('## Cold and warm passes')
        $md.Add('')
        $md.Add("Every question of a fixed list ($($passRuns[0].questions) of them) asked exactly once per pass, by $($passRuns[0].vus) VUs. " +
            '"off": caching off (PostgreSQL every time). "cold": caching on, right after the cache was emptied. "warm": caching on, ' +
            'the same questions again within the TTL.')
        $md.Add('')
        $md.Add('| Pass | Rounds | Requests | avg ms | p50 ms | p95 ms | p99 ms | Hits | Misses | PG availability queries |')
        $md.Add('|---|---|---|---|---|---|---|---|---|---|')
        foreach ($group in ($passRuns | Group-Object { $_.pass })) {
            $runs = $group.Group
            $md.Add("| $($group.Name) | $($runs.Count) | " + (Format-Cell $runs { $_.requests } '0') + ' | ' + (Format-Cell $runs { $_.latencyMs.avg } '0.00') + ' | ' +
                (Format-Cell $runs { $_.latencyMs.p50 } '0.00') + ' | ' + (Format-Cell $runs { $_.latencyMs.p95 } '0.00') + ' | ' +
                (Format-Cell $runs { $_.latencyMs.p99 } '0.00') + ' | ' + (Format-Cell $runs { $_.app.hits } '0') + ' | ' +
                (Format-Cell $runs { $_.app.misses } '0') + ' | ' + (Format-Cell $runs { $_.app.availabilityQueries } '0') + ' |')
        }
    }

    $overheadRuns = @($results | Where-Object { $_.experiment -eq 'overhead' })
    if ($overheadRuns.Count -gt 0) {
        $md.Add('')
        $md.Add('## The after-commit invalidation''s cost')
        $md.Add('')
        $md.Add("Caching off, and caching on with Redis normal, slowed by $($environment.redisLatencyMs) ms per packet from Redis (tc netem), " +
            'stopped, and paused (hung). "After-commit" is the time each committing request spent invalidating, its database ' +
            'connection still checked out; "hold" how long requests held connections, all requests counted.')
        $md.Add('')
        $md.Add('| Workload | VUs | Condition | req/s | ok | 409 | 503 | 500 | book p50 ms | book p95 ms | book p99 ms | cancel p50 ms | availability p50 ms | After-commit mean ms | After-commit runs | Conn hold ms | Conn wait ms | Pending max | Invalidations done | Deferred | Cache errors |')
        $md.Add('|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|')
        $order = @{ 'off' = 0; 'on' = 1; 'on-latency' = 2; 'on-stopped' = 3; 'on-paused' = 4 }
        foreach ($group in ($overheadRuns | Group-Object { "$($_.workload)|$('{0:D4}' -f [int]$_.vus)|$($order[$_.condition])|$($_.condition)" } | Sort-Object Name)) {
            $runs = $group.Group; $first = $runs[0]
            $hasAvailability = [bool]$first.endpoints.availability
            $md.Add("| $($first.workload) | $($first.vus) | $($first.condition) | " + (Format-Cell $runs { $_.throughputPerSecond } '0.0') + ' | ' +
                (Format-Cell $runs { $_.outcomes.ok } '0') + ' | ' + (Format-Cell $runs { $_.outcomes.conflict } '0') + ' | ' +
                (Format-Cell $runs { $_.outcomes.busy + $_.outcomes.unavailable } '0') + ' | ' + (Format-Cell $runs { $_.outcomes.server_error } '0') + ' | ' +
                (Format-Cell $runs { $_.endpoints.book.latencyMs.p50 } '0.00') + ' | ' + (Format-Cell $runs { $_.endpoints.book.latencyMs.p95 } '0.00') + ' | ' +
                (Format-Cell $runs { $_.endpoints.book.latencyMs.p99 } '0.00') + ' | ' + (Format-Cell $runs { $_.endpoints.cancel.latencyMs.p50 } '0.00') + ' | ' +
                $(if ($hasAvailability) { Format-Cell $runs { $_.endpoints.availability.latencyMs.p50 } '0.00' } else { '-' }) + ' | ' +
                (Format-Cell $runs { $_.app.afterCommitMeanMs } '0.000') + ' | ' + (Format-Cell $runs { $_.app.afterCommitRuns } '0') + ' | ' +
                (Format-Cell $runs { $_.app.meanConnectionHoldMs } '0.00') + ' | ' + (Format-Cell $runs { $_.app.meanAcquireWaitMs } '0.00') + ' | ' +
                (Format-Cell $runs { $_.pool.pendingMax } '0') + ' | ' + (Format-Cell $runs { $_.app.invalidationsDone } '0') + ' | ' +
                (Format-Cell $runs { $_.app.invalidationsDeferred } '0') + ' | ' + (Format-Cell $runs { $_.app.cacheErrors } '0') + ' |')
        }
    }

    $outageRuns = @($results | Where-Object { $_.experiment -eq 'outage' })
    if ($outageRuns.Count -gt 0) {
        $md.Add('')
        $md.Add('## Redis outage and recovery')
        $md.Add('')
        $md.Add('A constant load (availability reads, and every fifth iteration a booking and its cancellation) through an outage the ' +
            'runner staged. Times are seconds from the start of the run. Each bucket is 5 s of availability requests.')
        foreach ($run in ($outageRuns | Sort-Object { "$($_.condition)|$($_.repeat)" })) {
            $md.Add('')
            $md.Add("### $($run.condition), round $($run.repeat), $($run.vus) VUs, caching $($run.mode)")
            $md.Add('')
            $actions = ($run.timeline.actions | ForEach-Object { Describe-Action $_ }) -join '; '
            $samples = @($run.timeline.samples)
            $fallbackSeconds = @(for ($i = 1; $i -lt $samples.Count; $i++) { if ($samples[$i].fallbacks -gt $samples[$i - 1].fallbacks) { [double]$samples[$i].second } })
            $seen = ''
            if ($fallbackSeconds.Count -gt 0) {
                $last = $fallbackSeconds[-1]
                $resumed = @(for ($i = 1; $i -lt $samples.Count; $i++) { if ([double]$samples[$i].second -gt $last -and $samples[$i].hits -gt $samples[$i - 1].hits) { [double]$samples[$i].second } })
                $seen = " In the 1-second samples, fallbacks (Redis unusable, PostgreSQL answering) from $($fallbackSeconds[0]) s to $last s; " +
                    $(if ($resumed.Count -gt 0) { "hits again from $($resumed[0]) s." } else { 'no hits again before the end.' })
            }
            $md.Add("Actions: $actions.$seen Totals: $($run.requests) requests, ok $($run.outcomes.ok), 409 $($run.outcomes.conflict), " +
                "503 $($run.outcomes.busy + $run.outcomes.unavailable), 500 $($run.outcomes.server_error), network errors $($run.outcomes.network_error); " +
                "cache: hits $($run.app.hits), misses $($run.app.misses), fallbacks $($run.app.fallbacks), errors $($run.app.cacheErrors), " +
                "invalidations done $($run.app.invalidationsDone), deferred $($run.app.invalidationsDeferred), retried $($run.app.invalidationsRetried).")
            $md.Add('')
            $md.Add('| From s | ok | failed | p50 ms | p95 ms | p99 ms | max ms | Fallbacks in bucket | Hits in bucket |')
            $md.Add('|---|---|---|---|---|---|---|---|---|')
            foreach ($bucket in $run.buckets) {
                if (($bucket.ok + $bucket.failed) -eq 0) { continue }
                $from = [double]$bucket.fromSecond
                $inBucket = @($run.timeline.samples | Where-Object { [double]$_.second -ge $from -and [double]$_.second -lt $from + [double]$run.bucketSeconds })
                $fallbacks = if ($inBucket.Count -gt 1) { $inBucket[-1].fallbacks - $inBucket[0].fallbacks } else { 0 }
                $hits = if ($inBucket.Count -gt 1) { $inBucket[-1].hits - $inBucket[0].hits } else { 0 }
                $md.Add("| $from | $($bucket.ok) | $($bucket.failed) | $(([double]$bucket.p50).ToString('0.00')) | $(([double]$bucket.p95).ToString('0.00')) | " +
                    "$(([double]$bucket.p99).ToString('0.00')) | $(([double]$bucket.max).ToString('0.00')) | $fallbacks | $hits |")
            }
        }
    }

    $multiRuns = @($results | Where-Object { $_.experiment -eq 'multi' })
    if ($multiRuns.Count -gt 0) {
        $md.Add('')
        $md.Add('## Two instances sharing PostgreSQL and Redis')
        $md.Add('')
        $md.Add('| Cache | VUs | Rounds | Requests | req/s | ok | 409 | 503 | 500 | p50 ms | p95 ms | p99 ms | Hit % | PG queries/req | Read-your-writes checks | Stale | Hits on instance a / b | Misses on a / b |')
        $md.Add('|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|')
        foreach ($group in ($multiRuns | Group-Object { $_.mode } | Sort-Object Name)) {
            $runs = $group.Group; $first = $runs[0]
            $md.Add("| $($first.mode) | $($first.vus) | $($runs.Count) | " + (Format-Cell $runs { $_.requests } '0') + ' | ' + (Format-Cell $runs { $_.throughputPerSecond } '0.0') + ' | ' +
                (Format-Cell $runs { $_.outcomes.ok } '0') + ' | ' + (Format-Cell $runs { $_.outcomes.conflict } '0') + ' | ' +
                (Format-Cell $runs { $_.outcomes.busy + $_.outcomes.unavailable } '0') + ' | ' + (Format-Cell $runs { $_.outcomes.server_error } '0') + ' | ' +
                (Format-Cell $runs { $_.latencyMs.p50 } '0.00') + ' | ' + (Format-Cell $runs { $_.latencyMs.p95 } '0.00') + ' | ' + (Format-Cell $runs { $_.latencyMs.p99 } '0.00') + ' | ' +
                $(if ($first.mode -eq 'on') { Format-Cell $runs { 100 * $_.app.hitRate } '0.0' } else { '-' }) + ' | ' +
                (Format-Cell $runs { $_.app.availabilityQueriesPerRequest } '0.000') + ' | ' + (Format-Cell $runs { $_.consistency.checks } '0') + ' | ' +
                (Format-Cell $runs { $_.consistency.stale } '0') + ' | ' +
                (Format-Cell $runs { $_.perInstance[0].hits } '0') + ' / ' + (Format-Cell $runs { $_.perInstance[1].hits } '0') + ' | ' +
                (Format-Cell $runs { $_.perInstance[0].misses } '0') + ' / ' + (Format-Cell $runs { $_.perInstance[1].misses } '0') + ' |')
        }
    }

    $md.Add('')
    $md.Add('## After the runs')
    $md.Add('')
    $md.Add("Every other row of rooms, seats, amenities and accounts unchanged: $($afterRuns.otherRowsUnchanged); reservations $($afterRuns.reservationsAfter) " +
        "(before: $($afterRuns.reservationsBefore)); Redis $($afterRuns.redisAfter); read-your-writes checks over all runs: " +
        "$((@($results | ForEach-Object { [double]$_.consistency.checks }) | Measure-Object -Sum).Sum), stale: $((@($results | ForEach-Object { [double]$_.consistency.stale }) | Measure-Object -Sum).Sum).")
    $resolutions = @($results | Where-Object { $null -ne $_.timerResolutionMs } | Group-Object { [double]$_.timerResolutionMs } |
        Sort-Object { [double]$_.Name } | ForEach-Object { "$($_.Name) ms in $($_.Count) run(s)" })
    if ($resolutions.Count -gt 0) {
        $md.Add('')
        $md.Add("Windows timer resolution at the start of each run (set by whichever application asks for the finest): $($resolutions -join ', ').")
    }
    Write-Utf8 (Join-Path $OutDir 'results.md') $md
    Write-Host "--- results: $(Join-Path $OutDir 'results.md')"
}

if ($ReportOnly) {
    Write-Report
    return
}

# ---------------------------------------------------------------------------------------------
# Configuration from .env, never printed
# ---------------------------------------------------------------------------------------------

$envFile = Join-Path $repo '.env'
if (-not (Test-Path $envFile)) { throw '.env is missing (see .env.example)' }
$envLines = Get-Content $envFile
function EnvValue([string]$Name, [string]$Default = $null) {
    $line = $envLines | Where-Object { $_ -like "$Name=*" } | Select-Object -First 1
    if (-not $line) { if ($null -ne $Default) { return $Default }; throw "$Name is missing from .env" }
    return $line.Substring($Name.Length + 1)
}
$pgUser = EnvValue 'POSTGRES_USER'
$pgDb = EnvValue 'POSTGRES_DB'
$pgPort = EnvValue 'POSTGRES_PORT' '5432'
$adminPassword = EnvValue 'STUDYROOM_DEMO_PASSWORD'
if (-not (EnvValue 'STUDYROOM_REDIS_PASSWORD' '')) { throw 'STUDYROOM_REDIS_PASSWORD is not set in .env' }
$randomBytes = New-Object byte[] 18
[System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($randomBytes)
$benchPassword = 'Bench-' + [Convert]::ToBase64String($randomBytes)

# ---------------------------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------------------------

function Sql([string]$Query, [switch]$ReadWrite) {
    $script = if ($ReadWrite) { $Query } else { "SET default_transaction_read_only = on;`n$Query" }
    $output = $script | docker exec -i studyroom-postgres psql -X -q -At -v ON_ERROR_STOP=1 -U $pgUser -d $pgDb -f -
    if ($LASTEXITCODE -ne 0) { throw "psql failed with exit code $LASTEXITCODE" }
    return $output
}

# A native command whose progress goes to stderr: under 'Stop', PowerShell 5.1 would throw on it.
function Native([string]$Command, [string[]]$Arguments, [switch]$AllowFailure) {
    $previous = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $output = (& $Command @Arguments 2>&1 | ForEach-Object { "$_" }) -join ' ' } finally { $ErrorActionPreference = $previous }
    if ($LASTEXITCODE -ne 0 -and -not $AllowFailure) { throw "$Command $($Arguments -join ' ') failed: $output" }
    return $output
}

# A docker command started without waiting for it, run from the repository (docker compose finds the
# project there; Start-Process can't quote a path with spaces). Its output goes to the work folder.
function Start-Docker([string[]]$Arguments, [string]$Name) {
    $process = Start-Process docker -ArgumentList $Arguments -WorkingDirectory $repo -NoNewWindow -PassThru `
        -RedirectStandardOutput (Join-Path $workDir "$Name.docker.out.txt") -RedirectStandardError (Join-Path $workDir "$Name.docker.err.txt")
    $null = $process.Handle   # keeps the handle, so ExitCode is available after the process exits
    return $process
}

# redis-cli inside the container, with the password from the container's own environment.
function RedisCli([string]$Command) {
    $output = docker exec studyroom-redis sh -c ('REDISCLI_AUTH=$REDIS_PASSWORD redis-cli --no-auth-warning ' + $Command)
    if ($LASTEXITCODE -ne 0) { throw "redis-cli failed: $Command" }
    return $output
}

function RedisHealth {
    $previous = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $state = (& docker inspect -f '{{.State.Status}} {{.State.Health.Status}}' studyroom-redis 2>&1 | ForEach-Object { "$_" }) -join ' ' }
    finally { $ErrorActionPreference = $previous }
    return $(if ($LASTEXITCODE -eq 0) { $state.Trim() } else { 'missing' })
}

function Wait-RedisHealthy([int]$Seconds = 60) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    while ((Get-Date) -lt $deadline) { if ((RedisHealth) -eq 'running healthy') { return }; Start-Sleep -Milliseconds 250 }
    throw "Redis did not become healthy within $Seconds s ($(RedisHealth))"
}

function Clear-CacheKeys {
    $null = docker exec studyroom-redis sh -c 'export REDISCLI_AUTH=$REDIS_PASSWORD; redis-cli --no-auth-warning --scan --pattern ''studyroom:availability:*'' | xargs -r redis-cli --no-auth-warning DEL > /dev/null'
    if ($LASTEXITCODE -ne 0) { throw 'Emptying the cache failed' }
}

function Set-RedisLatency([int]$Milliseconds) {
    Native 'docker' @('run', '--rm', '--net', 'container:studyroom-redis', '--cap-add', 'NET_ADMIN', $netemImage,
        'tc', 'qdisc', 'replace', 'dev', 'eth0', 'root', 'netem', 'delay', "$($Milliseconds)ms") | Out-Null
}

function Clear-RedisLatency {
    Native 'docker' @('run', '--rm', '--net', 'container:studyroom-redis', '--cap-add', 'NET_ADMIN', $netemImage,
        'tc', 'qdisc', 'del', 'dev', 'eth0', 'root') -AllowFailure | Out-Null
}

function RedisSnapshot {
    if ((RedisHealth) -notlike 'running*') { return $null }
    try {
        $lines = @(RedisCli 'INFO stats') + @(RedisCli 'INFO commandstats') + @(RedisCli 'INFO memory')
        $dbsize = [long](RedisCli 'DBSIZE')
    } catch { return $null }
    $values = @{}
    foreach ($line in $lines) {
        $line = "$line".Trim()
        if ($line -match '^cmdstat_(\w+):calls=(\d+),usec=(\d+)') { $values["calls_$($Matches[1])"] = [double]$Matches[2]; $values["usec_$($Matches[1])"] = [double]$Matches[3] }
        elseif ($line -match '^(\w+):(\d+)$') { $values[$Matches[1]] = [double]$Matches[2] }
    }
    $pick = { param($key) if ($values.ContainsKey($key)) { $values[$key] } else { 0.0 } }
    return [ordered]@{
        commands = & $pick 'total_commands_processed'; hits = & $pick 'keyspace_hits'; misses = & $pick 'keyspace_misses'
        netIn = & $pick 'total_net_input_bytes'; netOut = & $pick 'total_net_output_bytes'; evicted = & $pick 'evicted_keys'
        expired = & $pick 'expired_keys'; mgetCalls = & $pick 'calls_mget'; mgetUsec = & $pick 'usec_mget'; setCalls = & $pick 'calls_set'
        setUsec = & $pick 'usec_set'; usedMemory = & $pick 'used_memory'; dbsize = $dbsize
    }
}

function ContainerCpuSeconds([string]$Container) {
    # A stopped or paused container can't be asked: no figure then, rather than a failure.
    $previous = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    try { $output = @(& docker exec $Container cat /sys/fs/cgroup/cpu.stat 2>&1 | ForEach-Object { "$_" }) } finally { $ErrorActionPreference = $previous }
    if ($LASTEXITCODE -ne 0) { return $null }
    $line = @($output | Where-Object { "$_" -like 'usage_usec *' })[0]
    return [double]("$line".Split(' ')[1]) / 1e6
}

function Call([string]$Base, [string]$Method, [string]$Path, [string]$Token, [string]$Json) {
    $request = New-Object System.Net.Http.HttpRequestMessage ([System.Net.Http.HttpMethod]::new($Method)), "$Base$Path"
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

$script:adminToken = $null; $script:adminIssued = [DateTime]::MinValue
function AdminToken([string]$Base) {
    if ($script:adminToken -and ((Get-Date) - $script:adminIssued).TotalMinutes -lt 40) { return $script:adminToken }
    $login = Call $Base 'POST' '/api/v1/auth/login' $null (@{ email = $adminEmail; password = $adminPassword } | ConvertTo-Json -Compress)
    if ($login.Status -ne 200) { throw "The administrator's login answered $($login.Status)" }
    $script:adminToken = $login.Body.accessToken; $script:adminIssued = Get-Date
    return $script:adminToken
}

# The fixture students' tokens, in the fixture's order, for k6's environment only: JSON arrays of 20
# in BENCH_TOKENS_0, BENCH_TOKENS_1 and so on, since a Windows environment variable holds at most
# 32,767 characters. Renewed when older than 40 minutes (they live 60).
$script:studentTokens = $null; $script:studentsIssued = [DateTime]::MinValue
function StudentTokenVariables([string]$Base) {
    if ($script:studentTokens -and ((Get-Date) - $script:studentsIssued).TotalMinutes -lt 40) { return $script:studentTokens }
    $tokens = New-Object System.Collections.Generic.List[string]
    foreach ($email in $fixture.students) {
        $login = Call $Base 'POST' '/api/v1/auth/login' $null (@{ email = $email; password = $benchPassword } | ConvertTo-Json -Compress)
        if ($login.Status -ne 200) { throw "The login of $email answered $($login.Status)" }
        $tokens.Add($login.Body.accessToken)
    }
    $variables = @{}
    $parts = [int][math]::Ceiling($tokens.Count / 20)
    for ($part = 0; $part -lt $parts; $part++) {
        $variables["BENCH_TOKENS_$part"] = ConvertTo-Json -InputObject @($tokens.GetRange(20 * $part, [math]::Min(20, $tokens.Count - 20 * $part))) -Compress
    }
    $variables['BENCH_TOKENS_PARTS'] = $parts
    $script:studentTokens = $variables; $script:studentsIssued = Get-Date
    return $script:studentTokens
}

function Metric([string]$Base, [string]$Name, [string]$Statistic, [string[]]$Tags = @()) {
    $query = if ($Tags.Count -gt 0) { '?' + (($Tags | ForEach-Object { 'tag=' + [System.Uri]::EscapeDataString($_) }) -join '&') } else { '' }
    $reply = Call $Base 'GET' "/actuator/metrics/$Name$query" (AdminToken $Base) $null
    if ($reply.Status -eq 404) { return 0.0 }   # a meter, or a tag value, not used yet
    if ($reply.Status -ne 200) { throw "GET $Base/actuator/metrics/$Name answered $($reply.Status)" }
    $measurement = $reply.Body.measurements | Where-Object { $_.statistic -eq $Statistic } | Select-Object -First 1
    if ($measurement) { return [double]$measurement.value } else { return 0.0 }
}

function AppSnapshot($Instance) {
    $b = $Instance.Base
    $availabilityUri = 'uri:/api/v1/rooms/{id}/availability'
    return [ordered]@{
        acquireCount = Metric $b 'hikaricp.connections.acquire' 'COUNT'; acquireSeconds = Metric $b 'hikaricp.connections.acquire' 'TOTAL_TIME'
        usageCount = Metric $b 'hikaricp.connections.usage' 'COUNT'; usageSeconds = Metric $b 'hikaricp.connections.usage' 'TOTAL_TIME'
        poolTimeouts = Metric $b 'hikaricp.connections.timeout' 'COUNT'; transientFailures = Metric $b 'studyroom.transient.failures' 'COUNT'
        queries = Metric $b 'studyroom.availability.queries' 'COUNT'; querySeconds = Metric $b 'studyroom.availability.queries' 'TOTAL_TIME'
        hits = Metric $b 'studyroom.cache.availability.lookups' 'COUNT' @('result:hit')
        misses = Metric $b 'studyroom.cache.availability.lookups' 'COUNT' @('result:miss')
        coalesced = Metric $b 'studyroom.cache.availability.lookups' 'COUNT' @('result:coalesced')
        fallbacks = Metric $b 'studyroom.cache.availability.lookups' 'COUNT' @('result:fallback')
        invalidationsDone = Metric $b 'studyroom.cache.availability.invalidations' 'COUNT' @('outcome:done')
        invalidationsDeferred = Metric $b 'studyroom.cache.availability.invalidations' 'COUNT' @('outcome:deferred')
        invalidationsRetried = Metric $b 'studyroom.cache.availability.invalidations' 'COUNT' @('outcome:retried')
        cacheErrors = Metric $b 'studyroom.cache.errors' 'COUNT'
        afterCommitCount = Metric $b 'studyroom.cache.availability.after-commit' 'COUNT'
        afterCommitSeconds = Metric $b 'studyroom.cache.availability.after-commit' 'TOTAL_TIME'
        mgetCount = Metric $b 'lettuce' 'COUNT' @('db.operation:MGET'); mgetSeconds = Metric $b 'lettuce' 'TOTAL_TIME' @('db.operation:MGET')
        setCount = Metric $b 'lettuce' 'COUNT' @('db.operation:SET'); setSeconds = Metric $b 'lettuce' 'TOTAL_TIME' @('db.operation:SET')
        httpAvailabilityCount = Metric $b 'http.server.requests' 'COUNT' @($availabilityUri)
        httpAvailabilitySeconds = Metric $b 'http.server.requests' 'TOTAL_TIME' @($availabilityUri)
        gcPauses = Metric $b 'jvm.gc.pause' 'COUNT'; gcPauseSeconds = Metric $b 'jvm.gc.pause' 'TOTAL_TIME'
    }
}

function PgSnapshot {
    $pg = (Sql "SELECT xact_commit || ',' || xact_rollback || ',' || deadlocks || ',' || tup_returned || ',' || tup_fetched || ',' || tup_inserted || ',' || tup_updated || ',' || tup_deleted FROM pg_stat_database WHERE datname = current_database();").Split(',')
    return [ordered]@{ commits = [double]$pg[0]; rollbacks = [double]$pg[1]; deadlocks = [double]$pg[2]; returned = [double]$pg[3]
        fetched = [double]$pg[4]; inserted = [double]$pg[5]; updated = [double]$pg[6]; deleted = [double]$pg[7] }
}

function Subtract($After, $Before) {
    $result = [ordered]@{}
    foreach ($key in $After.Keys) { $result[$key] = $After[$key] - $(if ($Before -and $Before.Contains($key)) { $Before[$key] } else { 0 }) }
    return $result
}

function Sum-Deltas($Deltas) {
    $total = [ordered]@{}
    foreach ($delta in $Deltas) { foreach ($key in $delta.Keys) { $total[$key] = $(if ($total.Contains($key)) { $total[$key] } else { 0 }) + $delta[$key] } }
    return $total
}

function Describe-App($Delta, [double]$Requests) {
    $lookups = $Delta.hits + $Delta.misses + $Delta.coalesced
    return [ordered]@{
        connectionAcquisitions = $Delta.acquireCount
        meanAcquireWaitMs = $(if ($Delta.acquireCount -gt 0) { 1000 * $Delta.acquireSeconds / $Delta.acquireCount } else { 0 })
        meanConnectionHoldMs = $(if ($Delta.usageCount -gt 0) { 1000 * $Delta.usageSeconds / $Delta.usageCount } else { 0 })
        poolTimeouts = $Delta.poolTimeouts; transientFailures = $Delta.transientFailures
        availabilityQueries = $Delta.queries
        availabilityQueryMeanMs = $(if ($Delta.queries -gt 0) { 1000 * $Delta.querySeconds / $Delta.queries } else { 0 })
        availabilityQueriesPerRequest = $(if ($Requests -gt 0) { $Delta.queries / $Requests } else { 0 })
        hits = $Delta.hits; misses = $Delta.misses; coalesced = $Delta.coalesced; fallbacks = $Delta.fallbacks
        hitRate = $(if ($lookups -gt 0) { $Delta.hits / $lookups } else { 0 })
        missRate = $(if ($lookups -gt 0) { ($Delta.misses + $Delta.coalesced) / $lookups } else { 0 })
        invalidationsDone = $Delta.invalidationsDone; invalidationsDeferred = $Delta.invalidationsDeferred
        invalidationsRetried = $Delta.invalidationsRetried; cacheErrors = $Delta.cacheErrors
        afterCommitRuns = $Delta.afterCommitCount
        afterCommitMeanMs = $(if ($Delta.afterCommitCount -gt 0) { 1000 * $Delta.afterCommitSeconds / $Delta.afterCommitCount } else { 0 })
        redisMgets = $Delta.mgetCount; redisMgetMeanMs = $(if ($Delta.mgetCount -gt 0) { 1000 * $Delta.mgetSeconds / $Delta.mgetCount } else { 0 })
        redisSets = $Delta.setCount; redisSetMeanMs = $(if ($Delta.setCount -gt 0) { 1000 * $Delta.setSeconds / $Delta.setCount } else { 0 })
        serverAvailabilityMeanMs = $(if ($Delta.httpAvailabilityCount -gt 0) { 1000 * $Delta.httpAvailabilitySeconds / $Delta.httpAvailabilityCount } else { 0 })
        gcPauses = $Delta.gcPauses; gcPauseMs = 1000 * $Delta.gcPauseSeconds
    }
}

# Samples pg_stat_activity for the given application names: how many connections are idle, waiting
# for the application inside a transaction, running, or waiting, and on what.
function Start-Sampler([string]$Output, [int]$Seconds, [string[]]$AppNames) {
    $ticks = [int][math]::Ceiling($Seconds / $sampleIntervalSeconds)
    $names = ($AppNames | ForEach-Object { "'$_'" }) -join ', '
    $sqlFile = "$Output.sql"
    $sampler = @'
SET default_transaction_read_only = on;
SELECT to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"') || ',' || coalesce(state, '-') || ',' || coalesce(wait_event_type, 'CPU') || ',' || coalesce(wait_event, '-') || ',' || count(*)
FROM pg_stat_activity
WHERE backend_type = 'client backend' AND application_name IN (NAMES)
GROUP BY state, wait_event_type, wait_event
\watch i=INTERVAL c=TICKS
'@
    $sampler.Replace('NAMES', $names).Replace('INTERVAL', [string]$sampleIntervalSeconds).Replace('TICKS', [string]$ticks) |
        Set-Content -Path $sqlFile -Encoding ascii
    return Start-Process docker -ArgumentList 'exec', '-i', 'studyroom-postgres', 'psql', '-X', '-q', '-At', '-U', $pgUser, '-d', $pgDb, '-f', '-' `
        -RedirectStandardInput $sqlFile -RedirectStandardOutput $Output -RedirectStandardError "$Output.err" -NoNewWindow -PassThru
}

# The average number of connections in each state over the measured window.
function Summarize-Samples([string]$Samples, [string]$From, [int]$Seconds) {
    $result = [ordered]@{ samples = 0 }
    if (-not $From -or -not (Test-Path $Samples)) { return $result }
    $start = [DateTime]::Parse($From).ToUniversalTime()
    $end = $start.AddSeconds($Seconds)
    $ticks = @{}; $totals = @{}
    foreach ($line in (Get-Content $Samples)) {
        $fields = $line.Split(',')
        if ($fields.Count -ne 5) { continue }
        $at = [DateTime]::Parse($fields[0]).ToUniversalTime()
        if ($at -lt $start -or $at -gt $end) { continue }
        $ticks[$fields[0]] = $true
        $key = if ($fields[1] -eq 'active') { "active: $($fields[2]) $($fields[3])" } else { $fields[1] }
        $totals[$key] = [double]$(if ($totals.ContainsKey($key)) { $totals[$key] } else { 0 }) + [double]$fields[4]
    }
    $result.samples = $ticks.Count
    foreach ($key in ($totals.Keys | Sort-Object)) { $result[$key] = $(if ($ticks.Count -gt 0) { [math]::Round($totals[$key] / $ticks.Count, 3) } else { 0 }) }
    return $result
}

function Start-K6([string]$Script, [hashtable]$Variables, [string]$Name) {
    foreach ($key in $Variables.Keys) { Set-Item -Path "Env:$key" -Value ([string]$Variables[$key]) }
    try {
        $process = Start-Process $K6 -ArgumentList 'run', '--quiet', '--no-color', $Script -WorkingDirectory $k6Dir `
            -RedirectStandardOutput (Join-Path $workDir "$Name.out.txt") -RedirectStandardError (Join-Path $workDir "$Name.err.txt") `
            -NoNewWindow -PassThru
        $null = $process.Handle   # keeps the handle, so ExitCode is available after the process exits
        return $process
    } finally {
        foreach ($key in $Variables.Keys) { Remove-Item -Path "Env:$key" -ErrorAction SilentlyContinue }
    }
}

# Waits for k6, sampling the instances' pool every 500 ms, and calling OnTick (with the seconds since
# k6 started) every 250 ms, for the outage timeline.
function Wait-K6($Process, [string]$Name, [object[]]$Targets, [scriptblock]$OnTick) {
    $active = New-Object System.Collections.Generic.List[double]
    $pending = New-Object System.Collections.Generic.List[double]
    $started = Get-Date
    $nextSample = $started
    while (-not $Process.HasExited) {
        if ((Get-Date) -ge $nextSample) {
            $a = 0.0; $p = 0.0
            foreach ($target in $Targets) {
                $a += Metric $target.Base 'hikaricp.connections.active' 'VALUE'
                $p += Metric $target.Base 'hikaricp.connections.pending' 'VALUE'
            }
            $active.Add($a); $pending.Add($p)
            $nextSample = $nextSample.AddMilliseconds(500)
        }
        if ($OnTick) { & $OnTick ((Get-Date) - $started).TotalSeconds }
        Start-Sleep -Milliseconds 100
    }
    $Process.WaitForExit()
    if ($Process.ExitCode -ne 0) { throw "k6 failed with exit code $($Process.ExitCode); see $workDir\$Name.err.txt" }
    $mean = { param($list) if ($list.Count -gt 0) { ($list | Measure-Object -Average).Average } else { 0 } }
    $max = { param($list) if ($list.Count -gt 0) { ($list | Measure-Object -Maximum).Maximum } else { 0 } }
    return [ordered]@{ samples = $active.Count; activeMean = & $mean $active; activeMax = & $max $active
        pendingMean = & $mean $pending; pendingMax = & $max $pending }
}

function Start-Instance($Instance) {
    if (Get-NetTCPConnection -LocalPort $Instance.Port -State Listen -ErrorAction SilentlyContinue) { throw "Port $($Instance.Port) is already in use" }
    $url = "jdbc:postgresql://localhost:$pgPort/$pgDb" + "?ApplicationName=$($Instance.AppName)"
    $arguments = $jvmOptions + @('-jar', $jarName, '--spring.profiles.active=dev', "--server.port=$($Instance.Port)",
        "--studyroom.cache.enabled=$($Instance.Cache.ToString().ToLowerInvariant())", '--studyroom.lifecycle.enabled=false',
        '--management.endpoints.web.exposure.include=health,metrics', "--spring.datasource.url=$url")
    $log = Join-Path $workDir "app-$($Instance.Name).log"
    $process = Start-Process java -ArgumentList $arguments -WorkingDirectory $backend -RedirectStandardOutput $log `
        -RedirectStandardError (Join-Path $workDir "app-$($Instance.Name).err.log") -NoNewWindow -PassThru
    $deadline = (Get-Date).AddSeconds(120)
    while ((Get-Date) -lt $deadline) {
        if ($process.HasExited) { throw "The $($Instance.Name) instance exited during startup; see $log" }
        if ((Call $Instance.Base 'GET' '/actuator/health' $null $null).Status -eq 200) { $Instance.Process = $process; return }
        Start-Sleep -Milliseconds 500
    }
    throw "The $($Instance.Name) instance did not become healthy within 120 seconds"
}

function Stop-Instance($Instance) {
    $process = $Instance.Process
    if ($process -and -not $process.HasExited) { Stop-Process -Id $process.Id -Force; $process.WaitForExit() }
    $Instance.Process = $null
}

function JvmCpuSeconds([object[]]$Targets) {
    $total = 0.0
    foreach ($target in $Targets) { $total += (Get-Process -Id $target.Process.Id).TotalProcessorTime.TotalSeconds }
    return $total
}

function AvailableMemoryMB { return [int](Get-Counter '\Memory\Available MBytes').CounterSamples[0].CookedValue }

# The Windows timer resolution now, in milliseconds. Other applications change it (1 ms or 0.5 ms
# instead of the default 15.625 ms), and a round trip into Docker Desktop's VM seems to wait for
# the next tick, so it is recorded with every run.
function TimerResolutionMs {
    try {
        if (-not ('Bench.TimerResolution' -as [type])) {
            Add-Type -Namespace Bench -Name TimerResolution -MemberDefinition '[DllImport("ntdll.dll")] public static extern int NtQueryTimerResolution(out uint coarsest, out uint finest, out uint current);'
        }
        $coarsest = [uint32]0; $finest = [uint32]0; $current = [uint32]0
        if ([Bench.TimerResolution]::NtQueryTimerResolution([ref]$coarsest, [ref]$finest, [ref]$current) -ne 0) { return $null }
        return $current / 10000.0
    } catch { return $null }
}

# Puts Redis back to normal: no injected latency, running, healthy, and in use again by the caching
# instances (a lookup that reached Redis, which also applies the invalidations deferred meanwhile).
function Restore-Redis([object[]]$Caching) {
    Clear-RedisLatency
    $state = RedisHealth
    if ($state -like 'paused*') { Native 'docker' @('unpause', 'studyroom-redis') | Out-Null }
    elseif ($state -notlike 'running*') { Native 'docker' @('compose', '--project-directory', $repo, 'start', 'redis') | Out-Null }
    Wait-RedisHealthy
    foreach ($instance in $Caching) {
        $deadline = (Get-Date).AddSeconds(30)
        while ($true) {
            $before = (Metric $instance.Base 'studyroom.cache.availability.lookups' 'COUNT' @('result:hit')) + (Metric $instance.Base 'studyroom.cache.availability.lookups' 'COUNT' @('result:miss'))
            $null = Call $instance.Base 'GET' "/api/v1/rooms/$($fixture.room)/availability?startTime=$([System.Uri]::EscapeDataString($probeStart))&endTime=$([System.Uri]::EscapeDataString($probeEnd))" (AdminToken $instance.Base) $null
            $after = (Metric $instance.Base 'studyroom.cache.availability.lookups' 'COUNT' @('result:hit')) + (Metric $instance.Base 'studyroom.cache.availability.lookups' 'COUNT' @('result:miss'))
            if ($after -gt $before -and (Metric $instance.Base 'studyroom.cache.availability.deferred' 'VALUE') -eq 0) { break }
            if ((Get-Date) -gt $deadline) { throw "The $($instance.Name) instance did not use Redis again within 30 s" }
            Start-Sleep -Milliseconds 250
        }
    }
}

# Prepares the cache for a caching instance's run: emptied, and for 'warm', primed with the hot question.
function Prepare-Cache([string]$Cache, $Instance) {
    if (-not $Instance.Cache) { return }
    Clear-CacheKeys
    if ($Cache -eq 'warm') {
        $reply = Call $Instance.Base 'GET' "/api/v1/rooms/$($fixture.room)/availability?startTime=$([System.Uri]::EscapeDataString($hotStart))&endTime=$([System.Uri]::EscapeDataString($hotEnd))" (AdminToken $Instance.Base) $null
        if ($reply.Status -ne 200) { throw "Priming the cache answered $($reply.Status)" }
    }
}

function Assert-NoActiveBenchmarkReservations([string]$Name) {
    $left = [int](Sql "SELECT count(*) FROM reservation r JOIN app_user u ON u.id = r.user_id WHERE u.email LIKE '$emailPrefix-bench-%' AND r.status IN ('CONFIRMED', 'CHECKED_IN');")
    if ($left -ne 0) { throw "$Name left $left reservations of benchmark students active" }
}

function Common([string]$Base) {
    return @{ BASE_URL = $Base; FIXTURE = $fixtureFile; BENCH_DAYS = $benchDays; BENCH_PASSWORD = $benchPassword
        POOL_SIZE = 20 } + (StudentTokenVariables $Base)
}

# One measured run of a k6 script against one or two instances, with everything around it recorded.
function Measure-Run([string]$Experiment, [string]$Script, [object[]]$Targets, [int]$Vus, [int]$Seconds, [string]$Name,
        [hashtable]$Labels, [hashtable]$Extra = @{}, [scriptblock]$OnTick = $null, [switch]$NoCoolDown) {
    $resultFile = Join-Path $rawDir "$Name.json"
    $variables = (Common $Targets[0].Base) + @{ VUS = $Vus; DURATION_SECONDS = $Seconds; LABEL = $Name; RESULT_FILE = $resultFile
        VARIANT = $Labels.mode } + $Extra
    $memory = AvailableMemoryMB
    $timerResolution = TimerResolutionMs
    $appBefore = @($Targets | ForEach-Object { AppSnapshot $_ })
    $pgBefore = PgSnapshot
    $redisBefore = RedisSnapshot
    $pgCpuBefore = ContainerCpuSeconds 'studyroom-postgres'
    $redisCpuBefore = ContainerCpuSeconds 'studyroom-redis'
    $jvmBefore = JvmCpuSeconds $Targets
    $samples = Join-Path $workDir "$Name.samples.csv"
    $sampler = Start-Sampler $samples ([math]::Max($Seconds, 5) + 30) @($Targets | ForEach-Object { $_.AppName })
    $k6Process = Start-K6 $Script $variables $Name
    $pool = Wait-K6 $k6Process $Name $Targets $OnTick
    $k6Cpu = $k6Process.TotalProcessorTime.TotalSeconds
    Stop-Process -Id $sampler.Id -Force -ErrorAction SilentlyContinue
    $appAfter = @($Targets | ForEach-Object { AppSnapshot $_ })
    $redisAfter = RedisSnapshot
    $pgCpuAfter = ContainerCpuSeconds 'studyroom-postgres'
    $redisCpuAfter = ContainerCpuSeconds 'studyroom-redis'
    $jvmAfter = JvmCpuSeconds $Targets
    if (-not $NoCoolDown) { Start-Sleep -Seconds $coolDownSeconds }
    $pgAfter = PgSnapshot

    $result = Get-Content $resultFile -Raw -Encoding UTF8 | ConvertFrom-Json
    $window = if ($Seconds -gt 0) { [double]$Seconds } else { [double]$result.testRunDurationMs / 1000 }
    $deltas = @(for ($n = 0; $n -lt $Targets.Count; $n++) { Subtract $appAfter[$n] $appBefore[$n] })
    $appDelta = Sum-Deltas $deltas
    foreach ($label in $Labels.Keys) { $result | Add-Member -NotePropertyName $label -NotePropertyValue $Labels[$label] -Force }
    $result | Add-Member -NotePropertyName experiment -NotePropertyValue $Experiment -Force
    $result | Add-Member -NotePropertyName app -NotePropertyValue (Describe-App $appDelta $result.requests)
    $result | Add-Member -NotePropertyName perInstance -NotePropertyValue @($deltas | ForEach-Object { Describe-App $_ 0 })
    $result | Add-Member -NotePropertyName pool -NotePropertyValue $pool
    $result | Add-Member -NotePropertyName postgres -NotePropertyValue (Subtract $pgAfter $pgBefore)
    $redisDelta = $null
    if ($redisBefore -and $redisAfter) {
        $d = Subtract $redisAfter $redisBefore
        $redisDelta = [ordered]@{ commands = $d.commands; keyspaceHits = $d.hits; keyspaceMisses = $d.misses; netInBytes = $d.netIn
            netOutBytes = $d.netOut; evicted = $d.evicted; expired = $d.expired; mgetCalls = $d.mgetCalls
            mgetServerUsecPerCall = $(if ($d.mgetCalls -gt 0) { $d.mgetUsec / $d.mgetCalls } else { 0 }); setCalls = $d.setCalls
            setServerUsecPerCall = $(if ($d.setCalls -gt 0) { $d.setUsec / $d.setCalls } else { 0 })
            usedMemoryMB = $redisAfter.usedMemory / 1MB; keysAfter = $redisAfter.dbsize }
    }
    $result | Add-Member -NotePropertyName redis -NotePropertyValue $redisDelta
    $cores = { param($before, $after) if ($null -ne $before -and $null -ne $after -and $window -gt 0) { ($after - $before) / $window } else { $null } }
    $result | Add-Member -NotePropertyName cpu -NotePropertyValue ([ordered]@{
        postgresCores = & $cores $pgCpuBefore $pgCpuAfter; redisCores = & $cores $redisCpuBefore $redisCpuAfter
        jvmCores = & $cores $jvmBefore $jvmAfter; k6Cores = $(if ($window -gt 0) { $k6Cpu / $window } else { $null }) })
    $result | Add-Member -NotePropertyName postgresConnections -NotePropertyValue (Summarize-Samples $samples $result.measuredFrom ([int][math]::Ceiling($window)))
    $result | Add-Member -NotePropertyName availableMemoryMB -NotePropertyValue $memory
    $result | Add-Member -NotePropertyName timerResolutionMs -NotePropertyValue $timerResolution
    Write-Utf8 $resultFile ($result | ConvertTo-Json -Depth 10)
    Assert-NoActiveBenchmarkReservations $Name
    $hitText = if ($Labels.mode -eq 'on') { ", hit $((100 * $result.app.hitRate).ToString('0.0')) %" } else { '' }
    Write-Host ("  {0}: {1} req, {2}/s, ok {3}, 409 {4}, 503 {5}, 500 {6}, p50 {7} ms, p95 {8} ms, p99 {9} ms, PG queries {10}{11}, stale {12}" -f
        $Name, $result.requests, $result.throughputPerSecond.ToString('0.0'), $result.outcomes.ok, $result.outcomes.conflict,
        ($result.outcomes.busy + $result.outcomes.unavailable), $result.outcomes.server_error, $result.latencyMs.p50.ToString('0.00'),
        $result.latencyMs.p95.ToString('0.00'), $result.latencyMs.p99.ToString('0.00'), $result.app.availabilityQueries, $hitText,
        $result.consistency.stale)
    return $result
}

function Warm-Up([string]$Script, [object[]]$Targets, [int]$Vus, [string]$Name, [hashtable]$Extra = @{}) {
    $variables = (Common $Targets[0].Base) + @{ VUS = $Vus; DURATION_SECONDS = $WarmupSeconds; LABEL = 'warmup' } + $Extra
    $k6Process = Start-K6 $Script $variables "$Name-warmup"
    $null = Wait-K6 $k6Process "$Name-warmup" $Targets $null
    Assert-NoActiveBenchmarkReservations "$Name-warmup"
}

# The order of the two modes in a round: ABBA, so neither always goes first.
function Round-Order([int]$Round) { if ($Round % 2 -eq 1) { return @('off', 'on') } else { return @('on', 'off') } }

# ---------------------------------------------------------------------------------------------
# Preflight
# ---------------------------------------------------------------------------------------------

$fingerprintSql = @"
SELECT md5(string_agg(t, '|' ORDER BY t)) FROM (
    SELECT 'r' || r::text AS t FROM room r WHERE r.code NOT LIKE 'TMP-S17-%'
    UNION ALL SELECT 's' || s::text FROM seat s JOIN room r ON r.id = s.room_id WHERE r.code NOT LIKE 'TMP-S17-%'
    UNION ALL SELECT 'a' || a::text FROM room_amenity a JOIN room r ON r.id = a.room_id WHERE r.code NOT LIKE 'TMP-S17-%'
    UNION ALL SELECT 'u' || u::text FROM app_user u WHERE u.email NOT LIKE 'tmp-s17-%@example.test') x;
"@

if ($CleanupLeftovers) {
    $counts = Sql "SELECT (SELECT count(*) FROM room WHERE code LIKE 'TMP-S17-%') || ' rooms, ' || (SELECT count(*) FROM app_user WHERE email LIKE 'tmp-s17-%@example.test') || ' accounts';"
    Write-Host "Temporary rows left: $counts"
    $deleted = Sql -ReadWrite @"
BEGIN;
WITH gone AS (DELETE FROM reservation WHERE seat_id IN (SELECT s.id FROM seat s JOIN room r ON r.id = s.room_id WHERE r.code LIKE 'TMP-S17-%')
              OR user_id IN (SELECT id FROM app_user WHERE email LIKE 'tmp-s17-%@example.test') RETURNING 1)
SELECT 'reservations ' || count(*) FROM gone;
WITH gone AS (DELETE FROM seat WHERE room_id IN (SELECT id FROM room WHERE code LIKE 'TMP-S17-%') RETURNING 1) SELECT 'seats ' || count(*) FROM gone;
WITH gone AS (DELETE FROM room_amenity WHERE room_id IN (SELECT id FROM room WHERE code LIKE 'TMP-S17-%') RETURNING 1) SELECT 'amenities ' || count(*) FROM gone;
WITH gone AS (DELETE FROM room WHERE code LIKE 'TMP-S17-%' RETURNING 1) SELECT 'rooms ' || count(*) FROM gone;
WITH gone AS (DELETE FROM app_user WHERE email LIKE 'tmp-s17-%@example.test' RETURNING 1) SELECT 'accounts ' || count(*) FROM gone;
COMMIT;
"@
    Write-Host "Deleted: $($deleted -join ', ')"
    return
}

Write-Host '--- preflight'
if ((docker inspect -f '{{.State.Health.Status}}' studyroom-postgres) -ne 'healthy') { throw 'The development database (studyroom-postgres) is not healthy' }
if ((RedisHealth) -ne 'running healthy') { Native 'docker' @('compose', '--project-directory', $repo, 'up', '-d', '--wait', 'redis') | Out-Null; Wait-RedisHealthy }
Clear-RedisLatency
if (-not (Test-Path (Join-Path $backend $jarName))) { throw "Package the application first: .\mvnw.cmd -f backend\pom.xml package -DskipTests" }
if ($jarName -match '\s') { throw "-Jar must be a path relative to backend\ without spaces: $jarName" }
$jarHash = (Get-FileHash (Join-Path $backend $jarName) -Algorithm SHA256).Hash.ToLowerInvariant()
$k6Version = (& $K6 version) -join ' '
$leftovers = Sql "SELECT (SELECT count(*) FROM room WHERE code LIKE 'TMP-S17-%') + (SELECT count(*) FROM app_user WHERE email LIKE 'tmp-s17-%@example.test');"
if ([int]$leftovers -ne 0) { throw 'Temporary rows of an earlier run are left; delete them first with -CleanupLeftovers' }
if ($selected -contains 'overhead') {
    # A small local image with tc, for the latency condition: built once, removed at the end.
    $context = Join-Path $workDir 'netem'
    New-Item -ItemType Directory -Force $context | Out-Null
    Write-Utf8 (Join-Path $context 'Dockerfile') @('FROM alpine:3.23.7', 'RUN apk add --no-cache iproute2')
    Native 'docker' @('build', '-q', '-t', $netemImage, $context) | Out-Null
}
$fingerprintBefore = Sql $fingerprintSql
$reservationsBefore = [int](Sql 'SELECT count(*) FROM reservation;')
$tz = [System.TimeZoneInfo]::FindSystemTimeZoneById('Pacific Standard Time')
$days = foreach ($ahead in 1..5) {
    $date = [System.TimeZoneInfo]::ConvertTimeFromUtc([DateTime]::UtcNow, $tz).Date.AddDays($ahead)
    $offset = $tz.GetUtcOffset($date.AddHours(12))
    $sign = if ($offset -lt [TimeSpan]::Zero) { '-' } else { '+' }
    [ordered]@{ date = $date.ToString('yyyy-MM-dd'); offset = $sign + $offset.Duration().ToString('hh\:mm') }
}
$benchDays = ConvertTo-Json @($days) -Compress
$hotStart = "$($days[1].date)T10:00:00$($days[1].offset)"; $hotEnd = "$($days[1].date)T12:00:00$($days[1].offset)"
$probeStart = "$($days[4].date)T20:00:00$($days[4].offset)"; $probeEnd = "$($days[4].date)T21:00:00$($days[4].offset)"
Write-Host "k6: $k6Version; reservations before: $reservationsBefore; days: $benchDays"

# ---------------------------------------------------------------------------------------------
# The environment
# ---------------------------------------------------------------------------------------------

$cpu = Get-CimInstance Win32_Processor | Select-Object -First 1
$schemes = @{ '381b4222-f694-41f0-9685-ff5bb260df2e' = 'Balanced'; '8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c' = 'High performance';
    'a1841308-3541-4fab-bc81-f71556f20b4a' = 'Power saver' }
$scheme = [regex]::Match(((powercfg /getactivescheme) -join ' '), '[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}').Value
$powerPlan = if ($schemes.ContainsKey($scheme)) { $schemes[$scheme] } else { "scheme $scheme" }
$javaVersion = (cmd /c 'java -version 2>&1' | Select-Object -First 2) -join ' / '
$pgSettings = (Sql "SELECT string_agg(name || '=' || setting || coalesce(unit, ''), ', ' ORDER BY name) FROM pg_settings WHERE name IN ('max_connections', 'shared_buffers', 'synchronous_commit', 'wal_sync_method', 'deadlock_timeout', 'lock_timeout', 'work_mem', 'effective_io_concurrency');")
$redisVersion = ((RedisCli 'INFO server') | Where-Object { "$_" -like 'redis_version:*' }) -replace 'redis_version:', ''
$redisConfig = 'maxmemory=' + (@(RedisCli 'CONFIG GET maxmemory'))[1] + ', maxmemory-policy=' + (@(RedisCli 'CONFIG GET maxmemory-policy'))[1] +
    ", save='" + (@(RedisCli 'CONFIG GET save'))[1] + "', appendonly=" + (@(RedisCli 'CONFIG GET appendonly'))[1]
$dataset = Sql "SELECT (SELECT count(*) FROM room WHERE active) || ' active rooms, ' || (SELECT count(*) FROM seat WHERE active) || ' active seats, ' || (SELECT count(*) FROM app_user) || ' accounts, ' || (SELECT count(*) FROM reservation) || ' reservations (before the fixture)';"
$background = (Get-Process | Sort-Object WorkingSet64 -Descending | Select-Object -First 8 | ForEach-Object { "$($_.ProcessName) $([int]($_.WorkingSet64 / 1MB)) MB" }) -join ', '
$environment = [ordered]@{
    date               = (Get-Date).ToString('o')
    cpu                = $cpu.Name.Trim()
    cores              = $cpu.NumberOfCores
    logicalProcessors  = $cpu.NumberOfLogicalProcessors
    memoryGB           = [math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory / 1GB, 1)
    availableMemoryMBAtStart = AvailableMemoryMB
    timerResolutionMsAtStart = TimerResolutionMs
    largestProcessesAtStart = $background
    os                 = "$([System.Environment]::OSVersion.VersionString), $(if ([System.Environment]::Is64BitOperatingSystem) { '64-bit' } else { '32-bit' })"
    powerPlan          = $powerPlan
    java               = $javaVersion
    jvmOptions         = ($jvmOptions -join ' ')
    applicationJar     = "$jarName (SHA-256 $jarHash)"
    docker             = (docker version --format '{{.Server.Version}} ({{.Server.Os}}/{{.Server.Arch}})')
    dockerVm           = (docker info --format '{{.NCPU}} CPUs, {{.MemTotal}} bytes, {{.OperatingSystem}}, kernel {{.KernelVersion}}')
    postgres           = (Sql 'SELECT version();')
    postgresSettings   = $pgSettings
    redis              = "Redis $redisVersion (redis:8.10.3-alpine), $redisConfig"
    k6                 = $k6Version
    clientAndServer    = 'k6, the application instances (one JVM each) and Docker Desktop (PostgreSQL, Redis) share this one machine'
    instances          = 'caching off on 8080 and caching on on 8081, side by side; for the multi-instance experiment, two of each mode, started for it'
    application        = 'dev profile; pool 20 (connection-timeout 5000 ms); lifecycle job off; cache TTL 15 s; Redis timeout 250 ms, connect 500 ms; failure-backoff 1 s'
    dataset            = "$dataset; fixture: room $roomCode with 100 seats, 100 students, 40 holders with 120 background reservations"
    plan               = $Plan
    experiments        = ($selected -join ', ')
    repeats            = $Repeats
    measureSeconds     = $MeasureSeconds
    warmupSeconds      = $WarmupSeconds
    outageSeconds      = $OutageSeconds
    redisLatencyMs     = $RedisLatencyMs
}
Write-Utf8 (Join-Path $OutDir 'environment.json') ($environment | ConvertTo-Json)

# ---------------------------------------------------------------------------------------------
# The runs
# ---------------------------------------------------------------------------------------------

$fixtureFile = Join-Path $workDir 'fixture.json'
$fixture = $null
try {
    Write-Host '--- the instances: caching off on 8080, caching on on 8081'
    Start-Instance $instances.off
    Start-Instance $instances.on
    $out = (Start-K6 'setup-fixture.js' @{ BASE_URL = $instances.off.Base; FIXTURE_OUT = $fixtureFile; BENCH_DAYS = $benchDays;
            BENCH_PASSWORD = $benchPassword; ADMIN_EMAIL = $adminEmail; ADMIN_PASSWORD = $adminPassword;
            EMAIL_PREFIX = $emailPrefix; ROOM_CODE = $roomCode } 'setup-fixture')
    $out.WaitForExit()
    if ($out.ExitCode -ne 0) { throw "The fixture's setup failed; see $workDir\setup-fixture.err.txt" }
    Write-Host "  $((Get-Content (Join-Path $workDir 'setup-fixture.out.txt')) -join ' ')"
    if ((Sql $fingerprintSql) -ne $fingerprintBefore) { throw 'Rows other than the benchmark''s changed during the setup' }
    $fixture = Get-Content $fixtureFile -Raw -Encoding UTF8 | ConvertFrom-Json
    $passRooms = (Sql "SELECT string_agg(id::text, ',' ORDER BY id) FROM room WHERE active AND opens_at <= TIME '09:00' AND closes_at >= TIME '21:00';")
    $null = StudentTokenVariables $instances.off.Base

    Write-Host '--- JVM warm-up, both instances'
    foreach ($mode in @('off', 'on')) {
        Warm-Up 'independent-seats.js' @($instances[$mode]) 20 "jvm-$mode-bookings"
        Warm-Up 'availability-diverse.js' @($instances[$mode]) 20 "jvm-$mode-reads"
    }

    foreach ($experiment in $comparisons.Keys) {
        if ($selected -notcontains $experiment) { continue }
        $entry = $comparisons[$experiment]
        foreach ($vus in $entry.Vus) {
            Write-Host "--- $experiment, $vus VUs"
            foreach ($mode in @('off', 'on')) {
                Prepare-Cache $entry.Cache $instances[$mode]
                Warm-Up $entry.Script @($instances[$mode]) $vus "$experiment-$($vus)vus-$mode"
            }
            Start-Sleep -Seconds $coolDownSeconds
            for ($round = 1; $round -le $Repeats; $round++) {
                foreach ($mode in (Round-Order $round)) {
                    Prepare-Cache $entry.Cache $instances[$mode]
                    $null = Measure-Run $experiment $entry.Script @($instances[$mode]) $vus $MeasureSeconds "$experiment-$($vus)vus-$mode-run$round" `
                        @{ mode = $mode; repeat = $round; cache = $(if ($mode -eq 'on') { $entry.Cache } else { 'none' }) }
                }
            }
        }
    }

    if ($selected -contains 'passes') {
        Write-Host '--- cold and warm passes'
        $vus = $vusOf.passes
        foreach ($mode in @('off', 'on')) { Warm-Up 'availability-passes.js' @($instances[$mode]) $vus "passes-$mode" @{ PASS_ROOMS = $passRooms; PASS = 'warmup' } }
        for ($round = 1; $round -le $Repeats; $round++) {
            foreach ($mode in (Round-Order $round)) {
                $instance = $instances[$mode]
                $passes = if ($mode -eq 'off') { @('off', 'off-again') } else { @('cold', 'warm') }
                if ($mode -eq 'on') { Clear-CacheKeys }
                foreach ($pass in $passes) {
                    $null = Measure-Run 'passes' 'availability-passes.js' @($instance) $vus 0 "passes-$pass-run$round" `
                        @{ mode = $mode; repeat = $round; pass = $pass } @{ PASS_ROOMS = $passRooms; PASS = $pass } -NoCoolDown
                }
                Start-Sleep -Seconds $coolDownSeconds
            }
        }
    }

    if ($selected -contains 'overhead') {
        Write-Host "--- the after-commit invalidation's cost"
        $vus = $vusOf.overhead
        $workloads = @(@{ Script = 'independent-seats.js'; Name = 'independent'; Conditions = @('off', 'on', 'on-latency', 'on-stopped', 'on-paused') },
            @{ Script = 'mixed-reads-bookings.js'; Name = 'mixed'; Conditions = @('off', 'on', 'on-latency') })
        foreach ($workload in $workloads) {
            for ($round = 1; $round -le $Repeats; $round++) {
                # The conditions rotate, so none always comes first.
                $conditions = @($workload.Conditions)
                $shift = ($round - 1) % $conditions.Count
                $conditions = @($conditions[$shift..($conditions.Count - 1)]) + @(if ($shift -gt 0) { $conditions[0..($shift - 1)] })
                foreach ($condition in $conditions) {
                    $instance = if ($condition -eq 'off') { $instances.off } else { $instances.on }
                    Restore-Redis @($instances.on)
                    Prepare-Cache 'cold' $instance
                    switch ($condition) {
                        'on-latency' { Set-RedisLatency $RedisLatencyMs }
                        'on-stopped' { Native 'docker' @('compose', '--project-directory', $repo, 'stop', 'redis') | Out-Null }
                        'on-paused' { Native 'docker' @('pause', 'studyroom-redis') | Out-Null }
                    }
                    try {
                        $null = Measure-Run 'overhead' $workload.Script @($instance) $vus $MeasureSeconds "overhead-$($workload.Name)-$condition-run$round" `
                            @{ mode = $(if ($condition -eq 'off') { 'off' } else { 'on' }); repeat = $round; condition = $condition; workload = $workload.Name }
                    } finally {
                        Restore-Redis @($instances.on)
                    }
                }
            }
        }
    }

    if ($selected -contains 'outage') {
        Write-Host '--- Redis outage and recovery'
        $vus = $vusOf.outage
        $outagePlan = @(@{ Condition = 'stop'; Mode = 'on'; Rounds = $Repeats }, @{ Condition = 'pause'; Mode = 'on'; Rounds = $Repeats },
            @{ Condition = 'stop-control'; Mode = 'off'; Rounds = 1 })
        $downAt = [math]::Round($OutageSeconds * 0.3); $upAt = [math]::Round($OutageSeconds * 0.6)
        foreach ($entry in $outagePlan) {
            for ($round = 1; $round -le $entry.Rounds; $round++) {
                $instance = $instances[$entry.Mode]
                Restore-Redis @($instances.on)
                Prepare-Cache 'cold' $instance
                $script:timeline = [ordered]@{ actions = New-Object System.Collections.Generic.List[object]; samples = New-Object System.Collections.Generic.List[object] }
                $script:outageState = 0; $script:nextTimelineSample = 0.0; $script:nextHealthCheck = 0.0; $script:outageCommand = $null
                $condition = $entry.Condition
                $outageTarget = $instance
                $runName = "outage-$condition-run$round"
                $down = if ($condition -eq 'pause') { @{ Action = 'pause Redis'; Arguments = @('pause', 'studyroom-redis') } } else { @{ Action = 'stop Redis'; Arguments = @('compose', 'stop', 'redis') } }
                $up = if ($condition -eq 'pause') { @{ Action = 'resume Redis'; Arguments = @('unpause', 'studyroom-redis') } } else { @{ Action = 'start Redis'; Arguments = @('compose', 'start', 'redis') } }
                # Called every 100 ms or so while k6 runs. The docker commands are started, never waited
                # for (stopping Redis takes seconds), so the samples go on meanwhile; each action records
                # when it was issued and when its command had finished.
                $tick = {
                    param($elapsed)
                    $second = $elapsed - 1.0   # k6 starts measuring about a second after it was launched
                    $now = (Get-Date).ToUniversalTime().ToString('o')
                    if ($script:outageState -in @(1, 3) -and $script:outageCommand.HasExited) {
                        $script:timeline.actions[-1].done = $now; $script:timeline.actions[-1].exitCode = $script:outageCommand.ExitCode
                        $script:outageState++
                    } elseif ($script:outageState -in @(0, 2) -and $second -ge $(if ($script:outageState -eq 0) { $downAt } else { $upAt })) {
                        $step = if ($script:outageState -eq 0) { $down } else { $up }
                        $script:outageCommand = Start-Docker $step.Arguments "$runName-$($script:outageState)"
                        $script:timeline.actions.Add([ordered]@{ action = $step.Action; issued = $now; done = $null; exitCode = $null })
                        $script:outageState++
                    } elseif ($script:outageState -eq 4 -and $elapsed -ge $script:nextHealthCheck) {
                        $script:nextHealthCheck = $elapsed + 1.0   # docker inspect once a second, not on every tick
                        if ((RedisHealth) -eq 'running healthy') {
                            $script:timeline.actions.Add([ordered]@{ action = 'Redis healthy (Docker health check)'; issued = $now; done = $now; exitCode = $null })
                            $script:outageState = 5
                        }
                    }
                    if ($elapsed -ge $script:nextTimelineSample) {
                        $script:timeline.samples.Add([ordered]@{ at = (Get-Date).ToUniversalTime().ToString('o')
                            hits = Metric $outageTarget.Base 'studyroom.cache.availability.lookups' 'COUNT' @('result:hit')
                            misses = Metric $outageTarget.Base 'studyroom.cache.availability.lookups' 'COUNT' @('result:miss')
                            fallbacks = Metric $outageTarget.Base 'studyroom.cache.availability.lookups' 'COUNT' @('result:fallback')
                            errors = Metric $outageTarget.Base 'studyroom.cache.errors' 'COUNT'
                            deferred = Metric $outageTarget.Base 'studyroom.cache.availability.deferred' 'VALUE' })
                        $script:nextTimelineSample = $elapsed + 1.0
                    }
                }
                try {
                    $result = Measure-Run 'outage' 'outage-timeline.js' @($instance) $vus $OutageSeconds "outage-$condition-run$round" `
                        @{ mode = $entry.Mode; repeat = $round; condition = $condition } @{} $tick
                } finally {
                    if ($script:outageCommand -and -not $script:outageCommand.HasExited) { $null = $script:outageCommand.WaitForExit(120000) }
                    Restore-Redis @($instances.on)
                }
                # The actions and samples on the run's own clock: seconds from the start of measuring.
                $from = [DateTime]::Parse($result.measuredFrom).ToUniversalTime()
                $onRunClock = { param($at) if ($at) { [math]::Round(([DateTime]::Parse($at).ToUniversalTime() - $from).TotalSeconds, 2) } else { $null } }
                $actions = @($script:timeline.actions | ForEach-Object { [ordered]@{ action = $_.action; issuedSecond = & $onRunClock $_.issued
                    doneSecond = & $onRunClock $_.done; exitCode = $_.exitCode } })
                $samples = @($script:timeline.samples | ForEach-Object { $s = $_; $copy = [ordered]@{ second = [math]::Round(([DateTime]::Parse($s.at).ToUniversalTime() - $from).TotalSeconds, 2) }
                    foreach ($key in @('hits', 'misses', 'fallbacks', 'errors', 'deferred')) { $copy[$key] = $s[$key] }; $copy })
                $file = Join-Path $rawDir "outage-$condition-run$round.json"
                $saved = Get-Content $file -Raw -Encoding UTF8 | ConvertFrom-Json
                $saved | Add-Member -NotePropertyName timeline -NotePropertyValue ([ordered]@{ actions = $actions; samples = $samples }) -Force
                Write-Utf8 $file ($saved | ConvertTo-Json -Depth 10)
                Write-Host "    actions: $(($actions | ForEach-Object { Describe-Action $_ }) -join '; ')"
            }
        }
    }

    if ($selected -contains 'multi') {
        Write-Host '--- two instances sharing PostgreSQL and Redis'
        $vus = $vusOf.multi
        Stop-Instance $instances.off
        Stop-Instance $instances.on
        # Four blocks, off, on, on, off by round: two instances of one mode at a time, never four JVMs.
        $blocks = @(@{ Mode = 'off'; Rounds = @(1) }, @{ Mode = 'on'; Rounds = @(1, 2) }, @{ Mode = 'off'; Rounds = @(2, 3) }, @{ Mode = 'on'; Rounds = @(3) })
        if ($Repeats -eq 1) { $blocks = @(@{ Mode = 'off'; Rounds = @(1) }, @{ Mode = 'on'; Rounds = @(1) }) }
        foreach ($block in $blocks) {
            $pair = if ($block.Mode -eq 'on') { @($instances.on, $instances.onB) } else { @($instances.off, $instances.offB) }
            foreach ($instance in $pair) { Start-Instance $instance }
            try {
                $bases = ($pair | ForEach-Object { $_.Base }) -join ','
                if ($block.Mode -eq 'on') { Clear-CacheKeys }
                Warm-Up 'independent-seats.js' @($pair[0]) 20 "multi-$($block.Mode)-jvm-a"
                Warm-Up 'independent-seats.js' @($pair[1]) 20 "multi-$($block.Mode)-jvm-b"
                Warm-Up 'multi-instance.js' $pair $vus "multi-$($block.Mode)" @{ BASE_URLS = $bases }
                Start-Sleep -Seconds $coolDownSeconds
                foreach ($round in $block.Rounds) {
                    if ($block.Mode -eq 'on') { Clear-CacheKeys }
                    $null = Measure-Run 'multi' 'multi-instance.js' $pair $vus $MeasureSeconds "multi-$($block.Mode)-run$round" `
                        @{ mode = $block.Mode; repeat = $round } @{ BASE_URLS = $bases }
                }
            } finally {
                foreach ($instance in $pair) { Stop-Instance $instance }
            }
        }
    }
} finally {
    foreach ($instance in $instances.Values) { Stop-Instance $instance }
    try { Restore-Redis @() } catch { Write-Warning "Redis could not be restored: $_" }
    try { Clear-CacheKeys } catch { Write-Warning "The cache keys could not be removed: $_" }
    if ($selected -contains 'overhead') { Native 'docker' @('image', 'rm', $netemImage) -AllowFailure | Out-Null }
    # ---- Cleanup: exactly what the benchmark created ----
    if (Test-Path $fixtureFile) {
        $fixture = Get-Content $fixtureFile -Raw -Encoding UTF8 | ConvertFrom-Json
        $emails = @($fixture.students) + @($fixture.holders)
        foreach ($email in $emails) {
            if ($email -notmatch '^tmp-s17-(bench-\d{3}|hold-\d{2})@example\.test$') { throw "Unexpected email in the fixture: $email" }
        }
        $emailList = ($emails | ForEach-Object { "'$_'" }) -join ', '
        $room = [long]$fixture.room
        $expected = Sql "SELECT (SELECT count(*) FROM room WHERE id = $room AND code = '$roomCode') || ',' || (SELECT count(*) FROM seat WHERE room_id = $room) || ',' || (SELECT count(*) FROM app_user WHERE email IN ($emailList));"
        Write-Host "--- cleanup: room, seats, accounts found: $expected"
        if ($expected -ne "1,$($fixture.seats.Count),$($emails.Count)") { throw "Not deleting anything: the temporary rows aren't exactly the fixture's ($expected)" }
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
    $script:studentTokens = $null; $script:adminToken = $null
}

$fingerprintAfter = Sql $fingerprintSql
$reservationsAfter = [int](Sql 'SELECT count(*) FROM reservation;')
$afterRuns = [ordered]@{ otherRowsUnchanged = ($fingerprintAfter -eq $fingerprintBefore); reservationsBefore = $reservationsBefore
    reservationsAfter = $reservationsAfter; redisAfter = "$(RedisHealth), $(RedisCli 'DBSIZE') keys, no injected latency" }
Write-Utf8 (Join-Path $OutDir 'after.json') ($afterRuns | ConvertTo-Json)
Write-Host "--- after: other rows unchanged: $($afterRuns.otherRowsUnchanged); reservations: $reservationsAfter (before: $reservationsBefore); Redis: $($afterRuns.redisAfter)"
if ($fingerprintAfter -ne $fingerprintBefore) { throw 'Rows other than the benchmark''s changed' }
if ($reservationsAfter -ne $reservationsBefore) { throw 'The reservation table is not back to its earlier count' }
Write-Report
