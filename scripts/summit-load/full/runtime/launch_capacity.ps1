[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string]$Python,
    [Parameter(Mandatory)] [string]$Spec,
    [Parameter(Mandatory)] [ValidatePattern('^[0-9a-fA-F]{64}$')] [string]$SpecSha256,
    [string]$ActorPath,
    [switch]$Execute
)

$ErrorActionPreference = 'Stop'
$script = Join-Path $PSScriptRoot 'run_capacity.py'
$python = (Get-Item -LiteralPath $Python).FullName
$spec = (Get-Item -LiteralPath $Spec).FullName
$specSha = $SpecSha256.ToLowerInvariant()
if ((Get-FileHash -LiteralPath $spec -Algorithm SHA256).Hash.ToLowerInvariant() -ne $specSha) {
    throw 'CAPACITY_SPEC_SHA_MISMATCH'
}
$arguments = @('-B', $script, '--spec', $spec, '--spec-sha256', $specSha)
& $python @arguments
if ($LASTEXITCODE -ne 0 -or -not $Execute) { exit $LASTEXITCODE }
if ($env:OS -ne 'Windows_NT' -or [string]::IsNullOrWhiteSpace($ActorPath)) {
    throw 'WINDOWS_EXECUTION_NEEDS_PRIVATE_ACTOR_FILE'
}
$actorPath = (Get-Item -LiteralPath $ActorPath).FullName

$mapping = @{
    'execution-api' = 'QF_TEST_API_A_DB_PASSWORD'
    'execution-api-b' = 'QF_TEST_API_B_DB_PASSWORD'
    'execution-worker' = 'QF_TEST_WORKER_B_DB_PASSWORD'
}
$loaded = @{}
$original = @{}
$oldBytecode = [Environment]::GetEnvironmentVariable('PYTHONDONTWRITEBYTECODE','Process')
$exitCode = 1
$phase = 'INPUTS'
try {
    if (-not (Test-Path -LiteralPath $actorPath -PathType Leaf) -or
        -not (Test-Path -LiteralPath $python -PathType Leaf) -or
        -not (Test-Path -LiteralPath $script -PathType Leaf) -or
        -not (Test-Path -LiteralPath $spec -PathType Leaf)) { throw 'REQUIRED_PRIVATE_INPUT_MISSING' }
    $phase = 'DPAPI_RECORDS'
    $actors = @(Get-Content -LiteralPath $actorPath -Raw | ConvertFrom-Json)
    if ($actors.Count -ne 3 -or @($actors.kind | Select-Object -Unique).Count -ne 3) { throw 'ACTOR_SET_INVALID' }
    foreach ($actor in $actors) {
        $phase = 'DPAPI_CONVERT_' + [string]$actor.kind
        if (-not $mapping.ContainsKey([string]$actor.kind) -or -not $actor.passwordDpapi) { throw 'DPAPI_RECORD_INVALID' }
        $secure = ConvertTo-SecureString -String $actor.passwordDpapi
        $phase = 'DPAPI_BSTR_' + [string]$actor.kind
        $pointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
        try { $plain = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($pointer) }
        finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($pointer) }
        $phase = 'ACTOR_VALIDATE_' + [string]$actor.kind
        $badCharacter = @($plain.ToCharArray() | Where-Object { [int]$_ -lt 33 -or [int]$_ -gt 126 }).Count -gt 0
        if ($plain.Length -lt 16 -or $plain.Length -gt 192 -or $badCharacter) { throw 'DECRYPTED_ACTOR_VALUE_INVALID' }
        $name = $mapping[[string]$actor.kind]
        if ($loaded.ContainsKey($name)) { throw 'DUPLICATE_ACTOR_ENV' }
        $original[$name] = [Environment]::GetEnvironmentVariable($name, "Process")
        $loaded[$name] = $plain
        [Environment]::SetEnvironmentVariable($name, $plain, 'Process')
        $plain = $null
    }
    if ($loaded.Count -ne 3) { throw 'ACTOR_ENV_SET_INCOMPLETE' }
    $phase = 'CAPACITY_RUN'
    $env:PYTHONDONTWRITEBYTECODE = '1'
    $arguments += '--execute'
    & $python @arguments
    $exitCode = $LASTEXITCODE
}
catch {
    [Console]::Error.WriteLine('CAPACITY_LAUNCHER_FAILED=' + $phase + ':' + $_.Exception.GetType().Name)
    $exitCode = 1
}
finally {
    foreach ($name in $original.Keys) { [Environment]::SetEnvironmentVariable($name, $original[$name], 'Process') }
    foreach ($key in @($loaded.Keys)) { $loaded[$key] = $null }
    $loaded.Clear()
    [Environment]::SetEnvironmentVariable('PYTHONDONTWRITEBYTECODE', $oldBytecode, 'Process')
}
exit $exitCode
