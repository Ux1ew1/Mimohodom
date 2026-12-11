$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$jdk = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { (Get-ChildItem "$root/.tools/jdk" -Directory | Select-Object -First 1).FullName }
$json = "$root/.tools/json.jar"
if (-not (Test-Path $json)) { throw 'Missing .tools/json.jar (same dependency as test-polza.ps1)' }
$out = "$root/.tools/chat-blocks-tests"
New-Item -ItemType Directory -Force $out | Out-Null
& "$jdk/bin/javac.exe" -encoding UTF-8 -cp $json -d $out "$root/app/src/main/java/app/fastnotes/ChatBlocks.java" "$root/tests/ChatBlocksTest.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
& "$jdk/bin/java.exe" -cp "$out;$json" app.fastnotes.ChatBlocksTest
exit $LASTEXITCODE
