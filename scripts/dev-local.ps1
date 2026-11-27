[CmdletBinding()]
param([switch]$ImportNeon, [switch]$VerifyOnly, [switch]$PromptForGitHubToken, [switch]$Frontend,
      [ValidateRange(1, 65535)][int]$PreferredPort = 8080,
      [ValidateRange(5, 600)][int]$StartupTimeoutSeconds = 180)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'local-credentials.ps1')
. (Join-Path $PSScriptRoot 'local-process-job.ps1')
$project = Split-Path $PSScriptRoot -Parent

function New-Child([string]$File, [string]$Arguments, [hashtable]$Settings, [switch]$CaptureOutput,
    [string]$WorkingDirectory = $project) {
    $info = [Diagnostics.ProcessStartInfo]::new($File, $Arguments)
    $info.WorkingDirectory = $WorkingDirectory
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $CaptureOutput.IsPresent
    $info.RedirectStandardError = $CaptureOutput.IsPresent
    foreach ($name in @($info.EnvironmentVariables.Keys)) {
        if ($name -match '^(SPRING_|DEVDYNAMICS_|SERVER_|MANAGEMENT_|LOGGING_|PORT$|JAVA_TOOL_OPTIONS$|JDK_JAVA_OPTIONS$|_JAVA_OPTIONS$|DEBUG$|TRACE$|GITHUB_TOKEN$)') {
            $info.EnvironmentVariables.Remove($name)
        }
    }
    foreach ($name in $Settings.Keys) {
        $info.EnvironmentVariables[$name] = [string]$Settings[$name]
    }
    $process = [Diagnostics.Process]::Start($info)
    try {
        $job.Attach($process)
    } catch {
        if (-not $process.HasExited) { $process.Kill() }
        $process.Dispose()
        throw
    }
    $process
}

function Read-BackendOutput($State) {
    if ($null -ne $State.NextLine -and $State.NextLine.Wait(200)) {
        $line = $State.NextLine.GetAwaiter().GetResult()
        if ($null -eq $line) {
            $State.NextLine = $null
        } else {
            if ($line -match 'Tomcat started on port (\d+) \(http\)') {
                $State.Port = [int]$Matches[1]
            }
            $State.NextLine = $State.Process.StandardOutput.ReadLineAsync()
        }
    } elseif ($null -eq $State.NextLine) {
        Start-Sleep -Milliseconds 200
    }
}

$credentialPath = Get-LocalCredentialPath
$workspace = Split-Path -Leaf (Split-Path -Parent $credentialPath)
$lock = [Threading.Mutex]::new($false, "Local\DevDynamicsPlatform-$workspace")
$locked = $false
$backend = $builder = $smoke = $frontendBuild = $frontendProcess = $browser = $job = $null

try {
    try {
        $locked = $lock.WaitOne(0)
    } catch [Threading.AbandonedMutexException] {
        $locked = $true
    }
    if (-not $locked) {
        throw 'A dev-local session already owns this checkout. Use that session or stop it before starting another.'
    }
    $job = [DevDynamics.LocalProcessJob]::new()

    $saved = $null
    if ([IO.File]::Exists($credentialPath)) {
        try {
            $saved = Read-LocalCredentials $credentialPath
        } catch {
            if (-not $ImportNeon) { throw }
        }
    }
    $importing = $ImportNeon -or $null -eq $saved
    $connection = if ($importing) { ([string](Get-Clipboard -Raw)).Trim() } else { [string]$saved.Connection }
    $settings = Get-NeonEnvironment $connection
    $adminKey = [string]$saved.AdminKey
    $newKey = -not [regex]::IsMatch($adminKey, '\A[A-Za-z0-9+/]{43}=\z')
    if ($newKey) {
        $adminKey = New-LocalAdminKey
    }
    if ($importing -or $newKey) {
        Save-LocalCredentials $credentialPath @{ Connection = $connection; AdminKey = $adminKey }
    }
    if ($importing -and ([string](Get-Clipboard -Raw)).Trim() -ceq $connection) {
        Set-Clipboard -Value ' '
    }
    $connection = $saved = $null
    $settings.DEVDYNAMICS_ADMIN_KEY = $adminKey
    if ($PromptForGitHubToken) {
        $token = Read-Host 'GitHub token' -AsSecureString
        try {
            $settings.GITHUB_TOKEN = [Net.NetworkCredential]::new('', $token).Password
        } finally {
            $token.Dispose()
        }
    }

    if (-not $env:JAVA_HOME) {
        throw 'Set JAVA_HOME to the Java 21 JDK before running dev-local.ps1.'
    }
    $java = Join-Path $env:JAVA_HOME 'bin\java.exe'
    if (-not (Test-Path -LiteralPath $java -PathType Leaf)) {
        throw 'JAVA_HOME must point to the installed Java 21 JDK.'
    }
    $builder = New-Child $env:ComSpec '/d /c .\mvnw.cmd -B -ntp -q -DskipTests package' @{}
    while (-not $builder.WaitForExit(200)) {}
    if ($builder.ExitCode -ne 0) {
        throw 'Maven Wrapper could not package the backend.'
    }

    $port = $PreferredPort
    $probe = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $port)
    try {
        $probe.ExclusiveAddressUse = $true
        $probe.Start()
    } catch [Net.Sockets.SocketException] {
        $port = 0
        Write-Output "Port $PreferredPort is occupied. The existing process will be left alone."
    } finally {
        $probe.Stop()
    }
    $settings.SERVER_ADDRESS = '127.0.0.1'
    $settings.SERVER_PORT = $port
    $settings.DEVDYNAMICS_SEARCH_ENABLED = 'false'
    $settings.LOGGING_LEVEL_ROOT = 'INFO'
    $backend = New-Child $java '-jar target\devdynamics-platform.jar' $settings -CaptureOutput
    $state = [pscustomobject]@{ Process = $backend; Port = 0; NextLine = $backend.StandardOutput.ReadLineAsync() }
    $null = $backend.StandardError.BaseStream.CopyToAsync([IO.Stream]::Null)

    $timer = [Diagnostics.Stopwatch]::StartNew()
    $ready = $false
    while (-not $backend.HasExited -and $timer.Elapsed.TotalSeconds -lt $StartupTimeoutSeconds) {
        Read-BackendOutput $state
        if (-not $state.Port) { continue }
        $baseUrl = "http://127.0.0.1:$($state.Port)"
        try {
            $health = Invoke-RestMethod "$baseUrl/actuator/health" -TimeoutSec 3
            if ($health.status -ne 'UP') {
                Start-Sleep -Milliseconds 300
                continue
            }
            $null = Invoke-RestMethod "$baseUrl/api/v1/repositories?size=1" -TimeoutSec 3 -Headers @{ 'X-Admin-Key' = $adminKey }
            $ready = -not $backend.HasExited
            if ($ready) { break }
        } catch {
            if ($_.Exception.Response -and [int]$_.Exception.Response.StatusCode -in @(401, 403)) {
                throw 'The backend rejected its supplied admin key. No demo data was written.'
            }
            Start-Sleep -Milliseconds 300
        }
    }
    if (-not $ready) {
        throw 'Spring Boot did not become ready. Check the Neon connection, or copy a fresh connection string and rerun with -ImportNeon.'
    }

    Write-Output "Backend ready at $baseUrl. Running smoke verification."
    $shell = if ($PSVersionTable.PSEdition -eq 'Core') { Join-Path $PSHOME 'pwsh.exe' } else { Join-Path $PSHOME 'powershell.exe' }
    $smokeArgs = "-NoProfile -NonInteractive -File scripts\smoke-local.ps1 -SeedDemo -ExpectedEngine postgresql -Port $($state.Port)"
    $smoke = New-Child $shell $smokeArgs @{ DEVDYNAMICS_ADMIN_KEY = $adminKey } -CaptureOutput
    $smokeOutput = $smoke.StandardOutput.ReadToEndAsync()
    $null = $smoke.StandardError.BaseStream.CopyToAsync([IO.Stream]::Null)
    while (-not $smoke.HasExited) { Read-BackendOutput $state }
    if ($smoke.ExitCode -ne 0 -or $backend.HasExited) {
        throw 'Local smoke verification failed.'
    }
    Write-Output ($smokeOutput.GetAwaiter().GetResult().Trim())
    Write-Output "Local verification passed at $baseUrl."
    if ($Frontend) {
        $frontendDirectory = Join-Path $project 'frontend'
        $node = Get-Command node.exe -All | Select-Object -ExpandProperty Source |
            Where-Object { (& $_ --version) -match '^v24\.' } | Select-Object -First 1
        if (-not $node) { throw 'Make Node.js 24 available before starting the Angular frontend.' }
        if (-not (Test-Path -LiteralPath (Join-Path $frontendDirectory 'node_modules/.bin/ng.cmd'))) {
            $npm = Join-Path (Split-Path $node -Parent) 'npm.cmd'
            $frontendBuild = New-Child $env:ComSpec (('/d /s /c ""{0}" ci --no-audit --no-fund"') -f $npm) @{} -WorkingDirectory $frontendDirectory
            while (-not $frontendBuild.HasExited) { Read-BackendOutput $state }
            if ($frontendBuild.ExitCode -ne 0) { throw 'Angular dependencies could not be installed.' }
            $frontendBuild.Dispose()
            $frontendBuild = $null
        }
        $frontendBuild = New-Child $node 'node_modules/@angular/cli/bin/ng.js build' @{} -WorkingDirectory $frontendDirectory
        while (-not $frontendBuild.HasExited) { Read-BackendOutput $state }
        if ($frontendBuild.ExitCode -ne 0) { throw 'Angular build failed.' }
        $frontendProcess = New-Child $node 'serve.mjs' @{
            DD_BACKEND_PORT = $state.Port; DEVDYNAMICS_ADMIN_KEY = $adminKey
        } -WorkingDirectory $frontendDirectory -CaptureOutput
        $null = $frontendProcess.StandardError.BaseStream.CopyToAsync([IO.Stream]::Null)
        $frontendReady = $frontendProcess.StandardOutput.ReadLineAsync()
        if (-not $frontendReady.Wait(15000) -or $frontendReady.Result -notmatch '^Frontend ready at http://127\.0\.0\.1:\d+$') {
            throw 'The local frontend could not start.'
        }
        Write-Output $frontendReady.Result
        if ($VerifyOnly) {
            $frontendUrl = ($frontendReady.Result -split ' ')[-1]
            $browser = New-Child $node "frontend/verify-browser.mjs $frontendUrl target/local-verification" @{} -CaptureOutput
            $browserOutput = $browser.StandardOutput.ReadToEndAsync()
            $browserErrors = $browser.StandardError.ReadToEndAsync()
            while (-not $browser.HasExited) { Read-BackendOutput $state }
            if ($browser.ExitCode -ne 0) { throw $browserErrors.GetAwaiter().GetResult() }
            Write-Output ($browserOutput.GetAwaiter().GetResult().Trim())
        }
    }
    if (-not $VerifyOnly) {
        Write-Output 'Press Ctrl+C to stop this session.'
        while (-not $backend.HasExited) {
            Read-BackendOutput $state
            if ($frontendProcess -and $frontendProcess.HasExited) { throw 'The local frontend stopped.' }
        }
        throw "The backend stopped with exit code $($backend.ExitCode)."
    }
} finally {
    if ($job) { $job.Dispose() }
    foreach ($child in @($browser, $frontendProcess, $frontendBuild, $smoke, $backend, $builder)) {
        if ($null -ne $child) {
            if (-not $child.HasExited) {
                try { $child.Kill() } catch [InvalidOperationException] {}
                $null = $child.WaitForExit(3000)
            }
            $child.Dispose()
        }
    }
    if ($locked) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
