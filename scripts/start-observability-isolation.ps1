#requires -Version 7
[CmdletBinding()]
param([switch]$Build,[switch]$PrepareOnly,[string]$Runtime='D:/it_ai/qf-observability-isolation',[ValidateSet('none','a','b')][string]$Baseline='none')
$ErrorActionPreference='Stop'
$root=Split-Path $PSScriptRoot -Parent
if([IO.Path]::GetFullPath($root) -notmatch '(?i)^D:[\\/]'){throw 'Run the isolation stack from a D drive worktree so builds and caches stay on D.'}
$runtimePath=[IO.Path]::GetFullPath($Runtime)
if($runtimePath -notmatch '(?i)^D:[\\/]') {throw 'Isolation runtime and build data must stay on D drive.'}
New-Item -ItemType Directory -Force -Path $runtimePath | Out-Null
$settingsFile=Join-Path $runtimePath 'settings.json'
if(!(Test-Path -LiteralPath $settingsFile)){
  $settings=@{password=[Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24));rootPassword=[Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24));viewer=[guid]::NewGuid().ToString();session=[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(32)).TrimEnd('=').Replace('+','-').Replace('/','_')}
  [IO.File]::WriteAllText($settingsFile,($settings | ConvertTo-Json))
}
$settings=Get-Content -LiteralPath $settingsFile -Raw | ConvertFrom-Json
$compose=Join-Path $root 'observability/isolation/compose.yml'
$environmentFile=Join-Path $runtimePath '.env'
[IO.File]::WriteAllText($environmentFile,"QF_OBSERVABILITY_DATA=$($runtimePath.Replace('\','/'))`nQF_ISOLATION_PASSWORD=$($settings.password)`nQF_ISOLATION_ROOT_PASSWORD=$($settings.rootPassword)`n")
if($PrepareOnly){'Private isolation configuration prepared; no services started.';return}
$diskState=Join-Path $runtimePath 'storage-devices.json'
$previousDisks=if(Test-Path -LiteralPath $diskState){@(Get-Content -LiteralPath $diskState -Raw | ConvertFrom-Json)}else{@()}
$disks=& (Join-Path $PSScriptRoot 'prepare-observability-storage.ps1') -Runtime $runtimePath
if($disks -isnot [hashtable]){throw 'Independent Linux observation storage is unavailable.'}
foreach($key in $disks.Keys){[IO.File]::AppendAllText($environmentFile,"$key=$($disks[$key])`n")}
$changedDisk=@($previousDisks | Where-Object {$_.volume -notin @($disks.Values)}).Count -gt 0
$configurationFiles=@('compose.yml','collector.yml','pipelines.yml','data-prepper.yml','prometheus.yml')
$configurationHash=(@($configurationFiles | ForEach-Object {(Get-FileHash -LiteralPath (Join-Path $root "observability/isolation/$_") -Algorithm SHA256).Hash}) -join ':')
$configurationState=Join-Path $runtimePath 'docker-config.sha256'
$changedConfiguration=!(Test-Path -LiteralPath $configurationState) -or [IO.File]::ReadAllText($configurationState) -ne $configurationHash
$composeArguments=@('compose','--env-file',$environmentFile,'-f',$compose,'up','--detach','--pull','never')
if($changedDisk -or $changedConfiguration){$composeArguments+='--force-recreate'}
& docker @composeArguments
if($LASTEXITCODE -ne 0){throw 'Isolation services did not start.'}
[IO.File]::WriteAllText($configurationState,$configurationHash)
$stateFile=Join-Path $runtimePath 'processes.json'
$previous=if(Test-Path -LiteralPath $stateFile){@(Get-Content $stateFile -Raw | ConvertFrom-Json)}else{@()}
foreach($owned in $previous){$process=Get-Process -Id $owned.id -ErrorAction SilentlyContinue;if($process -and $process.StartTime.ToUniversalTime().Ticks -eq $owned.started){Stop-Process -Id $process.Id;[void]$process.WaitForExit(10000)}}
if($Build){Push-Location (Join-Path $root 'Qingfeng_AI_Music');try{& mvn -pl 'qf-server,qf-observability-agent' -am '-DskipTests' clean package;if($LASTEXITCODE -ne 0){throw 'Build failed'}}finally{Pop-Location}}
$jar=Join-Path $root 'Qingfeng_AI_Music/qf-server/target/qf-server-0.1.0-SNAPSHOT.jar'
$extension=Join-Path $root 'Qingfeng_AI_Music/qf-observability-agent/target/qf-observability-agent-0.1.0-SNAPSHOT.jar'
$agent=Join-Path $root '.cache/observability/opentelemetry-javaagent-2.23.0.jar'
if(!(Test-Path -LiteralPath $agent)){& (Join-Path $PSScriptRoot 'prepare-observability-agent.ps1') -Destination $agent | Out-Null}
foreach($file in @($jar,$extension,$agent)){if(!(Test-Path -LiteralPath $file)){throw "Missing artifact $file"}}
$expected='b23e5ab7f5fb4f58826c6d2c31ea637825c7190652a9d47d86692e37e615a0d5'
if((Get-FileHash -LiteralPath $agent -Algorithm SHA256).Hash.ToLowerInvariant() -ne $expected){throw 'Agent checksum mismatch.'}
$javaHomeLine=(& java -XshowSettings:properties -version 2>&1 | Select-String '^\s*java.home = ' | Select-Object -First 1).ToString()
$toolchainHome=($javaHomeLine -replace '^\s*java.home = ','').Trim()
$java=Join-Path $toolchainHome 'bin/java.exe'
if(!(Test-Path -LiteralPath $java)){throw 'Unable to resolve the actual Java executable.'}
$runFolder=Join-Path $runtimePath ('runs/'+[DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Path $runFolder -Force | Out-Null
Copy-Item -LiteralPath $jar -Destination (Join-Path $runFolder 'application.jar')
Copy-Item -LiteralPath $extension -Destination (Join-Path $runFolder 'extension.jar')
Copy-Item -LiteralPath (Join-Path $root 'observability/agent.properties') -Destination (Join-Path $runFolder 'agent.properties')
$jar=Join-Path $runFolder 'application.jar'
$extension=Join-Path $runFolder 'extension.jar'
$processes=@()
$artifactHashes=@{}
foreach($item in @{'application'=$jar;'extension'=$extension;'agent-config'=(Join-Path $runFolder 'agent.properties')}.GetEnumerator()){$artifactHashes[$item.Key]=(Get-FileHash -LiteralPath $item.Value -Algorithm SHA256).Hash.ToLowerInvariant()}
$deployment=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes((@($artifactHashes.Keys | Sort-Object | ForEach-Object {$artifactHashes[$_]}) -join ':')))).ToLowerInvariant()
$sourceVersion='obs-'+$deployment.Substring(0,12)
[IO.File]::WriteAllText((Join-Path $runFolder 'artifacts.json'),(@{version=$sourceVersion;hashes=$artifactHashes;workspaceHead=(& git -C $root rev-parse HEAD).Trim()} | ConvertTo-Json))
foreach($instance in @('a','b')){
  $port=if($instance -eq 'a'){18081}else{18082}
  $properties=Join-Path $runtimePath "app-$instance.properties"
  [IO.File]::WriteAllText($properties,"spring.datasource.url=jdbc:mysql://127.0.0.1:13361/qf_observability_isolation?useSSL=false&allowPublicKeyRetrieval=true&connectionTimeZone=UTC`nspring.datasource.username=qf_isolation`nspring.datasource.password=$($settings.password)`nqingfeng.tracing.viewer-creator-ids=$($settings.viewer)`n")
  $javaArguments=@("-javaagent:$agent","-Dotel.javaagent.extensions=$extension","-Dotel.javaagent.configuration-file=$(Join-Path $runFolder 'agent.properties')",'-Dotel.service.name=qingfeng-isolation',"-Dotel.resource.attributes=service.instance.id=$instance,service.version=$sourceVersion,deployment.environment.name=isolation",'-Dotel.exporter.otlp.endpoint=http://127.0.0.1:14317','-Dotel.exporter.otlp.protocol=grpc','-jar',$jar,'--spring.profiles.active=mysql,observability-isolation',"--spring.config.additional-location=$(([uri]$properties).AbsoluteUri)","--server.port=$port")
  if($instance -eq $Baseline){$javaArguments=@('-jar',$jar,'--spring.profiles.active=mysql,observability-isolation',"--spring.config.additional-location=$(([uri]$properties).AbsoluteUri)","--server.port=$port",'--qingfeng.observability.enabled=false')}
  $javaArguments=@('-Xms96m','-Xmx384m','-XX:ActiveProcessorCount=4')+$javaArguments
  $saved=@{}
  try{
    foreach($item in Get-ChildItem Env: | Where-Object {$_.Name -match '^(SPRING[_.]|MYSQL_|QINGFENG[_.]|OTEL_)|^(JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|_JAVA_OPTIONS)$'}){$saved[$item.Name]=$item.Value;[Environment]::SetEnvironmentVariable($item.Name,$null,'Process')}
    $quoted=@($javaArguments | ForEach-Object {'"'+$_+'"'})
    $child=Start-Process -FilePath $java -ArgumentList $quoted -WorkingDirectory $runtimePath -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $runtimePath "$instance.out.log") -RedirectStandardError (Join-Path $runtimePath "$instance.err.log")
  }finally{foreach($key in $saved.Keys){[Environment]::SetEnvironmentVariable($key,$saved[$key],'Process')}}
  $processes+=@{id=$child.Id;started=$child.StartTime.ToUniversalTime().Ticks;port=$port;instance=$instance}
  [IO.File]::WriteAllText($stateFile,($processes | ConvertTo-Json))
  $until=[DateTime]::UtcNow.AddMinutes(2)
  do{
    $child.Refresh()
    if($child.HasExited){throw "Isolation instance $instance exited. See runtime logs."}
    try{$up=(Invoke-RestMethod "http://127.0.0.1:$port/actuator/health" -TimeoutSec 2).status -eq 'UP';if($up){$up=@(Get-NetTCPConnection -LocalPort $port -State Listen | Where-Object {$_.LocalAddress -eq '127.0.0.1' -and $_.OwningProcess -eq $child.Id}).Count -eq 1}}catch{$up=$false}
    if(!$up){Start-Sleep -Milliseconds 500}
  }while(!$up -and [DateTime]::UtcNow -lt $until)
  if(!$up){throw "Isolation instance $instance did not become healthy."}
}
$hash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($settings.session))).ToLowerInvariant()
$seed="INSERT IGNORE INTO creator(id,created_at) VALUES ('$($settings.viewer)',CURRENT_TIMESTAMP); INSERT INTO creator_session(token_hash,creator_id,expires_at) VALUES ('$hash','$($settings.viewer)',TIMESTAMPADD(DAY,1,CURRENT_TIMESTAMP)) ON DUPLICATE KEY UPDATE expires_at=TIMESTAMPADD(DAY,1,CURRENT_TIMESTAMP);"
$seed | & docker compose --env-file $environmentFile -f $compose exec -T business-db sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot qf_observability_isolation'
if($LASTEXITCODE -ne 0){throw 'Isolation viewer setup failed.'}
'Isolation instances are healthy on 127.0.0.1:18081 and 127.0.0.1:18082.'
