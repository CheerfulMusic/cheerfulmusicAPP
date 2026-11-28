#requires -Version 7
[CmdletBinding()]
param([string]$Runtime='D:/it_ai/qf-observability-isolation',[switch]$Services)
$ErrorActionPreference='Stop'
$runtimePath=[IO.Path]::GetFullPath($Runtime)
if($runtimePath -notmatch '(?i)^D:[\\/]'){throw 'An isolated D drive runtime is required.'}
$stateFile=Join-Path $runtimePath 'processes.json'
if(Test-Path -LiteralPath $stateFile){
  foreach($owned in @(Get-Content -LiteralPath $stateFile -Raw | ConvertFrom-Json)){
    if($owned.port -notin @(18081,18082)){throw 'Unexpected test process port.'}
    $process=Get-Process -Id ([int]$owned.id) -ErrorAction SilentlyContinue
    if(!$process -or $process.StartTime.ToUniversalTime().Ticks -ne $owned.started){continue}
    $actual=Get-CimInstance Win32_Process -Filter "ProcessId=$([int]$owned.id)"
    if(!$actual.CommandLine.Contains((Join-Path $runtimePath 'runs')) -or !$actual.CommandLine.Contains("--server.port=$($owned.port)")){throw 'Process identity changed; it was not stopped.'}
    Stop-Process -Id $process.Id
    [void]$process.WaitForExit(10000)
  }
  [IO.File]::WriteAllText($stateFile,'[]')
}
if($Services){
  $root=Split-Path $PSScriptRoot -Parent
  & docker compose --env-file (Join-Path $runtimePath '.env') -f (Join-Path $root 'observability/isolation/compose.yml') stop
  if($LASTEXITCODE -ne 0){throw 'Some isolated services did not stop.'}
}
'Owned test instances stopped; test data retained.'
