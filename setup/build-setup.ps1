# ProcessTimer — установщик (WiX): сначала MSI (мастер с галочкой автозагрузки), потом exe-обёртка Burn.
# Запуск:  powershell -File setup\build-setup.ps1  [-Version 2.0.0]
param(
    [string]$Version = '2.0.0',
    [string]$Jdk = 'C:\Program Files\Eclipse Adoptium\jdk-25.0.4.101-hotspot'
)

$ErrorActionPreference = 'Stop'
$root   = Split-Path $PSScriptRoot -Parent
$setup  = $PSScriptRoot
$dist   = Join-Path $root 'dist'
$stage  = Join-Path $setup 'stage'
$bin    = Join-Path $setup 'obj'
$wix    = Join-Path $root 'tools\wix'
$image  = Join-Path $dist 'ProcessTimer'

if (-not (Test-Path (Join-Path $image 'ProcessTimer.exe'))) { throw "нет app-image: $image — сначала build.ps1" }
if (-not (Test-Path (Join-Path $wix 'candle.exe'))) { throw "нет WiX: $wix" }
$env:PATH = "$wix;$env:PATH"

Write-Host '== stage ==' -ForegroundColor Cyan
if (Test-Path $stage) { Remove-Item $stage -Recurse -Force }
if (Test-Path $bin)   { Remove-Item $bin -Recurse -Force }
New-Item -ItemType Directory -Force -Path $stage, $bin | Out-Null
Copy-Item (Join-Path $image '*') $stage -Recurse -Force
Copy-Item (Join-Path $setup 'ProcessTimer.vbs') $stage -Force
Copy-Item (Join-Path $root 'icon.ico'), (Join-Path $setup 'license.rtf'), (Join-Path $setup 'bundle.wxs') $bin -Force

Write-Host '== heat ==' -ForegroundColor Cyan
& "$wix\heat.exe" dir $stage -cg AppFiles -dr INSTALLDIR -gg -sfrag -srd -sreg -scom -var var.StageDir `
    -out (Join-Path $bin 'Files.wxs')
if ($LASTEXITCODE -ne 0) { throw 'heat упал' }

Write-Host '== candle / light (msi) ==' -ForegroundColor Cyan
Push-Location $bin
try {
    & "$wix\candle.exe" -nologo -dStageDir="$stage" "-dVersion=$Version" -ext WixUIExtension -arch x64 `
        -out 'main.wixobj' (Join-Path $setup 'main.wxs')
    if ($LASTEXITCODE -ne 0) { throw 'candle (main) упал' }
    & "$wix\candle.exe" -nologo -dStageDir="$stage" "-dVersion=$Version" -arch x64 -out 'Files.wixobj' 'Files.wxs'
    if ($LASTEXITCODE -ne 0) { throw 'candle (msi) упал' }

    & "$wix\light.exe" -nologo -ext WixUIExtension -cultures:ru-ru `
        -sval -out (Join-Path $dist "ProcessTimer-$Version.msi") 'main.wixobj' 'Files.wixobj'
    if ($LASTEXITCODE -ne 0) { throw 'light (msi) упал' }

    Write-Host '== candle / light (exe bundle) ==' -ForegroundColor Cyan
    $msiPath = Join-Path $dist "ProcessTimer-$Version.msi"
    & "$wix\candle.exe" -nologo -ext WixBalExtension `
        "-dMsiPath=$msiPath" "-dVersion=$Version" "-dSetupDir=$setup" `
        -out 'bundle.wixobj' 'bundle.wxs'
    if ($LASTEXITCODE -ne 0) { throw 'candle (bundle) упал' }

    & "$wix\light.exe" -nologo -ext WixBalExtension -sval `
        -out (Join-Path $dist "ProcessTimer-$Version.exe") 'bundle.wixobj'
    if ($LASTEXITCODE -ne 0) { throw 'light (bundle) упал' }
}
finally { Pop-Location }

Get-ChildItem $dist -Filter "ProcessTimer-$Version.*" | ForEach-Object {
    Write-Host "Готово: $($_.FullName)  ($([math]::Round($_.Length/1MB,1)) МБ)" -ForegroundColor Green
}