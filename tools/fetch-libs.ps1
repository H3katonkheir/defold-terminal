# Maintainer script: downloads the jars bundled in editor_terminal/lib from Maven
# Central and refuses any file whose SHA-256 does not match the pin below.
# Users of the extension do not need to run this; the jars are committed.
#
#   powershell -ExecutionPolicy Bypass -File tools/fetch-libs.ps1

$ErrorActionPreference = 'Stop'
$lib = Join-Path $PSScriptRoot '..\editor_terminal\lib'
$maven = 'https://repo1.maven.org/maven2'
$gfx = '0.1.237'

$jars = @(
    @{ Dir = '';       Path = "io/github/vlaaad/ghosttyfx-core/$gfx/ghosttyfx-core-$gfx.jar";                   Sha256 = '4c049d2a30e5fdeff1f4a24f19a7065cf5ddadf90805d6bc75ea60ca62f4eb8a' },
    @{ Dir = '';       Path = 'org/jetbrains/pty4j/pty4j/0.14.0/pty4j-0.14.0.jar';                              Sha256 = '4190d2a6afbfaf80b538fb5dff3978b541c344c07398ed317bb7c87e6d8a6745' },
    @{ Dir = '';       Path = 'org/jetbrains/kotlin/kotlin-stdlib/2.4.20/kotlin-stdlib-2.4.20.jar';             Sha256 = '2226de463d309d4a5500a481320b3dea515a6981dcae1def531fbc158884e25f' },
    @{ Dir = 'native'; Path = "io/github/vlaaad/ghosttyfx-windows-x86_64/$gfx/ghosttyfx-windows-x86_64-$gfx.jar"; Sha256 = '3795b5a5105fd2d3dbf08fd31e8a3e88a351064a1c45008503e228430e2ae2f2' },
    @{ Dir = 'native'; Path = "io/github/vlaaad/ghosttyfx-macos-aarch64/$gfx/ghosttyfx-macos-aarch64-$gfx.jar";   Sha256 = '455f56353e9e35397a223149f83fe21c34906d604961b1742ae83b3d0b56c16e' },
    @{ Dir = 'native'; Path = "io/github/vlaaad/ghosttyfx-macos-x86_64/$gfx/ghosttyfx-macos-x86_64-$gfx.jar";     Sha256 = '9d05aa070e0f75dff5b67a39ff1f5403cf4261422d93305387cbf55d310d9b07' },
    @{ Dir = 'native'; Path = "io/github/vlaaad/ghosttyfx-linux-x86_64/$gfx/ghosttyfx-linux-x86_64-$gfx.jar";     Sha256 = '975e7f7e38eff94dd8c78636fef90c3882c7977831d84fb0de7820ef3ba9e3c0' },
    @{ Dir = 'native'; Path = "io/github/vlaaad/ghosttyfx-linux-aarch64/$gfx/ghosttyfx-linux-aarch64-$gfx.jar";   Sha256 = '7ef9346b38285ed6062cfba989c987baa0f61f2c5538f83a9b33fb4ca772b5cf' }
)

foreach ($jar in $jars) {
    $dir = Join-Path $lib $jar.Dir
    New-Item -ItemType Directory -Force $dir | Out-Null
    $name = Split-Path $jar.Path -Leaf
    $target = Join-Path $dir $name
    $tmp = "$target.download"
    Invoke-WebRequest -UseBasicParsing -Uri "$maven/$($jar.Path)" -OutFile $tmp
    $actual = (Get-FileHash -Algorithm SHA256 $tmp).Hash.ToLower()
    if ($actual -ne $jar.Sha256) {
        Remove-Item $tmp
        throw "SHA-256 mismatch for ${name}: expected $($jar.Sha256), got $actual"
    }
    Move-Item -Force $tmp $target
    Write-Host "OK $name"
}
