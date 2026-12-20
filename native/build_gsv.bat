@echo off
setlocal
if "%ANDROID_HOME%"=="" set ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk
if "%NDK_VERSION%"=="" set NDK_VERSION=26.3.11579264
set NDK=%ANDROID_HOME%\ndk\%NDK_VERSION%
set CLANG=%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android24-clang.cmd
if "%RVC_QNN_SRC%"=="" (
  echo Set RVC_QNN_SRC to the C source file before running this script.
  exit /b 1
)
set QNNINC=%~dp0qnn_include
set OUT=%~dp0..\android\app\src\main\jniLibs\arm64-v8a\libgsv_qnn.so
"%CLANG%" -shared -fPIC -O2 ^
  -Wall -Wextra ^
  -I"%QNNINC%" ^
  %RVC_QNN_SRC% ^
  -llog -ldl -o "%OUT%"
if %errorlevel%==0 (
  echo BUILD OK: %OUT%
  dir "%OUT%"
) else (
  echo BUILD FAILED
)
