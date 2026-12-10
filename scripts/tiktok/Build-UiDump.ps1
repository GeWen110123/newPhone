param([string]$JavaHome = $env:JAVA_HOME)
$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
if (!$JavaHome) { $JavaHome = 'C:\Program Files\Java\jdk-21' }
$build = Join-Path $repo 'target\tiktok-tools\android-build'
New-Item -ItemType Directory -Path $build -Force | Out-Null
$platform = Join-Path $build 'platform-28.zip'
$android = Join-Path $build 'android.jar'
$r8 = Join-Path $build 'r8-8.3.37.jar'
if (!(Test-Path $android)) {
    if (!(Test-Path $platform)) { Invoke-WebRequest 'https://dl.google.com/android/repository/platform-28_r06.zip' -OutFile $platform }
    $zip = [IO.Compression.ZipFile]::OpenRead($platform)
    try {
        $entry = $zip.Entries | Where-Object FullName -Match '^[^/]+/android.jar$' | Select-Object -First 1
        if (!$entry) { throw 'Android SDK platform archive has no android.jar.' }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $android, $true)
    } finally { $zip.Dispose() }
}
if (!(Test-Path $r8)) { Invoke-WebRequest 'https://dl.google.com/dl/android/maven2/com/android/tools/r8/8.3.37/r8-8.3.37.jar' -OutFile $r8 }
$classes = Join-Path $build 'classes'
$resources = Join-Path $repo 'src\main\resources\tiktok'
New-Item -ItemType Directory -Path $classes,$resources -Force | Out-Null
& (Join-Path $JavaHome 'bin\javac.exe') --release 8 -encoding UTF-8 -cp $android -d $classes (Join-Path $PSScriptRoot 'android\UiDump.java')
if ($LASTEXITCODE -ne 0) { throw 'TikTok Android helper compile failed.' }
$inputJar = Join-Path $build 'ui-classes.jar'
& (Join-Path $JavaHome 'bin\jar.exe') --create --file $inputJar -C $classes .
if ($LASTEXITCODE -ne 0) { throw 'TikTok Android helper packaging failed.' }
& (Join-Path $JavaHome 'bin\java.exe') -cp $r8 com.android.tools.r8.D8 --min-api 28 --lib $android --output (Join-Path $resources 'tiktok-ui-dump.jar') $inputJar
if ($LASTEXITCODE -ne 0) { throw 'TikTok Android helper dex conversion failed.' }
Write-Host 'Built src/main/resources/tiktok/tiktok-ui-dump.jar (no APK installation).'
