# ProcessTimer 2.1 — сборка (Java 25, FFM, без внешних библиотек)
# Использование:  .\build.ps1                — только собрать (dist\ProcessTimer)
#                 .\build.ps1 -Install       — собрать и поставить в C:\Apps\ProcessTimer
# Установщик (MSI + exe) собирается отдельно: powershell -File setup\build-setup.ps1
param(
    [switch]$Install,
    [string]$Jdk = 'C:\Program Files\Eclipse Adoptium\jdk-25.0.4.101-hotspot',
    [string]$AppDir = 'C:\Apps\ProcessTimer',
    [string]$Version = '2.1.0'
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$src  = Join-Path $root 'src\ProcessTimer.java'
$build = Join-Path $root 'build'
$input = Join-Path $build 'input'
$runtime = Join-Path $root 'runtime'
$dist = Join-Path $root 'dist'

Write-Host '== javac ==' -ForegroundColor Cyan
if (Test-Path $build) { Get-ChildItem $build -Filter *.class | Remove-Item -Force }
New-Item -ItemType Directory -Force -Path $build, $input | Out-Null
& "$Jdk\bin\javac.exe" -encoding UTF-8 -d $build $src
if ($LASTEXITCODE -ne 0) { throw 'javac упал' }

Write-Host '== jar ==' -ForegroundColor Cyan
& "$Jdk\bin\jar.exe" --create --file (Join-Path $input 'ProcessTimer.jar') --main-class ProcessTimer -C $build .

Write-Host '== jlink ==' -ForegroundColor Cyan
if (Test-Path $runtime) { Remove-Item $runtime -Recurse -Force }
& "$Jdk\bin\jlink.exe" --add-modules java.base,java.desktop --output $runtime `
    --strip-debug --no-header-files --no-man-pages --compress=zip-6
if ($LASTEXITCODE -ne 0) { throw 'jlink упал' }

$icon = Join-Path $root 'icon.ico'
$iconArgs = @()
if (Test-Path $icon) { $iconArgs = @('--icon', $icon) }

Write-Host '== jpackage: app-image ==' -ForegroundColor Cyan
if (Test-Path (Join-Path $dist 'ProcessTimer')) { Remove-Item (Join-Path $dist 'ProcessTimer') -Recurse -Force }
& "$Jdk\bin\jpackage.exe" --type app-image --name ProcessTimer --app-version $Version `
    --input $input --main-jar ProcessTimer.jar --main-class ProcessTimer `
    --runtime-image $runtime --dest $dist @iconArgs `
    --vendor 'ZimSoft' --description 'Process Timer - closes chosen apps when the timer ends' `
    --copyright 'ZimSoft'
if ($LASTEXITCODE -ne 0) { throw 'jpackage упал' }

if ($Install) {
    Write-Host '== установка ==' -ForegroundColor Cyan
    Get-Process ProcessTimer -ErrorAction SilentlyContinue | Stop-Process -Force
    Start-Sleep -Milliseconds 700
    Remove-Item (Join-Path $AppDir 'app'), (Join-Path $AppDir 'runtime') -Recurse -Force -ErrorAction SilentlyContinue
    Copy-Item (Join-Path $dist 'ProcessTimer\*') $AppDir -Recurse -Force
    Write-Host 'Готово. Запуск:' -ForegroundColor Green
    Start-Process (Join-Path $AppDir 'ProcessTimer.exe')
}

Write-Host "Сборка: $dist\ProcessTimer\ProcessTimer.exe" -ForegroundColor Green