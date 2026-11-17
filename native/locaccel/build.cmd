@echo off
REM Build liblocation_accel.so (arm64) from native/locaccel sources.
REM Requires: Android NDK r27c. As of 2026-11-17 the extracted copy at
REM D:\dingwei\_dl\ndk\ was deleted to reclaim space; re-extract the
REM retained zip D:\dingwei\_dl\ndk-r27c.zip before building, then
REM restore the path below (or point NDK at the new extract location).
REM Output:  app\src\main\jniLibs\arm64-v8a\liblocation_accel.so
REM NOTE: keep this file ASCII-only with CRLF line endings (cmd.exe batch).
setlocal
set NDK=D:\dingwei\_dl\ndk\android-ndk-r27c
set CLANG=%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\clang++.exe
set LIBDIR=D:\dingwei\_clone_Lili679280\app\src\main\jniLibs\arm64-v8a
set SRC=D:\dingwei\_clone_Lili679280\native\locaccel\jni\src

if not exist "%LIBDIR%" mkdir "%LIBDIR%"

REM bundled ShadowHook 2.0.1 dependency (extracted from v3 APK)
if exist "D:\dingwei\_dl\libs\libshadowhook.so" copy /Y "D:\dingwei\_dl\libs\libshadowhook.so" "%LIBDIR%\libshadowhook.so" >nul

REM -static-libstdc++ = c++_static: the APK does NOT ship libc++_shared.so, and a
REM shared-STL build makes System.loadLibrary fail inside system_server (HyperOS
REM device evidence). Verify below that DT_NEEDED contains no libc++_shared.
"%CLANG%" --target=aarch64-linux-android26 ^
  -O2 -fPIC -shared -std=c++17 ^
  -static-libstdc++ ^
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
REM Fail the build if libc++_shared.so shows up in NEEDED
"%NDK%\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" -d "%LIBDIR%\liblocation_accel.so" | findstr /c:"libc++_shared" >nul 2>&1
if not errorlevel 1 (
  echo ERROR: libc++_shared dependency detected - rebuild must be static
  exit /b 1
)
echo DEPENDENCY CHECK OK
endlocal
