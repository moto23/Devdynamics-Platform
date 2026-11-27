function Get-LocalCredentialPath {
    $project = (Get-Item -LiteralPath (Split-Path $PSScriptRoot -Parent)).FullName.ToLowerInvariant()
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $workspace = [BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($project))).Replace('-', '')
    } finally {
        $sha.Dispose()
    }
    $local = [Environment]::GetFolderPath([Environment+SpecialFolder]::LocalApplicationData)
    if ($env:OS -ne 'Windows_NT' -or -not $local) {
        throw 'Local credentials require a Windows user profile with DPAPI.'
    }
    Join-Path $local "DevDynamics-Platform\$workspace\credentials.clixml"
}

function Read-LocalCredentials([string]$Path) {
    try {
        $secret = Import-Clixml -LiteralPath $Path -ErrorAction Stop
        if ($secret -isnot [Security.SecureString]) { throw 'Unexpected credential format.' }
        try {
            [Net.NetworkCredential]::new('', $secret).Password | ConvertFrom-Json -ErrorAction Stop
        } finally {
            $secret.Dispose()
        }
    } catch {
        throw 'The saved local credentials could not be opened. Copy the Neon connection string and rerun with -ImportNeon.'
    }
}

function Save-LocalCredentials([string]$Path, [object]$Credentials) {
    $directory = Split-Path -Parent $Path
    [void][IO.Directory]::CreateDirectory($directory)
    $temporary = Join-Path $directory ([Guid]::NewGuid().ToString() + '.clixml')
    $secret = ConvertTo-SecureString ($Credentials | ConvertTo-Json -Compress) -AsPlainText -Force
    try {
        $secret | Export-Clixml -LiteralPath $temporary -ErrorAction Stop
        if ([IO.File]::Exists($Path)) {
            [IO.File]::Replace($temporary, $Path, [NullString]::Value)
        } else {
            [IO.File]::Move($temporary, $Path)
        }
    } catch {
        throw 'Windows DPAPI could not save the local credentials in the user profile.'
    } finally {
        $secret.Dispose()
        if ([IO.File]::Exists($temporary)) { [IO.File]::Delete($temporary) }
    }
}

function New-LocalAdminKey {
    $bytes = New-Object byte[] 32
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($bytes)
        [Convert]::ToBase64String($bytes)
    } finally {
        $rng.Dispose()
        [Array]::Clear($bytes, 0, $bytes.Length)
    }
}

function Get-NeonEnvironment([string]$Connection) {
    if ($Connection -match '^psql\s+([''"])(postgres(?:ql)?://[^''"\r\n]+)\1$') { $Connection = $Matches[2] }
    $uri = $null
    if (-not [Uri]::TryCreate($Connection, [UriKind]::Absolute, [ref]$uri) -or
        $uri.Scheme -notin @('postgresql', 'postgres') -or
        $uri.Host -notmatch '^[a-z0-9-]+(?:\.[a-z0-9-]+)*\.neon\.tech$' -or
        $uri.Port -notin @(-1, 5432) -or $uri.AbsolutePath -notmatch '^/[^/]+$' -or $uri.Fragment) {
        throw 'Copy the independent Neon PostgreSQL URL or its quoted psql command and rerun with -ImportNeon.'
    }
    $pair = $uri.UserInfo -split ':', 2
    if ($pair.Count -ne 2 -or -not $pair[0] -or -not $pair[1]) {
        throw 'The Neon URL must include a database username and password.'
    }
    $username = [Uri]::UnescapeDataString($pair[0])
    $password = [Uri]::UnescapeDataString($pair[1])
    if ($username -match '[\x00-\x1f\x7f]' -or $password -match '[\x00-\x1f\x7f]') {
        throw 'The Neon credentials contain invalid control characters.'
    }
    @{
        SPRING_DATASOURCE_URL = "jdbc:postgresql://$($uri.Host):5432$($uri.AbsolutePath)?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory&channelBinding=require"
        SPRING_DATASOURCE_USERNAME = $username
        SPRING_DATASOURCE_PASSWORD = $password
    }
}

function Get-LocalAdminKey {
    $key = $env:DEVDYNAMICS_ADMIN_KEY
    if (-not [regex]::IsMatch([string]$key, '\A[!-~](?:[ -~]*[!-~])?\z')) {
        $path = Get-LocalCredentialPath
        if ([IO.File]::Exists($path)) { $key = (Read-LocalCredentials $path).AdminKey }
    }
    if (-not [regex]::IsMatch([string]$key, '\A[!-~](?:[ -~]*[!-~])?\z')) {
        throw 'No valid local admin key is available. Run dev-local.ps1.'
    }
    $key
}
