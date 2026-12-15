@echo off
rem MapPeek one-click package.
rem Flow: mappeek-idea\project.properties is the single source of truth.
rem   1) build.ps1 syncs version + release metadata into plugin.xml, RELEASE_NOTES.md,
rem      READMEs, marketplace description, mappeek-core pom.xml and MapPeek.VERSION
rem   2) mvn clean package rebuilds mappeek-core\target\mappeek.jar
rem   3) javac compiles the plugin against the IDEA install, then packs dist\mappeek-idea.zip
rem   4) javap verifies the VERSION constant inside mappeek.jar equals plugin.version
setlocal EnableExtensions

rem ===== Machine-specific paths. Override with env vars if needed. =====
if not defined MAPEEK_JDK  set "MAPEEK_JDK=D:\Java\jdk-21.0.11"
if not defined MAPEEK_IDEA set "MAPEEK_IDEA=D:\JetBrains\IntelliJ IDEA 2026.1.3"
if not defined MAPEEK_MVN  set "MAPEEK_MVN=E:\apache-maven-3.9.16\bin\mvn.cmd"
rem ====================================================================

set "ROOT=%~dp0"
set "ROOT=%ROOT:~0,-1%"

echo.
echo === MapPeek build ===

if not exist "%MAPEEK_JDK%\bin\javac.exe" (
    echo [ERROR] JDK not found: %MAPEEK_JDK%
    echo         Edit MAPEEK_JDK at the top of this script, or set the env var.
    exit /b 1
)
if not exist "%MAPEEK_IDEA%\lib" (
    echo [ERROR] IntelliJ IDEA not found: %MAPEEK_IDEA%
    echo         Edit MAPEEK_IDEA at the top of this script.
    exit /b 1
)
if not exist "%MAPEEK_MVN%" (
    echo [ERROR] Maven not found: %MAPEEK_MVN%
    echo         Edit MAPEEK_MVN at the top of this script.
    exit /b 1
)

set "JAVA_HOME=%MAPEEK_JDK%"
set "PATH=%JAVA_HOME%\bin;%PATH%"

if not exist "%ROOT%\mappeek-idea\build.ps1" (
    echo [ERROR] build.ps1 not found: %ROOT%\mappeek-idea\build.ps1
    exit /b 1
)

echo [1/1] Sync metadata, build core jar, compile plugin, pack zip ...
powershell -NoProfile -ExecutionPolicy Bypass -File "%ROOT%\mappeek-idea\build.ps1" -IdeaHome "%MAPEEK_IDEA%" -JdkHome "%MAPEEK_JDK%" -Mvn "%MAPEEK_MVN%"
if errorlevel 1 (
    echo [FAILED] plugin packaging failed
    exit /b 1
)

set "ZIP=%ROOT%\mappeek-idea\dist\mappeek-idea.zip"
if not exist "%ZIP%" (
    echo [FAILED] zip not generated
    exit /b 1
)

echo.
echo === DONE ===
echo Package: %ZIP%
echo Install: IDEA - Settings - Plugins - gear icon - Install Plugin from Disk
echo.

if /i "%~1"=="/open" explorer "%ROOT%\mappeek-idea\dist"
exit /b 0
