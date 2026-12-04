# 构建 pops_api.dll 兼容层
#
# 只依赖 Android NDK 自带的 clang 与 ld.lld，不需要另装 MinGW：
#   clang --target=x86_64-pc-windows-msvc -c   -> COFF 目标文件
#   ld.lld -flavor link /dll                   -> 64 位 PE DLL
#
# 用法（在仓库根目录或任意目录执行均可）：
#   pwsh -File tools/pops_compat/build_pops_compat.ps1
#
# 产物：app/src/main/assets/pops_compat/pops_api.dll

param(
    [string]$NdkRoot = "",
    [string]$OutDir = ""
)

$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$repo = Resolve-Path (Join-Path $here "..\..")

if (-not $NdkRoot) {
    $sdk = "E:\Codex\2026-10-04\w\work\android-sdk"
    if ($env:ANDROID_SDK_ROOT) { $sdk = $env:ANDROID_SDK_ROOT }
    $ndkDir = Get-ChildItem (Join-Path $sdk "ndk") -Directory |
              Sort-Object Name -Descending | Select-Object -First 1
    if (-not $ndkDir) { throw "找不到 NDK，请用 -NdkRoot 指定" }
    $NdkRoot = $ndkDir.FullName
}

$bin = Join-Path $NdkRoot "toolchains\llvm\prebuilt\windows-x86_64\bin"
if (-not (Test-Path (Join-Path $bin "clang.exe"))) {
    throw "NDK clang 不存在：$bin"
}
if (-not (Test-Path (Join-Path $bin "ld.lld.exe"))) {
    throw "NDK ld.lld 不存在：$bin"
}

if (-not $OutDir) {
    $OutDir = Join-Path $repo "app\src\main\assets\pops_compat"
}
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$obj = Join-Path $env:TEMP "pops_api_compat.obj"
$dll = Join-Path $OutDir "pops_api.dll"
$src = Join-Path $here "pops_api_compat.c"

Write-Host "编译 $src"
& (Join-Path $bin "clang.exe") --target=x86_64-pc-windows-msvc -O2 -c $src -o $obj
if ($LASTEXITCODE -ne 0) { throw "clang 编译失败" }

Write-Host "链接 $dll"
& (Join-Path $bin "ld.lld.exe") -flavor link /dll /machine:x64 `
    /entry:DllMainCRTStartup /nodefaultlib /out:$dll $obj
if ($LASTEXITCODE -ne 0) { throw "lld 链接失败" }

$size = (Get-Item $dll).Length
$sha  = (Get-FileHash $dll -Algorithm SHA256).Hash.ToLower()
Write-Host ("完成：{0} ({1} 字节) SHA256={2}" -f $dll, $size, $sha)