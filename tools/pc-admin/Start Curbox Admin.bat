@echo off
title Curbox Admin
cd /d "%~dp0"

rem Find a Java 17 or newer: JAVA_HOME first, then a JDK under %USERPROFILE%\jdks, then PATH.
set "JAVA_EXE="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if not defined JAVA_EXE (
  for /d %%D in ("%USERPROFILE%\jdks\jdk-*") do if exist "%%D\bin\java.exe" set "JAVA_EXE=%%D\bin\java.exe"
)
if not defined JAVA_EXE set "JAVA_EXE=java"

set "JAVAC_EXE=%JAVA_EXE:java.exe=javac.exe%"
if "%JAVA_EXE%"=="java" set "JAVAC_EXE=javac"
set "CLASSES=%TEMP%\curbox-admin-classes"
if exist "%CLASSES%" rmdir /s /q "%CLASSES%"
"%JAVAC_EXE%" --release 17 -encoding UTF-8 -d "%CLASSES%" *.java
if errorlevel 1 (
  echo Compiling Curbox Admin failed. Press any key to close this window.
  pause >nul
  exit /b 1
)

start "" "http://localhost:8787"
"%JAVA_EXE%" -cp "%CLASSES%" CurboxAdmin
echo.
echo Curbox Admin stopped. Press any key to close this window.
pause >nul
