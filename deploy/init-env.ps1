<#
Creates deploy\.env for deploy\compose.yaml from deploy\.env.example, with new random secrets: the two
PostgreSQL passwords, the JWT signing key and the Redis password. Prints none of them.

  .\deploy\init-env.ps1 [-Path <file>]        (default: deploy\.env)

Never overwrites an existing file: a database keeps the passwords it was created with, so new ones would
lock the backend out of an existing deployment (docs/deployment.md explains how to start over).
Works in Windows PowerShell 5.1 and PowerShell 7.
#>
param([string]$Path = (Join-Path $PSScriptRoot '.env'))
$ErrorActionPreference = 'Stop'

if (-not [IO.Path]::IsPathRooted($Path)) {
    $Path = Join-Path (Get-Location).Path $Path
}
if (Test-Path -LiteralPath $Path) {
    Write-Error "init-env: $Path exists already and was left unchanged."
}

# Random bytes from the operating system's cryptographic generator.
$generator = [System.Security.Cryptography.RandomNumberGenerator]::Create()
function New-RandomBytes([int]$Count) {
    $bytes = New-Object byte[] $Count
    $generator.GetBytes($bytes)
    return , $bytes
}
function New-RandomHex([int]$Count) {
    $bytes = New-RandomBytes $Count
    return (($bytes | ForEach-Object { $_.ToString('x2') }) -join '')
}
$secrets = @{
    'POSTGRES_PASSWORD'        = New-RandomHex 32
    'STUDYROOM_DB_PASSWORD'    = New-RandomHex 32
    'STUDYROOM_JWT_SECRET'     = [Convert]::ToBase64String((New-RandomBytes 48))
    'STUDYROOM_REDIS_PASSWORD' = New-RandomHex 32
}
$generator.Dispose()

$filled = @{}
$lines = foreach ($line in [IO.File]::ReadAllLines((Join-Path $PSScriptRoot '.env.example'))) {
    if ($line -match '^([A-Z_]+)=$' -and $secrets.ContainsKey($Matches[1])) {
        $filled[$Matches[1]] = $true
        $line + $secrets[$Matches[1]]
    } else {
        $line
    }
}
foreach ($name in $secrets.Keys) {
    if (-not $filled.ContainsKey($name)) {
        Write-Error "init-env: no line '$name=' to fill in; is deploy\.env.example intact?"
    }
}

# UTF-8 without a byte-order mark and with LF line endings, as Docker Compose reads it on every platform.
[IO.File]::WriteAllText($Path, (($lines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding $false))
Write-Host "init-env: created $Path with new random secrets (not shown)."
