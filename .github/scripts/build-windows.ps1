# LensBridge OBS 플러그인 Windows 빌드 + adb 동봉 설치용 폴더 만들기 (GitHub Actions, windows-latest)
#
# libobs는 직접 빌드하지 않는다:
#   - 헤더: obs-studio 소스(같은 태그)의 libobs/
#   - 링크: 공식 OBS 배포판의 obs.dll 에서 import lib(obs.lib)을 만든다
#   - FFmpeg: 그 OBS 버전이 쓰는 obs-deps(헤더 + import lib) → 실행 시 OBS에 들어 있는 avcodec/avutil DLL을 그대로 쓴다
# 마지막에 플러그인 DLL이 요구하는 DLL이 전부 해당 OBS 배포판에 있는지 검사한다.

param(
    [string]$ObsVersion = $env:OBS_VERSION
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
if (-not $ObsVersion) { throw 'OBS_VERSION 이 필요합니다' }

$root = (Get-Location).Path
$work = Join-Path $root '_win'
$dist = Join-Path $work 'dist'
Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force $work, $dist | Out-Null

function Step($msg) { Write-Host "::group::$msg" }
function EndStep { Write-Host '::endgroup::' }

# ---------------------------------------------------------------- Visual Studio 환경
$vsPath = & "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * `
    -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
$vcvars = Join-Path $vsPath 'VC\Auxiliary\Build\vcvars64.bat'
if (-not (Test-Path $vcvars)) { throw "vcvars64.bat 없음: $vcvars" }
function Invoke-VS([string]$cmd) {
    cmd /c "`"$vcvars`" >nul && $cmd"
    if ($LASTEXITCODE -ne 0) { throw "실패 ($LASTEXITCODE): $cmd" }
}

# 버전: 태그 배포는 LB_VERSION(예: 0.2.0, 0.3.0-beta1), 평소에는 CMakeLists 의 버전
$appVersion = $env:LB_VERSION
if (-not $appVersion) {
    $appVersion = (Select-String -Path obs-plugin\CMakeLists.txt -Pattern 'project\(lensbridge VERSION ([0-9.]+)').Matches[0].Groups[1].Value
}
$appNumVersion = ($appVersion -split '-')[0]   # 파일 속성 버전은 숫자만 허용
Write-Host "LensBridge 버전 $appVersion"

# ---------------------------------------------------------------- 1. OBS 소스 (헤더, 의존성 버전)
Step "OBS $ObsVersion 소스"
$obsSrc = Join-Path $work 'obs-src'
git clone --quiet --depth 1 --branch $ObsVersion --filter=blob:none --sparse https://github.com/obsproject/obs-studio.git $obsSrc
git -C $obsSrc sparse-checkout set libobs
if ($LASTEXITCODE -ne 0) { throw 'obs-studio sparse checkout 실패' }

$presets = Get-Content (Join-Path $obsSrc 'CMakePresets.json') -Raw | ConvertFrom-Json
$depSpec = ($presets.configurePresets | Where-Object { $_.name -eq 'dependencies' }).vendor.'obsproject.com/obs-studio'.dependencies.prebuilt
$depsVersion = $depSpec.version
$depsHash = $depSpec.hashes.'windows-x64'
Write-Host "obs-deps $depsVersion (sha256 $depsHash)"
EndStep

# ---------------------------------------------------------------- 2. obs-deps (FFmpeg 헤더 + import lib)
Step "obs-deps $depsVersion"
gh release download $depsVersion -R obsproject/obs-deps -p "windows-deps-$depsVersion-x64*.zip" -D $work --clobber
if ($LASTEXITCODE -ne 0) { throw 'obs-deps 다운로드 실패' }
$depsZip = Get-ChildItem $work -Filter "windows-deps-$depsVersion-x64*.zip" | Select-Object -First 1
$actual = (Get-FileHash $depsZip.FullName -Algorithm SHA256).Hash.ToLower()
if ($depsHash -and $actual -ne $depsHash) { throw "obs-deps 해시 불일치: $actual" }
$depsDir = Join-Path $work 'obs-deps'
Expand-Archive $depsZip.FullName $depsDir
foreach ($f in 'include\libavcodec\avcodec.h', 'lib\avcodec.lib', 'lib\avutil.lib') {
    if (-not (Test-Path (Join-Path $depsDir $f))) {
        Get-ChildItem (Join-Path $depsDir 'lib') | Select-Object -First 40 | Format-Table Name
        throw "obs-deps 에 $f 없음"
    }
}
EndStep

# ---------------------------------------------------------------- 2-1. Qt6 (도움말 창) — 실행 시 OBS에 들어 있는 Qt DLL을 쓴다
$qtSpec = ($presets.configurePresets | Where-Object { $_.name -eq 'dependencies' }).vendor.'obsproject.com/obs-studio'.dependencies.qt6
$qtVersion = $qtSpec.version
Step "Qt6 $qtVersion"
$qtName = "windows-deps-qt6-$qtVersion-x64.zip"
gh release download $qtVersion -R obsproject/obs-deps -p $qtName -D $work --clobber
if ($LASTEXITCODE -ne 0) { throw 'Qt6 다운로드 실패' }
$qtZip = Join-Path $work $qtName
$actual = (Get-FileHash $qtZip -Algorithm SHA256).Hash.ToLower()
if ($actual -ne $qtSpec.hashes.'windows-x64') { throw "Qt6 해시 불일치: $actual" }
$qtDir = Join-Path $work 'qt6'
Expand-Archive $qtZip $qtDir
EndStep

# ---------------------------------------------------------------- 3. OBS 배포판 → obs.lib
Step "OBS $ObsVersion 배포판에서 obs.lib 생성"
$obsZipDir = Join-Path $work 'obs-release'
New-Item -ItemType Directory -Force $obsZipDir | Out-Null
$downloaded = $false
foreach ($pattern in "OBS-Studio-$ObsVersion-Windows-x64.zip", "OBS-Studio-$ObsVersion-Windows.zip", "*Windows*x64*.zip") {
    gh release download $ObsVersion -R obsproject/obs-studio -p $pattern -D $obsZipDir --clobber 2>$null
    if ($LASTEXITCODE -eq 0) {
        $zips = Get-ChildItem $obsZipDir -Filter *.zip | Where-Object { $_.Name -notmatch 'PDB|arm64' }
        if ($zips) { $downloaded = $true; break }
    }
}
if (-not $downloaded) { throw "OBS $ObsVersion Windows 배포판 zip 을 찾지 못함" }
$obsZip = $zips | Select-Object -First 1
Write-Host "배포판: $($obsZip.Name)"
$obsRelease = Join-Path $work 'obs'
Expand-Archive $obsZip.FullName $obsRelease
$obsDll = Get-ChildItem $obsRelease -Recurse -Filter obs.dll | Where-Object { $_.FullName -match 'bin\\64bit' } | Select-Object -First 1
if (-not $obsDll) { throw 'obs.dll 없음' }
$obsBin = $obsDll.DirectoryName

Push-Location $work
Invoke-VS "dumpbin /nologo /exports `"$($obsDll.FullName)`" /out:obs-exports.txt"
$names = Get-Content obs-exports.txt | ForEach-Object {
    if ($_ -match '^\s+\d+\s+[0-9A-Fa-f]+\s+[0-9A-Fa-f]{8}\s+(\S+)') { $Matches[1] }
}
if ($names.Count -lt 500) { throw "obs.dll export 가 너무 적음: $($names.Count)" }
Set-Content obs.def -Encoding ascii -Value (@('LIBRARY obs', 'EXPORTS') + $names)
Invoke-VS 'lib /nologo /def:obs.def /machine:x64 /out:obs.lib'
Pop-Location
Write-Host "obs.lib: export $($names.Count)개"
EndStep

# ---------------------------------------------------------------- 4. obsconfig.h (CMake가 만드는 헤더) 대체본
$gen = Join-Path $work 'gen'
New-Item -ItemType Directory -Force $gen | Out-Null
Set-Content (Join-Path $gen 'obsconfig.h') -Encoding ascii -Value @'
#pragma once
#define OBS_DATA_PATH "../../data"
#define OBS_PLUGIN_PATH "../../obs-plugins/64bit"
#define OBS_PLUGIN_DESTINATION "obs-plugins/64bit"
#define OBS_RELEASE_CANDIDATE 0
#define OBS_BETA 0
'@

# ---------------------------------------------------------------- 5. 플러그인 빌드 + 테스트
Step '플러그인 빌드'
$build = Join-Path $work 'build'
cmake -S obs-plugin -B $build -A x64 `
    "-DLIBOBS_INCLUDE_DIR=$obsSrc/libobs" `
    "-DLIBOBS_LIB=$work/obs.lib" `
    "-DLENSBRIDGE_EXTRA_INCLUDE=$gen" `
    "-DFFMPEG_ROOT=$depsDir" `
    "-DCMAKE_PREFIX_PATH=$qtDir" `
    "-DLENSBRIDGE_VERSION_STRING=$appVersion"
if ($LASTEXITCODE -ne 0) { throw 'cmake 구성 실패' }
cmake --build $build --config RelWithDebInfo --parallel
if ($LASTEXITCODE -ne 0) { throw '빌드 실패' }
ctest --test-dir $build -C RelWithDebInfo --output-on-failure
if ($LASTEXITCODE -ne 0) { throw '테스트 실패' }
$pluginDll = Join-Path $build 'RelWithDebInfo\lensbridge.dll'
if (-not (Test-Path $pluginDll)) { throw "lensbridge.dll 없음" }
EndStep

# ---------------------------------------------------------------- 6. DLL 호환성 검사
Step "OBS $ObsVersion 와 DLL 호환성 검사"
Push-Location $work
Invoke-VS "dumpbin /nologo /dependents `"$pluginDll`" /out:deps.txt"
Pop-Location
$deps = Get-Content (Join-Path $work 'deps.txt') | Where-Object { $_ -match '^\s+\S+\.dll\s*$' } | ForEach-Object { $_.Trim() }
$missing = @()
foreach ($d in $deps) {
    $isSystem = $d -match '^(KERNEL32|USER32|ADVAPI32|WS2_32|SHELL32|ole32|bcrypt|ntdll|MSVCP\d+|VCRUNTIME\d+.*|api-ms-win-.*|ucrtbase)\.dll$'
    if ($isSystem) { continue }
    if (Test-Path (Join-Path $obsBin $d)) { Write-Host "  OK  $d" } else { $missing += $d }
}
if ($missing) { throw "OBS $ObsVersion 배포판에 없는 DLL: $($missing -join ', ')" }
EndStep

# ---------------------------------------------------------------- 7. adb (platform-tools)
Step 'platform-tools (adb)'
$ptZip = Join-Path $work 'platform-tools.zip'
Invoke-WebRequest 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip' -OutFile $ptZip
Expand-Archive $ptZip (Join-Path $work 'pt')
$pt = Join-Path $work 'pt\platform-tools'
$adbVersion = (& (Join-Path $pt 'adb.exe') version | Select-Object -First 2) -join ' / '
Write-Host $adbVersion
EndStep

# ---------------------------------------------------------------- 8. 설치용 폴더 (OBS 설치 폴더에 그대로 덮어쓰는 구조)
Step '설치용 폴더 구성'
$binOut = Join-Path $dist 'obs-plugins\64bit'
$dataOut = Join-Path $dist 'data\obs-plugins\lensbridge'
New-Item -ItemType Directory -Force $binOut, (Join-Path $dataOut 'adb') | Out-Null
Copy-Item $pluginDll $binOut
$pdb = Join-Path $build 'RelWithDebInfo\lensbridge.pdb'
if (Test-Path $pdb) { Copy-Item $pdb $binOut }
Copy-Item -Recurse obs-plugin\data\locale, obs-plugin\data\help $dataOut
foreach ($f in 'adb.exe', 'AdbWinApi.dll', 'AdbWinUsbApi.dll', 'NOTICE.txt', 'source.properties') {
    $src = Join-Path $pt $f
    if (Test-Path $src) { Copy-Item $src (Join-Path $dataOut 'adb') }
}

$readme = @"
LensBridge OBS 플러그인 (Windows x64)
빌드 기준: OBS Studio $ObsVersion  /  동봉 adb: $adbVersion

[설치]
1. OBS를 종료합니다.
2. 이 압축 파일 안의 obs-plugins, data 폴더를 OBS 설치 폴더에 그대로 덮어씁니다.
   기본 위치: C:\Program Files\obs-studio
   (관리자 권한을 묻으면 허용)
3. OBS를 실행하고 소스 추가(+) → "LensBridge (안드로이드 USB 카메라)" 를 고릅니다.

[폰 준비]
- 폰에 LensBridge 앱(APK)을 설치하고 한 번 실행해 카메라 권한을 허용합니다.
- 개발자 옵션에서 USB 디버깅을 켜고, PC에 연결했을 때 뜨는 허용 창에서 "허용"을 누릅니다.
- 폰이 인식되지 않으면 제조사 USB 드라이버(삼성 USB 드라이버, Google USB 드라이버 등)를 설치하세요.

[adb]
- 소스 속성의 "adb 경로"를 비워 두면 함께 들어 있는 adb(data\obs-plugins\lensbridge\adb)를 씁니다.
- 다른 프로그램(DroidCam 등)의 adb와 버전이 다르면 서로 연결을 끊을 수 있습니다.
  그럴 땐 그 프로그램을 끄거나, 두 프로그램이 같은 adb.exe를 쓰도록 경로를 맞추세요.

[호환성]
- OBS $ObsVersion 기준으로 빌드했습니다. OBS 메이저 버전이 다르면(특히 FFmpeg DLL 버전이 다르면)
  플러그인이 로드되지 않을 수 있습니다. 문제가 있으면 OBS 로그(도움말 → 로그 파일)를 확인하세요.

adb는 Android SDK Platform-Tools에 포함된 프로그램이며 라이선스는 adb\NOTICE.txt 를 따릅니다.
"@
# 메모장에서 한글이 깨지지 않게 BOM 포함 UTF-8
[System.IO.File]::WriteAllText((Join-Path $dist '설치방법.txt'), $readme, (New-Object System.Text.UTF8Encoding $true))

Get-ChildItem -Recurse $dist | Where-Object { -not $_.PSIsContainer } | ForEach-Object {
    "{0,10:N0}  {1}" -f $_.Length, $_.FullName.Substring($dist.Length + 1)
}
EndStep

# ---------------------------------------------------------------- 9. 설치기 (Inno Setup)
Step '설치기 (Inno Setup)'
$iscc = @("${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe", "$env:ProgramFiles\Inno Setup 6\ISCC.exe") |
    Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $iscc) {
    choco install innosetup -y --no-progress | Out-Host
    $iscc = @("${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe", "$env:ProgramFiles\Inno Setup 6\ISCC.exe") |
        Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $iscc) { throw 'Inno Setup(ISCC.exe)을 찾지 못함' }
$innoDir = Split-Path $iscc
$defines = @()
if (Test-Path (Join-Path $innoDir 'Languages\Korean.isl')) { $defines += '/DHasKorean' }
else { Write-Host '::warning::Inno Setup에 Korean.isl 이 없어 영어 설치기만 만듭니다' }

$installerOut = Join-Path $work 'installer'
& $iscc /Q @defines "/DAppVersion=$appVersion" "/DAppNumVersion=$appNumVersion" "/DObsVersion=$ObsVersion" "/DDistDir=$dist" "/DOutputDir=$installerOut" .github\installer\lensbridge.iss
if ($LASTEXITCODE -ne 0) { throw "ISCC 실패 ($LASTEXITCODE)" }
Get-ChildItem $installerOut | ForEach-Object { "{0,12:N0}  {1}" -f $_.Length, $_.Name }
EndStep
