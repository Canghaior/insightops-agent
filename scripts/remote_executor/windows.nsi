Unicode true
RequestExecutionLevel user
!include "MUI2.nsh"
!define PRODUCT "InsightOps Desktop"
!define UNKEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\InsightOpsDesktop"
Name "InsightOps Desktop"
OutFile "${OUTPUT}\InsightOps-Setup.exe"
InstallDir "$LOCALAPPDATA\Programs\InsightOps Desktop"
InstallDirRegKey HKCU "${UNKEY}" "InstallLocation"
SetCompressor /SOLID lzma
!define MUI_ABORTWARNING
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_RUN "$INSTDIR\InsightOps.exe"
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"

Section "InsightOps 桌面执行器"
  SectionIn RO
  SetShellVarContext current
  SetOutPath "$INSTDIR"
  IfFileExists "$INSTDIR\InsightOps.exe" 0 install
  IfFileExists "$INSTDIR\Uninstall-InsightOps.exe" install 0
  MessageBox MB_OK|MB_ICONSTOP "目录中已存在其他 InsightOps.exe，请更换目录。" /SD IDOK
  Abort
  install:
  File "${OUTPUT}\InsightOps.exe"
  File /oname=使用说明.md "${MANUAL}"
  WriteUninstaller "$INSTDIR\Uninstall-InsightOps.exe"
  CreateShortcut "$SMPROGRAMS\InsightOps Desktop.lnk" "$INSTDIR\InsightOps.exe"
  CreateShortcut "$DESKTOP\InsightOps Desktop.lnk" "$INSTDIR\InsightOps.exe"
  WriteRegStr HKCU "${UNKEY}" "DisplayName" "InsightOps Desktop"
  WriteRegStr HKCU "${UNKEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNKEY}" "DisplayIcon" "$INSTDIR\InsightOps.exe"
  WriteRegStr HKCU "${UNKEY}" "UninstallString" '"$INSTDIR\Uninstall-InsightOps.exe"'
  WriteRegStr HKCU "${UNKEY}" "InstallLocation" "$INSTDIR"
SectionEnd

Section /o "登录 Windows 后启动到托盘"
  SetShellVarContext current
  CreateShortcut "$SMSTARTUP\InsightOps Desktop.lnk" "$INSTDIR\InsightOps.exe" "--tray"
SectionEnd

Section "Uninstall"
  SetShellVarContext current
  ClearErrors
  Delete "$INSTDIR\InsightOps.exe"
  IfErrors 0 done
  MessageBox MB_OK|MB_ICONSTOP "请先从托盘退出 InsightOps 后重试。" /SD IDOK
  Abort
  done:
  Delete "$INSTDIR\使用说明.md"
  Delete "$INSTDIR\Uninstall-InsightOps.exe"
  Delete "$SMPROGRAMS\InsightOps Desktop.lnk"
  Delete "$DESKTOP\InsightOps Desktop.lnk"
  Delete "$SMSTARTUP\InsightOps Desktop.lnk"
  DeleteRegKey HKCU "${UNKEY}"
  RMDir "$INSTDIR"
SectionEnd
