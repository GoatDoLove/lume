; Instalador do Lume. Só para o usuário atual: não pede administrador.
; makensis -DVERSION=1.0.0 -DBIN=..\target\release installer\lume.nsi
Unicode true
!include MUI2.nsh
!ifndef VERSION
  !define VERSION 1.0.0
!endif
!ifndef BIN
  !define BIN ..\target\release
!endif
Name "Lume"
OutFile "Lume-${VERSION}-instalador.exe"
InstallDir "$LOCALAPPDATA\Programs\Lume"
InstallDirRegKey HKCU "Software\Lume" "Pasta"
RequestExecutionLevel user
SetCompressor /SOLID lzma
VIProductVersion "${VERSION}.0"
VIAddVersionKey "ProductName" "Lume"
VIAddVersionKey "FileDescription" "Instalador do Lume"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "LegalCopyright" "Lume"
!define MUI_ICON lume.ico
!define MUI_UNICON lume.ico
!define MUI_FINISHPAGE_RUN "$INSTDIR\lume.exe"
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "PortugueseBR"
!insertmacro MUI_LANGUAGE "English"
!define UNINST "Software\Microsoft\Windows\CurrentVersion\Uninstall\Lume"

Function .onInit
  !insertmacro MUI_LANGDLL_DISPLAY
FunctionEnd

; Fecha o Lume aberto. O gravador é outro processo: ele percebe, salva o que estiver
; gravando e sai sozinho. Só depois disso o arquivo dele pode ser trocado.
!macro Fechar un
Function ${un}Fechar
  ; Caminho inteiro: o instalador roda da pasta Downloads, e ali um taskkill.exe plantado seria executado.
  nsExec::Exec '"$SYSDIR\taskkill.exe" /F /IM lume.exe'
  Pop $0
  StrCpy $1 0
  espera:
    Delete "$INSTDIR\lume.exe"
    Delete "$INSTDIR\lume-rec.exe"
    IfFileExists "$INSTDIR\lume.exe" ainda
    IfFileExists "$INSTDIR\lume-rec.exe" ainda fim
  ainda:
    IntOp $1 $1 + 1
    Sleep 250
    IntCmp $1 80 fim espera fim
  fim:
FunctionEnd
!macroend
!insertmacro Fechar ""
!insertmacro Fechar "un."

Section
  Call Fechar
  SetOutPath $INSTDIR
  File "${BIN}\lume.exe"
  File "${BIN}\lume-rec.exe"
  File /oname=LICENCAS.txt "LICENCAS.txt"
  WriteUninstaller "$INSTDIR\desinstalar.exe"
  CreateShortCut "$SMPROGRAMS\Lume.lnk" "$INSTDIR\lume.exe"
  WriteRegStr HKCU "Software\Lume" "Pasta" "$INSTDIR"
  WriteRegStr HKCU "${UNINST}" "DisplayName" "Lume"
  WriteRegStr HKCU "${UNINST}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNINST}" "DisplayIcon" "$INSTDIR\lume.exe"
  WriteRegStr HKCU "${UNINST}" "UninstallString" '"$INSTDIR\desinstalar.exe"'
  WriteRegDWORD HKCU "${UNINST}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINST}" "NoRepair" 1
SectionEnd

; Remove só o que instalou. Gravações e configuração ficam.
Section Uninstall
  Call un.Fechar
  Delete "$INSTDIR\lume.exe"
  Delete "$INSTDIR\lume-rec.exe"
  Delete "$INSTDIR\LICENCAS.txt"
  Delete "$INSTDIR\desinstalar.exe"
  RMDir "$INSTDIR"
  Delete "$SMPROGRAMS\Lume.lnk"
  DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "Lume"
  DeleteRegKey HKCU "${UNINST}"
  DeleteRegKey HKCU "Software\Lume"
SectionEnd
