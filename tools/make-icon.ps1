# ProcessTimer — генератор многоразмерного icon.ico (16,24,32,48,64,128,256).
# Запуск: powershell -File tools\make-icon.ps1 [-Out <путь>]
param([string]$Out = (Join-Path (Split-Path $PSScriptRoot -Parent) 'icon.ico'))

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing

$green  = [System.Drawing.Color]::FromArgb(255, 0xFF, 0x9A, 0x3C)   # оранжевый — цвет иконки (exe + трей)
$white  = [System.Drawing.Color]::FromArgb(255, 0xED, 0xF2, 0xF4)
$bgTop  = [System.Drawing.Color]::FromArgb(255, 0x22, 0x28, 0x34)
$bgBot  = [System.Drawing.Color]::FromArgb(255, 0x14, 0x16, 0x1D)

function New-RoundedPath([single]$x, [single]$y, [single]$w, [single]$h, [single]$r) {
    $p = New-Object System.Drawing.Drawing2D.GraphicsPath
    $d = $r * 2
    $p.AddArc($x, $y, $d, $d, 180, 90)
    $p.AddArc($x + $w - $d, $y, $d, $d, 270, 90)
    $p.AddArc($x + $w - $d, $y + $h - $d, $d, $d, 0, 90)
    $p.AddArc($x, $y + $h - $d, $d, $d, 90, 90)
    $p.CloseFigure()
    return $p
}

function New-IconBitmap([int]$s) {
    $bmp = New-Object System.Drawing.Bitmap($s, $s, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = 'AntiAlias'
    $g.InterpolationMode = 'HighQualityBicubic'
    $g.PixelOffsetMode = 'HighQuality'
    $g.Clear([System.Drawing.Color]::Transparent)

    # фон: скруглённый квадрат с лёгким градиентом
    $rad = [single]($s * 0.22)
    $bg = New-RoundedPath 0 0 $s $s $rad
    $brush = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
        (New-Object System.Drawing.PointF(0, 0)), (New-Object System.Drawing.PointF($s, $s)), $bgTop, $bgBot)
    $g.FillPath($brush, $bg)
    $brush.Dispose(); $bg.Dispose()

    # кольцо часов
    $stroke = [single]($s * 0.075)
    $d = [single]($s - $stroke - 2 * ($s * 0.17))
    $pen = New-Object System.Drawing.Pen($green, $stroke)
    $g.DrawEllipse($pen, [single]($s * 0.17 + $stroke / 2), [single]($s * 0.17 + $stroke / 2), [single]($s * 0.66 - $stroke), [single]($s * 0.66 - $stroke))
    $pen.Dispose()

    # стрелки
    $cx = [single]($s / 2); $cy = [single]($s / 2)
    $hw = [single]($s * 0.055)
    $hand = New-Object System.Drawing.Pen($white, $hw)
    $hand.StartCap = 'Round'; $hand.EndCap = 'Round'
    $g.DrawLine($hand, $cx, $cy, $cx, [single]($cy - $s * 0.20))
    $g.DrawLine($hand, $cx, $cy, [single]($cx + $s * 0.155), [single]($cy + $s * 0.155))
    $hand.Dispose()

    # центр
    $dot = [single]($s * 0.042)
    $cb = New-Object System.Drawing.SolidBrush($green)
    $g.FillEllipse($cb, [single]($cx - $dot), [single]($cy - $dot), [single]($dot * 2), [single]($dot * 2))
    $cb.Dispose()

    $g.Dispose()
    return $bmp
}

function Get-BmpFrame([System.Drawing.Bitmap]$bmp) {
    $w = $bmp.Width; $h = $bmp.Height
    $rect = New-Object System.Drawing.Rectangle(0, 0, $w, $h)
    $data = $bmp.LockBits($rect, [System.Drawing.Imaging.ImageLockMode]::ReadOnly, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
    $stride = $data.Stride
    $raw = New-Object byte[] ($stride * $h)
    [System.Runtime.InteropServices.Marshal]::Copy($data.Scan0, $raw, 0, $raw.Length)
    $bmp.UnlockBits($data)
    # BGRA сверху вниз -> BMP хранит снизу вверх
    $xor = New-Object byte[] ($w * $h * 4)
    for ($y = 0; $y -lt $h; $y++) {
        [Array]::Copy($raw, $y * $stride, $xor, ($h - 1 - $y) * $w * 4, $w * 4)
    }
    $maskStride = [int]([Math]::Ceiling($w / 32.0) * 4)
    $mask = New-Object byte[] ($maskStride * $h)

    $ms = New-Object System.IO.MemoryStream
    $bw = New-Object System.IO.BinaryWriter($ms)
    $bw.Write([int]40); $bw.Write([int]$w); $bw.Write([int]($h * 2))
    $bw.Write([int16]1); $bw.Write([int16]32)
    $bw.Write([int]0); $bw.Write([int]($xor.Length + $mask.Length))
    $bw.Write([int]0); $bw.Write([int]0); $bw.Write([int]0); $bw.Write([int]0)
    $bw.Write($xor); $bw.Write($mask)
    $bw.Flush()
    $bytes = $ms.ToArray()
    $bw.Dispose(); $ms.Dispose()
    return ,$bytes
}

function Get-PngFrame([System.Drawing.Bitmap]$bmp) {
    $ms = New-Object System.IO.MemoryStream
    $bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
    $bytes = $ms.ToArray()
    $ms.Dispose()
    return ,$bytes
}

$sizes = @(16, 24, 32, 48, 64, 128, 256)
$frames = @()
foreach ($s in $sizes) {
    $bmp = New-IconBitmap $s
    if ($s -ge 256) { $bytes = Get-PngFrame $bmp } else { $bytes = Get-BmpFrame $bmp }
    $bmp.Dispose()
    $frames += ,[pscustomobject]@{ Size = $s; Bytes = $bytes; Png = ($s -ge 256) }
    Write-Host ("  {0,3}x{0,-3}  {1,6} байт  {2}" -f $s, $bytes.Length, $(if ($s -ge 256) { 'PNG' } else { 'BMP' }))
}

$ms = New-Object System.IO.MemoryStream
$bw = New-Object System.IO.BinaryWriter($ms)
$bw.Write([int16]0); $bw.Write([int16]1); $bw.Write([int16]$frames.Count)
$offset = 6 + 16 * $frames.Count
foreach ($f in $frames) {
    $dim = if ($f.Size -ge 256) { 0 } else { $f.Size }
    $bw.Write([byte]$dim); $bw.Write([byte]$dim)
    $bw.Write([byte]0); $bw.Write([byte]0)
    $bw.Write([int16]1); $bw.Write([int16]32)
    $bw.Write([int]$f.Bytes.Length); $bw.Write([int]$offset)
    $offset += $f.Bytes.Length
}
foreach ($f in $frames) { $bw.Write($f.Bytes) }
$bw.Flush()
[System.IO.File]::WriteAllBytes($Out, $ms.ToArray())
$bw.Dispose(); $ms.Dispose()

Write-Host "Готово: $Out ($([math]::Round((Get-Item $Out).Length / 1KB, 1)) КБ)" -ForegroundColor Green
