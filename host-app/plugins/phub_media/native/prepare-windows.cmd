@echo off
setlocal
if "%~1"=="" (
  echo Usage: prepare-windows.cmd output-directory 1>&2
  exit /b 2
)
set "PHUB_SDK=%~f1"
if not defined PHUB_MSYS_ROOT set "PHUB_MSYS_ROOT=C:\msys64"
if not exist "%PHUB_MSYS_ROOT%\usr\bin\make.exe" (
  echo Install MSYS2 make and set PHUB_MSYS_ROOT or supply PHUB_FFMPEG_ROOT.
  exit /b 1
)
if not defined VCToolsInstallDir (
  for /f "usebackq tokens=*" %%i in (`"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do call "%%i\VC\Auxiliary\Build\vcvars64.bat"
)
if not defined VCToolsInstallDir exit /b 1
set "MSYS2_PATH_TYPE=inherit"
set "MSYSTEM=MSYS"
set "CHERE_INVOKING=1"
pushd "%~dp0"
"%PHUB_MSYS_ROOT%\usr\bin\bash.exe" -lc "bash ./prepare-msvc.sh"
set "RESULT=%errorlevel%"
popd
exit /b %RESULT%
