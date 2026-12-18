Unicode True
!include "MUI2.nsh"
Name "ClipBridge"
!ifndef OUTPUT_DIR
  !define OUTPUT_DIR "..\dist"
!endif
OutFile "${OUTPUT_DIR}\ClipBridge-Setup.exe"
InstallDir "$LOCALAPPDATA\Programs\ClipBridge"
RequestExecutionLevel user
SetCompressor /SOLID lzma
SetCompressorDictSize 16
VIProductVersion "1.1.0.0"
VIAddVersionKey "ProductName" "ClipBridge"
VIAddVersionKey "FileDescription" "Установка ClipBridge"
VIAddVersionKey "FileVersion" "1.1.0"
VIAddVersionKey "LegalCopyright" "ClipBridge"
!define MUI_ICON "ClipBridge\ClipBridge.ico"
!define MUI_UNICON "ClipBridge\ClipBridge.ico"
!define MUI_ABORTWARNING
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_RUN "$INSTDIR\ClipBridge.exe"
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "Russian"
!define UNINST "Software\Microsoft\Windows\CurrentVersion\Uninstall\ClipBridge"
Section
  SetShellVarContext current
  SetOutPath "$INSTDIR"
  File "${OUTPUT_DIR}\ClipBridge.exe"
  WriteUninstaller "$INSTDIR\Uninstall-ClipBridge.exe"
  CreateShortcut "$SMPROGRAMS\ClipBridge.lnk" "$INSTDIR\ClipBridge.exe"
  WriteRegStr HKCU "${UNINST}" "DisplayName" "ClipBridge"
  WriteRegStr HKCU "${UNINST}" "DisplayVersion" "1.1.0"
  WriteRegStr HKCU "${UNINST}" "DisplayIcon" "$INSTDIR\ClipBridge.exe"
  WriteRegStr HKCU "${UNINST}" "UninstallString" '"$INSTDIR\Uninstall-ClipBridge.exe"'
  WriteRegDWORD HKCU "${UNINST}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINST}" "NoRepair" 1
SectionEnd

Section "Uninstall"
  SetShellVarContext current
  ClearErrors
  Delete "$INSTDIR\ClipBridge.exe"
  IfErrors 0 +3
    MessageBox MB_OK|MB_ICONEXCLAMATION "Сначала закройте ClipBridge через меню в трее." /SD IDOK
    Abort
  Delete "$SMPROGRAMS\ClipBridge.lnk"
  Delete "$INSTDIR\Uninstall-ClipBridge.exe"
  RMDir "$INSTDIR"
  DeleteRegKey HKCU "${UNINST}"
  DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "ClipBridge"
SectionEnd
