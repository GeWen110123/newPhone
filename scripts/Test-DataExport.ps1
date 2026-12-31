param([string]$Maven='mvn.cmd')
$ErrorActionPreference='Stop'
$repo=Split-Path -Parent $PSScriptRoot
$validation=Join-Path $repo 'target/data-export-tests'
New-Item -ItemType Directory -Path $validation -Force | Out-Null
[xml]$pom=Get-Content -LiteralPath (Join-Path $repo 'pom.xml') -Raw
$namespace=$pom.DocumentElement.NamespaceURI
foreach($entry in @{sourceDirectory='src/main/java';testSourceDirectory='src/test/java/com/phone/module/export'}.GetEnumerator()) {
    $node=$pom.CreateElement($entry.Key,$namespace);$node.InnerText=Join-Path $repo $entry.Value;$null=$pom.project.build.AppendChild($node)
}
foreach($entry in @{resources=@('resource','src/main/resources');testResources=@('testResource','src/test/resources')}.GetEnumerator()) {
    $container=$pom.CreateElement($entry.Key,$namespace);$resource=$pom.CreateElement($entry.Value[0],$namespace)
    $directory=$pom.CreateElement('directory',$namespace);$directory.InnerText=Join-Path $repo $entry.Value[1]
    $null=$resource.AppendChild($directory);$null=$container.AppendChild($resource);$null=$pom.project.build.AppendChild($container)
}
$generated=Join-Path $validation 'pom.xml';$pom.Save($generated)
& $Maven -B -ntp -f $generated "-Dphone.build.directory=$validation/build" test
if($LASTEXITCODE -ne 0){throw 'Data export tests failed.'}
