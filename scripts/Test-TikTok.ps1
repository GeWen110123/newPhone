param([string]$Maven = 'mvn.cmd')
$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$validation = Join-Path $repo 'target\tiktok-tests'
New-Item -ItemType Directory -Path $validation -Force | Out-Null
# 已有未提交的 EmulatorCollectionSmokeTest 引用了不存在的构造方法，保持它原样。
# 为本次新增测试生成独立 POM，仅隔离 testSourceDirectory，生产源码/依赖仍来自原项目。
[xml]$pom = Get-Content -LiteralPath (Join-Path $repo 'pom.xml') -Raw
$ns = $pom.DocumentElement.NamespaceURI
$build = $pom.project.build
foreach ($entry in @{sourceDirectory=(Join-Path $repo 'src\main\java');testSourceDirectory=(Join-Path $repo 'src\test\java\com\phone\tiktok')}.GetEnumerator()) {
    $element = $pom.CreateElement($entry.Key, $ns)
    $element.InnerText = $entry.Value
    $null = $build.AppendChild($element)
}
$resources = $pom.CreateElement('resources', $ns)
$resource = $pom.CreateElement('resource', $ns)
$directory = $pom.CreateElement('directory', $ns)
$directory.InnerText = Join-Path $repo 'src\main\resources'
$null = $resource.AppendChild($directory)
$null = $resources.AppendChild($resource)
$null = $build.AppendChild($resources)
$generated = Join-Path $validation 'pom.xml'
$pom.Save($generated)
& $Maven -B -ntp -f $generated "-Dphone.build.directory=$validation\build" test
if ($LASTEXITCODE -ne 0) { throw 'TikTok isolated tests failed.' }
