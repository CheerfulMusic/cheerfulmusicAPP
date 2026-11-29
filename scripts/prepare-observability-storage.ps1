#requires -Version 7
[CmdletBinding()]
param([string]$Runtime='D:/it_ai/qf-observability-isolation')
$ErrorActionPreference='Stop'
$directory=[IO.Path]::GetFullPath($Runtime).TrimEnd('\','/')
if($directory -notmatch '(?i)^D:[\\/]'){throw 'Observation storage must stay on D drive.'}
New-Item -ItemType Directory -Force -Path $directory | Out-Null
$ancestor=Get-Item -LiteralPath $directory -Force
while($ancestor){
  if($ancestor.Attributes -band [IO.FileAttributes]::ReparsePoint){throw 'Linked observation storage directories are not permitted.'}
  $ancestor=$ancestor.Parent
}
$distro='qf-observation-storage'
$install=Join-Path $directory 'linux-vhd'
$log=Join-Path $directory 'storage-prepare.log'
$registration=@(Get-ChildItem 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Lxss' | ForEach-Object {Get-ItemProperty $_.PSPath} | Where-Object {$_.DistributionName -eq $distro})
if($registration.Count -gt 1){throw 'Ambiguous observation storage registration.'}
if(!$registration.Count){
  # Export the already pinned, cached image. The new WSL virtual disk is created directly on D.
  $archive=Join-Path $directory 'storage-rootfs-no-drives-v1.tar'
  if(!(Test-Path -LiteralPath $archive)){
    $container=& docker create --name ('qf-observation-storage-bootstrap-'+[guid]::NewGuid().ToString('N')) --entrypoint sh eclipse-temurin:17.0.18_8-jre 2>> $log
    if($LASTEXITCODE -ne 0){throw 'Storage bootstrap image is unavailable.'}
    try{
      & docker cp (Join-Path $PSScriptRoot '../observability/isolation/storage-wsl.conf') "$($container):/etc/wsl.conf" 2>> $log
      if($LASTEXITCODE -ne 0){throw 'Storage bootstrap configuration failed.'}
      & docker export --output $archive $container 2>> $log
      if($LASTEXITCODE -ne 0){throw 'Storage bootstrap export failed.'}
    }
    finally{& docker rm $container 2>> $log | Out-Null}
  }
  & wsl.exe --import $distro $install $archive --version 2 >> $log 2>&1
  if($LASTEXITCODE -ne 0){throw "Native observation storage import failed; see $log"}
  $registration=@(Get-ChildItem 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Lxss' | ForEach-Object {Get-ItemProperty $_.PSPath} | Where-Object {$_.DistributionName -eq $distro})
}
if($registration.Count -ne 1 -or [IO.Path]::GetFullPath(($registration[0].BasePath -replace '^\\\\\?\\','')).TrimEnd('\') -ne $install){throw 'Observation WSL virtual disk is not in the expected D drive directory.'}
foreach($path in @($install,(Join-Path $install 'ext4.vhdx'))){
  if((Get-Item -LiteralPath $path -Force).Attributes -band [IO.FileAttributes]::ReparsePoint){throw 'Linked WSL virtual disks are not permitted.'}
}
if($registration[0].Version -ne 2){throw 'Native observation storage requires WSL 2.'}
$keeperFile=Join-Path $directory 'storage-keeper.json'
$keeper=$null
if(Test-Path -LiteralPath $keeperFile){
  $record=Get-Content -LiteralPath $keeperFile -Raw | ConvertFrom-Json
  $candidate=Get-Process -Id $record.id -ErrorAction SilentlyContinue
  if($candidate -and $candidate.StartTime.ToUniversalTime().Ticks -eq $record.started){
    $command=(Get-CimInstance Win32_Process -Filter "ProcessId=$($candidate.Id)").CommandLine
    if($candidate.ProcessName -eq 'wsl' -and $command -match '\bqf-observation-storage\b' -and $command -match '\bsleep\s+infinity\b'){$keeper=$candidate}
  }
}
if(!$keeper){
  # Keep the owning distro alive while Docker retains mounts from its filesystem.
  $stamp=[DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss')
  $keeper=Start-Process -FilePath wsl.exe -ArgumentList @('-d',$distro,'-u','root','--cd','/','--exec','sleep','infinity') -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $directory "storage-keeper-$stamp.out.log") -RedirectStandardError (Join-Path $directory "storage-keeper-$stamp.err.log")
  [IO.File]::WriteAllText($keeperFile,(@{id=$keeper.Id;started=$keeper.StartTime.ToUniversalTime().Ticks;distribution=$distro} | ConvertTo-Json))
}
$scope=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($directory.ToLowerInvariant()))).Substring(0,12).ToLowerInvariant()
$initializer=@'
set -eu
scope=$1
case "$scope" in *[!a-f0-9]*|'') exit 2;; esac
root=/srv/qf-observation/data
shared=/mnt/wsl/qf-observation-$scope
[ ! -L "$root" ]
mkdir -p "$root" "$shared"
[ "$(findmnt -n -o FSTYPE -T "$root")" = ext4 ]
identity=$(findmnt -n -o UUID -T "$root")
[ -n "$identity" ]
marker=$root/.qf-observation-uuid
[ ! -L "$marker" ]
if [ -e "$marker" ]; then [ "$(cat "$marker")" = "$identity" ]; else printf '%s\n' "$identity" > "$marker"; fi
filesystem=$(stat -f -c '%i' "$root")
if mountpoint -q "$shared"; then
  [ "$(stat -c '%d:%i' "$root")" = "$(stat -c '%d:%i' "$shared")" ]
else
  mount --bind "$root" "$shared"
fi
for role in db search prom collect; do
  [ ! -L "$root/$role" ]
  mkdir -p "$root/$role"
  printf '%s|%s|%s|%s\n' "$role" "$identity" "/run/desktop/mnt/host/wsl/qf-observation-$scope/$role" "$filesystem"
done
[ ! -L "$root/search/store" ]
mkdir -p "$root/search/store"
chown 1000:1000 "$root/search/store"
'@
$script=Join-Path $directory 'linux-storage-mount.sh'
[IO.File]::WriteAllText($script,$initializer.Replace([string][char]13,'')+[char]10,[Text.UTF8Encoding]::new($false))
$probe=@'
set -eu
[ "$(findmnt -n -o FSTYPE -T /storage)" = ext4 ]
identity=$(cat /storage/.qf-observation-uuid)
[ -n "$identity" ]
filesystem=$(stat -f -c '%i' /storage)
for role in db search prom collect; do
  [ -d "/storage/$role" ] && [ ! -L "/storage/$role" ]
  [ "$(stat -c '%d' "/storage/$role")" = "$(stat -c '%d' /storage)" ]
  printf '%s|%s|%s|%s\n' "$role" "$identity" "/run/desktop/mnt/host/wsl/qf-observation-$OBSERVATION_SCOPE/$role" "$filesystem"
done
'@
# An existing native mount remains valid across app/container restarts. Do not create
# another WSL control session while its active filesystem is already available.
$result=& docker run --rm --pull never --mount "type=bind,source=/run/desktop/mnt/host/wsl/qf-observation-$scope,target=/storage,readonly" --env "OBSERVATION_SCOPE=$scope" --entrypoint sh eclipse-temurin:17.0.18_8-jre -c $probe 2>> $log
if($LASTEXITCODE -ne 0){
  $payload=[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($initializer.Replace([string][char]13,'')+[char]10))
  $invoke="printf %s '$payload' | base64 -d | sh -s -- '$scope'"
  $result=& wsl.exe -d $distro -u root --cd / --exec sh -c $invoke 2>> $log
  if($LASTEXITCODE -ne 0){throw "Native observation storage preparation failed; see $log"}
}
$keys=@{db='QF_OBS_DB_VOLUME';search='QF_OBS_SEARCH_VOLUME';prom='QF_OBS_PROM_VOLUME';collect='QF_OBS_COLLECTOR_VOLUME'}
$environment=@{};$records=@()
foreach($line in $result){
  $parts=$line.Split('|')
  if($parts.Count -ne 4 -or !$keys.ContainsKey($parts[0]) -or $parts[1] -notmatch '^[a-f0-9-]{36}$' -or $parts[2] -notmatch '^/run/desktop/mnt/host/wsl/qf-observation-[a-f0-9]{12}/(db|search|prom|collect)$' -or $parts[3] -notmatch '^[a-f0-9]{1,16}$'){throw 'Unexpected observation disk identity.'}
  $role,$identifier,$device,$filesystem=$parts
  $state=Join-Path $directory 'storage-devices.json'
  if(Test-Path -LiteralPath $state){
    $prior=@(Get-Content -LiteralPath $state -Raw | ConvertFrom-Json | Where-Object {$_.role -eq $role -and $_.distribution -eq $distro})
    if($prior.Count -and $prior[0].filesystemId -and ($prior[0].filesystemUuid -ne $identifier -or $prior[0].filesystemId -ne $filesystem)){throw 'The native observation filesystem identity changed.'}
  }
  $name='qf-observation-native-'+$scope+'-'+$role
  $existing=& docker volume inspect $name 2>> $log
  if($LASTEXITCODE -ne 0){
    & docker volume create --driver local --label 'com.qingfeng.observation.isolation=true' --label "com.qingfeng.observation.filesystem=$identifier" --opt type=none --opt "device=$device" --opt o=bind $name | Out-Null
    if($LASTEXITCODE -ne 0){throw 'Could not register native observation storage.'}
    $existing=& docker volume inspect $name
  }
  $volume=@($existing | ConvertFrom-Json)[0]
  if($volume.Driver -ne 'local' -or $volume.Options.type -ne 'none' -or $volume.Options.device -ne $device -or $volume.Options.o -ne 'bind' -or $volume.Labels.'com.qingfeng.observation.filesystem' -ne $identifier){throw 'Observation volume identity mismatch.'}
  $environment[$keys[$role]]=$name
  $records+=@{role=$role;filesystemUuid=$identifier;filesystemId=$filesystem;device=$device;volume=$name;distribution=$distro;backingFile=(Join-Path $install 'ext4.vhdx')}
}
if($records.Count -ne 4){throw 'Four independent observation directories are required.'}
[IO.File]::WriteAllText((Join-Path $directory 'storage-devices.json'),($records | ConvertTo-Json))
$environment
