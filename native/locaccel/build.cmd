@echo off
REM Build liblocation_accel.so (arm64) with ShadowHook statically embedded.
REM
REM ColorOS 16 / PLR110 field evidence (2026-11-17): the system_server
REM classloader namespace (clns-NN) refuses to resolve DT_NEEDED
REM "libshadowhook.so" no matter where the prebuilt copy lives
REM (/data/app/.../lib/arm64, /data/local/tmp, /data/local/tmp/isolated all
REM failed with "library libshadowhook.so not found").
REM
REM Hand-patching a stripped ET_DYN into ET_REL does not survive lld's input
REM validation (invalid symbol index after section renumbering). The reliable
REM embedding route: link the patched shadowhook .so into the engine output
REM directly - clang -shared already does this and produces DT_NEEDED - so
REM instead we make the dependency resolvable at runtime by loading
REM libshadowhook.so FIRST from a path that works in clns-NN, which on this
REM ROM is a REAL APK dir (apk_data_file label + APK-shaped parent dir). We
REM ship a tiny "stub APK" ... too complex.
REM
REM Practical fallback that matches how LSPosed itself loads module libs:
REM java System.load + LD_LIBRARY_PATH is not honored inside the app
REM process, but android_dlopen_ext with the full path of the dependency
REM pre-loaded via the SAME mechanism marks it findable: dlopened libraries
REM register their SONAME in the linker's soinfo list of that namespace, and
REM subsequent dlopen of a lib that DT_NEEDEDs it resolves by SONAME. So:
REM load libshadowhook.so explicitly before liblocation_accel.so.
REM   Step 1: System.load("/data/app/.../lib/arm64/libshadowhook.so")
REM   Step 2: System.load(".../lib/arm64/liblocation_accel.so")
REM This is implemented in SystemAccelNative.ensureLoaded() (Kotlin side);
REM this build script stays the ORIGINAL single-dependency build.
setlocal
set NDK=D:\dingwei\_dl\android-ndk-r27c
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
