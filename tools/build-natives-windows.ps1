# SPDX-License-Identifier: MIT
<#
.SYNOPSIS
  Compilação reproduzível das bibliotecas nativas do TouEmu no Windows x64
  (touemu_mgba.dll, touemu_nes.dll e touemu_vk.dll, CRT estático /MT).
  Também atende à LGPL-2.1 §6(a) permitindo relinkar libtouemu_mgba com um
  tarball customizado de mGBA/blip_buf.
#>
[CmdletBinding()]
param(
    [string]$MgbaArchive = "",
    [string]$MgbaSha256 = "",
    [switch]$AllowCustomMgba,
    [string]$BinjnesSource = "",
    [string]$BuildDir = "",
    [string]$OutputDir = "",
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$RootDir = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$NativeSrc = Join-Path $RootDir 'core\src\main\native'
if (-not $BuildDir) { $BuildDir = Join-Path $RootDir 'core\target\native' }
if (-not $OutputDir) { $OutputDir = Join-Path $RootDir 'core\target\classes' }

if (-not $env:JAVA_HOME) {
    throw 'Defina JAVA_HOME apontando para um JDK completo (com include\jni.h) antes de executar.'
}

$cmakeArgs = @(
    '-S', $NativeSrc,
    '-B', $BuildDir,
    '-DCMAKE_BUILD_TYPE=Release',
    "-DJAVA_OUTPUT=$OutputDir"
)

if ($MgbaArchive) {
    $cmakeArgs += "-DMGBA_ARCHIVE=$MgbaArchive"
    if ($MgbaSha256) {
        $cmakeArgs += "-DMGBA_ARCHIVE_SHA256=$MgbaSha256"
    } elseif ($AllowCustomMgba) {
        if (-not (Test-Path $MgbaArchive -PathType Leaf)) {
            throw "Arquivo -MgbaArchive não encontrado: $MgbaArchive"
        }
        $hash = (Get-FileHash -Path $MgbaArchive -Algorithm SHA256).Hash.ToLowerInvariant()
        $cmakeArgs += "-DMGBA_ARCHIVE_SHA256=$hash"
    }
}

if ($BinjnesSource) {
    $cmakeArgs += "-DBINJNES_SOURCE=$BinjnesSource"
}

if ($DryRun) {
    Write-Output "JAVA_HOME=$env:JAVA_HOME"
    Write-Output ("cmake " + ($cmakeArgs -join ' '))
    Write-Output "cmake --build $BuildDir --config Release --target touemu_mgba touemu_nes touemu_vk --parallel"
    exit 0
}

& cmake @cmakeArgs
if ($LASTEXITCODE -ne 0) { throw "cmake configure falhou ($LASTEXITCODE)." }

& cmake --build $BuildDir --config Release --target touemu_mgba touemu_nes touemu_vk --parallel
if ($LASTEXITCODE -ne 0) { throw "cmake build falhou ($LASTEXITCODE)." }

$outDir = Join-Path $OutputDir 'org\emu\core\native'
Write-Output '=== Bibliotecas nativas geradas (Windows x64) ==='
foreach ($dll in @('touemu_mgba.dll', 'touemu_nes.dll', 'touemu_vk.dll')) {
    $p = Join-Path $outDir $dll
    $h = (Get-FileHash -Path $p -Algorithm SHA256).Hash.ToLowerInvariant()
    Write-Output "$h  $p"
}
