#requires -Version 7
[CmdletBinding()]
param([string]$Destination='D:/it_ai/qf-observability-tools/opentelemetry-javaagent-2.23.0.jar')
$ErrorActionPreference='Stop'
$target=[IO.Path]::GetFullPath($Destination)
if($target -notmatch '(?i)^D:[\\/]'){throw 'The agent cache must stay on D drive.'}
$expected='b23e5ab7f5fb4f58826c6d2c31ea637825c7190652a9d47d86692e37e615a0d5'
if(Test-Path -LiteralPath $target){
  if((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash.ToLowerInvariant() -ne $expected){throw 'Existing agent checksum mismatch; the file was preserved.'}
  return $target
}
New-Item -ItemType Directory -Force -Path (Split-Path $target -Parent) | Out-Null
$temporary=$target+'.download-'+[guid]::NewGuid().ToString('N')
Invoke-WebRequest 'https://repo.maven.apache.org/maven2/io/opentelemetry/javaagent/opentelemetry-javaagent/2.23.0/opentelemetry-javaagent-2.23.0.jar' -OutFile $temporary
if((Get-FileHash -LiteralPath $temporary -Algorithm SHA256).Hash.ToLowerInvariant() -ne $expected){throw 'Downloaded agent checksum mismatch; it will not be used.'}
Move-Item -LiteralPath $temporary -Destination $target
$target
