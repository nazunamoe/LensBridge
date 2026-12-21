; LensBridge OBS 플러그인 Windows 설치기 (Inno Setup 6)
; CI: ISCC /DAppVersion=0.1.0 /DObsVersion=33.0.3 /DDistDir=..\..\_win\dist lensbridge.iss

#ifndef AppVersion
  #define AppVersion "0.1.0"
#endif
#ifndef AppNumVersion
  #define AppNumVersion AppVersion
#endif
#ifndef ObsVersion
  #define ObsVersion "33.0.3"
#endif
#ifndef DistDir
  #define DistDir "..\..\_win\dist"
#endif
#ifndef OutputDir
  #define OutputDir "..\..\_win\installer"
#endif

[Setup]
AppId={{1F8D97B7-FDED-4A60-A203-8B2E9B70D382}
AppName=LensBridge for OBS
AppVersion={#AppVersion}
AppVerName=LensBridge for OBS {#AppVersion}
AppPublisher=nazunamoe
AppPublisherURL=https://github.com/nazunamoe/LensBridge
AppSupportURL=https://github.com/nazunamoe/LensBridge/issues
; 설치 위치 = OBS 설치 폴더 (레지스트리에서 찾음). 플러그인 파일만 그 안에 넣는다.
DefaultDirName={code:GetObsDir}
AppendDefaultDirName=no
DirExistsWarning=no
UsePreviousAppDir=yes
DisableProgramGroupPage=yes
Uninstallable=yes
UninstallDisplayName=LensBridge for OBS {#AppVersion}
UninstallDisplayIcon={app}\bin\64bit\obs64.exe
UninstallFilesDir={app}\data\obs-plugins\lensbridge\uninstall
OutputDir={#OutputDir}
OutputBaseFilename=LensBridge-OBS-{#AppVersion}-Setup
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
; 설치 중 OBS가 켜져 있으면 끄라고 안내 (Restart Manager)
CloseApplications=yes
RestartApplications=no
VersionInfoVersion={#AppNumVersion}
VersionInfoDescription=LensBridge OBS plugin installer (built for OBS {#ObsVersion})

[Languages]
#ifdef HasKorean
Name: "korean"; MessagesFile: "compiler:Languages\Korean.isl"
#endif
Name: "english"; MessagesFile: "compiler:Default.isl"

[CustomMessages]
korean.ObsNotFound=선택한 폴더에서 OBS Studio(bin\64bit\obs64.exe)를 찾지 못했습니다.%n%nOBS가 설치된 폴더를 선택해야 플러그인이 로드됩니다. 그래도 이 폴더에 설치할까요?
english.ObsNotFound=OBS Studio (bin\64bit\obs64.exe) was not found in the selected folder.%n%nThe plugin only loads from the OBS install folder. Install here anyway?
korean.SelectDirHint=OBS Studio가 설치된 폴더를 선택하세요. (빌드 기준: OBS {#ObsVersion})
english.SelectDirHint=Select the folder where OBS Studio is installed. (Built for OBS {#ObsVersion})
korean.FinishInfo=설치가 끝났습니다.%n%nOBS를 실행한 뒤 소스 추가(+) → "LensBridge (안드로이드 USB 카메라)"를 고르세요.%n폰에는 LensBridge 앱을 설치하고 USB 디버깅을 켜야 합니다.
english.FinishInfo=Setup is complete.%n%nStart OBS and add a source: "LensBridge (Android USB Camera)".%nInstall the LensBridge app on your phone and enable USB debugging.

[Messages]
korean.SelectDirLabel3=OBS Studio가 설치된 폴더를 선택하세요. 플러그인 파일은 그 안의 obs-plugins, data 폴더에 들어갑니다.
english.SelectDirLabel3=Select the OBS Studio install folder. Plugin files go into its obs-plugins and data folders.

[Files]
Source: "{#DistDir}\obs-plugins\64bit\lensbridge.dll"; DestDir: "{app}\obs-plugins\64bit"; Flags: ignoreversion
Source: "{#DistDir}\obs-plugins\64bit\lensbridge.pdb"; DestDir: "{app}\obs-plugins\64bit"; Flags: ignoreversion skipifsourcedoesntexist
Source: "{#DistDir}\data\obs-plugins\lensbridge\*"; DestDir: "{app}\data\obs-plugins\lensbridge"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "{#DistDir}\설치방법.txt"; DestDir: "{app}\data\obs-plugins\lensbridge"; Flags: ignoreversion

[UninstallDelete]
Type: filesandordirs; Name: "{app}\data\obs-plugins\lensbridge"

[Code]
function GetObsDir(Param: String): String;
var
  Path: String;
begin
  // OBS 공식 설치기가 HKLM\SOFTWARE\OBS Studio 의 기본값에 설치 경로를 기록한다
  if RegQueryStringValue(HKLM64, 'SOFTWARE\OBS Studio', '', Path) and DirExists(Path) then
    Result := Path
  else if RegQueryStringValue(HKLM32, 'SOFTWARE\OBS Studio', '', Path) and DirExists(Path) then
    Result := Path
  else
    Result := ExpandConstant('{commonpf64}\obs-studio');
end;

function NextButtonClick(CurPageID: Integer): Boolean;
begin
  Result := True;
  if CurPageID = wpSelectDir then
  begin
    if not FileExists(AddBackslash(WizardDirValue) + 'bin\64bit\obs64.exe') then
      Result := MsgBox(CustomMessage('ObsNotFound'), mbConfirmation, MB_YESNO) = IDYES;
  end;
end;

procedure CurPageChanged(CurPageID: Integer);
begin
  if CurPageID = wpSelectDir then
    WizardForm.SelectDirLabel.Caption := CustomMessage('SelectDirHint');
  if CurPageID = wpFinished then
    WizardForm.FinishedLabel.Caption := CustomMessage('FinishInfo');
end;
