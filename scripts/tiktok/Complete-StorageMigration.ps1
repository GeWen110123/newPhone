param([Parameter(Mandatory=$true)][string]$ReportDirectory,[int]$CollectorPid=0)
$ErrorActionPreference='Stop'
$repo=Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$report=(Resolve-Path -LiteralPath $ReportDirectory).Path
$result=Get-Content -LiteralPath (Join-Path $report 'report.json') -Raw | ConvertFrom-Json
if($result.mode -ne 'applied' -or $result.unresolvedReferences -ne 0 -or $result.missingReferences -ne 0){throw 'Apply and verify database migration before cleaning file aliases.'}
if($CollectorPid -gt 0 -and (Get-Process -Id $CollectorPid -ErrorAction SilentlyContinue)){throw 'The collector is still running.'}
$root=[IO.Path]::GetFullPath($result.root).TrimEnd('\')
if((Split-Path -Leaf $root) -ne 'tiktok'){throw 'Unexpected output root.'}
$archive=[IO.Path]::GetFullPath((Join-Path $repo ('target/tiktok-storage-archive/'+[DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())))
function Assert-Within([string]$Path,[string[]]$Roots){
    $absolute=[IO.Path]::GetFullPath($Path)
    foreach($allowed in $Roots){if($absolute.StartsWith($allowed.TrimEnd('\')+'\',[StringComparison]::OrdinalIgnoreCase)){return $absolute}}
    throw "Path is outside the intended roots: $absolute"
}
function Ensure-Directory([string]$Directory){New-Item -ItemType Directory -Path $Directory -Force | Out-Null}
$removed=0;$archived=0
$files=Get-Content -LiteralPath (Join-Path $report 'path-map.json') -Raw | ConvertFrom-Json
foreach($entry in $files){
    $source=Assert-Within $entry.source @($root)
    $target=Assert-Within $entry.target @($root)
    if($source -eq $target){throw 'Source and destination are the same.'}
    if(!(Test-Path -LiteralPath $target -PathType Leaf)){throw "Missing migrated file: $target"}
    if((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash.ToLowerInvariant() -ne $entry.targetSha256){throw "Changed migrated file: $target"}
    if(Test-Path -LiteralPath $source -PathType Leaf){
        if((Get-FileHash -LiteralPath $source -Algorithm SHA256).Hash.ToLowerInvariant() -ne $entry.sourceSha256){throw "Source changed after migration: $source"}
        Remove-Item -LiteralPath $source
        $removed++
    }
}
# Unreferenced generated test files are archived, never mixed into the latest sample folders.
foreach($file in Get-ChildItem -LiteralPath $root -File){
    if($file.Name -notmatch '^(profile_|commenter_|avatar_|\d{10,30}_).+\.(png|mp4|json|log|txt)$'){continue}
    $source=Assert-Within $file.FullName @($root)
    $destination=Assert-Within (Join-Path $archive ('flat/'+$file.Name)) @($archive)
    Ensure-Directory (Split-Path -Parent $destination)
    Move-Item -LiteralPath $source -Destination $destination
    $archived++
}
function Move-Tree([string]$Source,[string]$Destination){
    $sourcePath=Assert-Within $Source @($root)
    $destinationPath=Assert-Within $Destination @($root,$archive)
    $item=Get-Item -LiteralPath $sourcePath
    if(($item.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0){throw "Refusing to move a reparse point: $sourcePath"}
    Ensure-Directory (Split-Path -Parent $destinationPath)
    if(!(Test-Path -LiteralPath $destinationPath)){Move-Item -LiteralPath $sourcePath -Destination $destinationPath;return}
    foreach($child in Get-ChildItem -LiteralPath $sourcePath -Force){
        $next=Assert-Within (Join-Path $destinationPath $child.Name) @($root,$archive)
        if($child.PSIsContainer){Move-Tree $child.FullName $next}
        elseif(!(Test-Path -LiteralPath $next)){Move-Item -LiteralPath $child.FullName -Destination $next}
        elseif((Get-FileHash -LiteralPath $child.FullName).Hash -eq (Get-FileHash -LiteralPath $next).Hash){Remove-Item -LiteralPath $child.FullName}
        else{throw "Directory merge collision: $next"}
    }
    if(!(Get-ChildItem -LiteralPath $sourcePath -Force | Select-Object -First 1)){Remove-Item -LiteralPath $sourcePath}
}
foreach($name in @('runs','failures','trace')){
    $source=Join-Path $root $name
    if(Test-Path -LiteralPath $source -PathType Container){Move-Tree $source (Join-Path $root ('videosDir/'+$name))}
}
$legacy=Join-Path $root 'yua_mikami'
if(Test-Path -LiteralPath $legacy -PathType Container){Move-Tree $legacy (Join-Path $archive 'legacy-yua_mikami')}
$summary=[ordered]@{root=$root;aliasesRemoved=$removed;oldTestFilesArchived=$archived;archive=$archive;directories=@((Get-ChildItem -LiteralPath $root -Directory).Name)}
$summary | ConvertTo-Json -Depth 5 | Set-Content -LiteralPath (Join-Path $report 'cleanup-report.json') -Encoding UTF8
$summary | ConvertTo-Json -Depth 5
