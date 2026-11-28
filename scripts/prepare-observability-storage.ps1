#requires -Version 7
[CmdletBinding()]
param([string]$Runtime='D:/it_ai/qf-observability-isolation')
$ErrorActionPreference='Stop'
$directory=[IO.Path]::GetFullPath($Runtime)
if($directory -notmatch '(?i)^D:[\\/]'){throw 'Observation disk images must stay on D drive.'}
New-Item -ItemType Directory -Force -Path $directory | Out-Null
foreach($name in @('db','search','prom','collect')){
  $file=Join-Path $directory "obs-$name.ext4"
  if((Test-Path -LiteralPath $file) -and ((Get-Item -LiteralPath $file -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)){throw 'Linked observation disk images are not permitted.'}
}
$initializer=@'
set -eu
umask 077
for spec in 'db 2G qf-obs-db' 'search 4G qf-obs-search' 'prom 1G qf-obs-prom' 'collect 512M qf-obs-collect'; do
  set -- $spec
  role=$1; size=$2; label=$3; image=/data/obs-$role.ext4
  if [ -L "$image" ]; then exit 2; fi
  if [ ! -e "$image" ]; then
    (set -C; : > "$image")
    truncate -s "$size" "$image"
    mke2fs -q -t ext4 -F -L "$label" "$image" >/dev/null
  fi
  [ "$(blkid -s TYPE -o value "$image")" = ext4 ]
  [ "$(blkid -s LABEL -o value "$image")" = "$label" ]
  identifier=$(blkid -s UUID -o value "$image")
  device=$(losetup --associated "$image" --noheadings --output NAME | head -n 1)
  if [ -z "$device" ]; then device=$(losetup --find --show "$image"); fi
  [ "$(blkid -s UUID -o value "$device")" = "$identifier" ]
  printf '%s|%s|%s\n' "$role" "$identifier" "$device"
done
'@
$script=Join-Path $directory 'linux-storage-init.sh'
[IO.File]::WriteAllText($script,$initializer.Replace("`r`n","`n")+"`n",[Text.UTF8Encoding]::new($false))
$log=Join-Path $directory 'storage-prepare.log'
$result=& docker run --rm --privileged --pull never --mount "type=bind,source=$directory,target=/data" --entrypoint sh eclipse-temurin:17.0.18_8-jre /data/linux-storage-init.sh 2>> $log
if($LASTEXITCODE -ne 0){throw "Linux observation storage preparation failed; see $log"}
$keys=@{db='QF_OBS_DB_VOLUME';search='QF_OBS_SEARCH_VOLUME';prom='QF_OBS_PROM_VOLUME';collect='QF_OBS_COLLECTOR_VOLUME'}
$environment=@{};$records=@()
foreach($line in $result){
  $parts=$line.Split('|')
  if($parts.Count -ne 3 -or !$keys.ContainsKey($parts[0]) -or $parts[1] -notmatch '^[a-f0-9-]{36}$' -or $parts[2] -notmatch '^/dev/loop[0-9]+$'){throw 'Unexpected observation disk identity.'}
  $role,$identifier,$device=$parts
  $name='qf-observation-isolation-'+$role+'-'+$identifier.Replace('-','').Substring(0,12)+'-'+($device -replace '^/dev/','')
  $existing=& docker volume inspect $name 2>> $log
  if($LASTEXITCODE -ne 0){
    & docker volume create --driver local --label 'com.qingfeng.observation.isolation=true' --label "com.qingfeng.observation.filesystem=$identifier" --opt type=ext4 --opt "device=$device" --opt o=rw $name | Out-Null
    if($LASTEXITCODE -ne 0){throw 'Could not register the observation disk.'}
    $existing=& docker volume inspect $name
  }
  $volume=@($existing | ConvertFrom-Json)[0]
  if($volume.Driver -ne 'local' -or $volume.Options.type -ne 'ext4' -or $volume.Options.device -ne $device -or $volume.Labels.'com.qingfeng.observation.filesystem' -ne $identifier){throw 'Observation volume identity mismatch.'}
  if($role -eq 'search'){
    & docker run --rm --pull never --mount "type=volume,source=$name,target=/storage" --entrypoint sh eclipse-temurin:17.0.18_8-jre -c 'mkdir -p /storage/store; chown 1000:1000 /storage/store' 2>> $log
    if($LASTEXITCODE -ne 0){throw 'Search data directory permissions could not be prepared.'}
  }
  $environment[$keys[$role]]=$name
  $records+=@{role=$role;filesystemUuid=$identifier;device=$device;volume=$name;backingFile=(Join-Path $directory "obs-$role.ext4")}
}
if($records.Count -ne 4){throw 'Four independent observation disks are required.'}
[IO.File]::WriteAllText((Join-Path $directory 'storage-devices.json'),($records | ConvertTo-Json))
$environment
