[CmdletBinding()]
param([switch]$SeedDemo, [switch]$Reindex, [ValidateSet('postgresql','elasticsearch')][string]$ExpectedEngine,
      [ValidateRange(1, 65535)][int]$Port = 8080)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'local-credentials.ps1')
$baseUri = "http://127.0.0.1:$Port"

function Assert-Check([bool]$Passed, [string]$Message) {
    if (-not $Passed) {
        throw $Message
    }
}

$health = Invoke-RestMethod "$baseUri/actuator/health"
Assert-Check ($health.status -eq 'UP') 'Actuator or PostgreSQL is unhealthy.'

$headers = @{ 'X-Admin-Key' = (Get-LocalAdminKey) }
$analytics = "$baseUri/api/v1/analytics"
$summary = Invoke-RestMethod "$analytics/summary" -Headers $headers
Assert-Check ($null -ne $summary.totalCommits) 'The GitHub summary did not return totals.'

if ($SeedDemo) {
    Invoke-RestMethod "$baseUri/api/v1/demo" -Headers $headers -Method Post | Out-Null
    Invoke-RestMethod "$baseUri/api/v1/demo" -Headers $headers -Method Post | Out-Null
    $demo = Invoke-RestMethod "$analytics/summary?demo=true" -Headers $headers
    Assert-Check ($demo.totalCommits -eq 3 -and $demo.totalPullRequests -eq 2 -and
        $demo.mergedPullRequests -eq 1 -and $demo.avgPrCycleHours -eq 6) 'Demo summary differs from its fixture.'

    $trend = Invoke-RestMethod "$analytics/commit-trends?demo=true&excludeBots=true" -Headers $headers
    $cycle = Invoke-RestMethod "$analytics/pr-cycle-time?demo=true" -Headers $headers
    Assert-Check ((@($trend).Count -eq 2) -and (@($cycle)[0].avgHours -eq 6)) 'Trend aggregates differ from the fixture.'

    $contributors = Invoke-RestMethod "$analytics/contributors?demo=true&excludeBots=true" -Headers $headers
    Assert-Check ($contributors.pageInfo.totalCount -eq 1 -and $contributors.items[0].score -eq 14) 'Contributor analytics differ from the fixture.'

    $first = Invoke-RestMethod "$analytics/activity?demo=true&first=1" -Headers $headers
    Assert-Check ($first.pageInfo.hasNextPage -and $first.pageInfo.endCursor) 'Expected an activity cursor.'
    $after = [Uri]::EscapeDataString($first.pageInfo.endCursor)
    $second = Invoke-RestMethod "$analytics/activity?demo=true&first=1&after=$after" -Headers $headers
    Assert-Check ($second.items.Count -eq 1 -and $first.items[0].sha -ne $second.items[0].sha) 'Activity paging repeated a row.'

    $pulls = Invoke-RestMethod "$analytics/activity?demo=true&type=pull-requests&state=merged" -Headers $headers
    Assert-Check ($pulls.items.Count -eq 1 -and $pulls.items[0].mergedAt) 'Expected one merged demo PR.'
    Write-Output 'Demo seed, aggregates, filters, and activity pagination passed.'
}

$search = "$baseUri/api/v1/search"
if ($Reindex) {
    Invoke-RestMethod "$search/reindex" -Headers $headers -Method Post | Out-Null
}
$query = if ($SeedDemo) { '?demo=true&q=fixture&repository=demo%2Fbackend-mvp&contributor=DEMO-ALICE&type=commit&size=1' } else { '?size=1' }
$results = Invoke-RestMethod "$search$query" -Headers $headers
Assert-Check ($results.engine -in @('postgresql', 'elasticsearch')) 'Search did not identify its engine.'
if ($ExpectedEngine) {
    Assert-Check ($results.engine -eq $ExpectedEngine) "Expected $ExpectedEngine but search used $($results.engine)."
}
if ($SeedDemo) {
    Assert-Check ($results.items.Count -eq 1 -and $results.hasNext) 'Expected paginated demo search results.'
}
$scrapeHeaders = $headers.Clone()
$scrapeHeaders.Accept = 'text/plain;version=0.0.4'
$metrics = Invoke-RestMethod "$baseUri/actuator/prometheus" -Headers $scrapeHeaders
foreach ($metric in @('http_server_requests_seconds_count', 'jvm_memory_used_bytes', 'process_cpu_usage',
                      'devdynamics_sync_runs_total', 'devdynamics_sync_records_total', 'devdynamics_sync_duration_seconds_count')) {
    Assert-Check ($metrics -match [regex]::Escape($metric)) "Prometheus output does not include $metric."
}
Write-Output "Search ($($results.engine)) and Prometheus exposition passed."
Write-Output 'Actuator database health and authenticated summary passed.'
