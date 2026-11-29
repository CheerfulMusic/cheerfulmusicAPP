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
  & docker compose --env-file (Join-Path $runtimePath '.env') -f (Join-Path $root 'observability/isolation/compose.yml') down
  if($LASTEXITCODE -ne 0){throw 'Some isolated services did not stop.'}
  $storageFile=Join-Path $runtimePath 'storage-devices.json'
  if(Test-Path -LiteralPath $storageFile){
    $storage=@(Get-Content -LiteralPath $storageFile -Raw | ConvertFrom-Json)
    if($storage.Count -eq 4 -and @($storage | Where-Object {$_.distribution -eq 'qf-observation-storage'}).Count -eq 4){
      $install=Join-Path $runtimePath.TrimEnd('\','/') 'linux-vhd'
      $registration=@(Get-ChildItem 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Lxss' | ForEach-Object {Get-ItemProperty $_.PSPath} | Where-Object {$_.DistributionName -eq 'qf-observation-storage'})
      if($registration.Count -ne 1 -or [IO.Path]::GetFullPath(($registration[0].BasePath -replace '^\\\\\?\\','')).TrimEnd('\') -ne $install){throw 'Storage environment identity changed; it was not stopped.'}
      $identifier=$storage[0].filesystemUuid
      if($identifier -notmatch '^[a-f0-9-]{36}$'){throw 'Invalid storage identity.'}
      $scope=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($runtimePath.TrimEnd('\','/').ToLowerInvariant()))).Substring(0,12).ToLowerInvariant()
      $unmount='set -eu; [ "$(findmnt -n -o UUID -T /srv/qf-observation/data)" = "$2" ]; if mountpoint -q "$1"; then umount "$1"; fi'
      $payload=[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($unmount+[char]10))
      $invoke="printf %s '$payload' | base64 -d | sh -s -- '/mnt/wsl/qf-observation-$scope' '$identifier'"
      & wsl.exe -d qf-observation-storage -u root --cd / --exec sh -c $invoke
      if($LASTEXITCODE -ne 0){throw 'Storage unmount could not be confirmed; its environment was kept running.'}
      & wsl.exe --terminate qf-observation-storage | Out-Null
      if($LASTEXITCODE -ne 0){throw 'Owned storage environment did not stop.'}
      $keeperFile=Join-Path $runtimePath 'storage-keeper.json'
      if(Test-Path -LiteralPath $keeperFile){Remove-Item -LiteralPath $keeperFile}
    }
  }
}
'Owned test instances stopped; test data retained.'
