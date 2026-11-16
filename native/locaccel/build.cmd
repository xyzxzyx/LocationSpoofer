@echo off
REM Build liblocation_accel.so (arm64) from native/locaccel sources.
REM Requires: Android NDK r27c at D:\dingwei\_dl\ndk\android-ndk-r27c
REM Output:  app\src\main\jniLibs\arm64-v8a\liblocation_accel.so
setlocal
set NDK=D:\dingwei\_dl\ndk\android-ndk-r27c
set CLANG=%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\clang++.exe
set LIBDIR=D:\dingwei\_clone_Lili679280\app\src\main\jniLibs\arm64-v8a
set SRC=D:\dingwei\_clone_Lili679280\native\locaccel\jni\src

if not exist "%LIBDIR%" mkdir "%LIBDIR%"

REM bundled ShadowHook 2.0.1 dependency (extracted from v3 APK)
if exist "D:\dingwei\_dl\libs\libshadowhook.so" copy /Y "D:\dingwei\_dl\libs\libshadowhook.so" "%LIBDIR%\libshadowhook.so" >nul

"%CLANG%" --target=aarch64-linux-android26 ^
  -O2 -fPIC -shared -std=c++17 ^
  -ffunction-sections -fdata-sections -Wl,--gc-sections ^
  -Wl,-soname,liblocation_accel.so ^
  -I"%SRC%" -L"%LIBDIR%" ^
  %SRC%\elf64.cpp %SRC%\locate.cpp %SRC%\stream.cpp %SRC%\hooks.cpp ^
  -llog -lshadowhook ^
  -o "%LIBDIR%\liblocation_accel.so"

if errorlevel 1 (
  echo BUILD FAILED
  exit /b 1
)
echo BUILD OK
"%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" -d "%LIBDIR%\liblocation_accel.so" | findstr /c:"NEEDED"
endlocal
