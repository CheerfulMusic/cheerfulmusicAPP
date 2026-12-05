#requires -Version 7
[CmdletBinding()]
param([string]$Destination='D:/it_ai/qf-observability-tools/opentelemetry-javaagent-2.33.1.jar')
$ErrorActionPreference='Stop'
$target=[IO.Path]::GetFullPath($Destination)
if($target -notmatch '(?i)^D:[\\/]'){throw 'The agent cache must stay on D drive.'}
$expected='e43a270df53c6f423e0ab157be9c27ccc01d5dc3232e162fe54777573db2f149'
if(Test-Path -LiteralPath $target){
  if((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash.ToLowerInvariant() -ne $expected){throw 'Existing agent checksum mismatch; the file was preserved.'}
  return $target
}
New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
$temporary=$target+'.download-'+[guid]::NewGuid().ToString('N')
Invoke-WebRequest 'https://repo.maven.apache.org/maven2/io/opentelemetry/javaagent/opentelemetry-javaagent/2.33.1/opentelemetry-javaagent-2.33.1.jar' -OutFile $temporary
if((Get-FileHash -LiteralPath $temporary -Algorithm SHA256).Hash.ToLowerInvariant() -ne $expected){throw 'Downloaded agent checksum mismatch; it will not be used.'}
Move-Item -LiteralPath $temporary -Destination $target
$target
