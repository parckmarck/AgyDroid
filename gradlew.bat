@echo off
setlocal enabledelayedexpansion
rem AgyDroid Gradle Launcher for Windows (GPL-3.0-or-later)

set "APP_HOME=%~dp0"
set "WRAPPER_JAR=%APP_HOME%gradle\wrapper\gradle-wrapper.jar"
set "GRADLE_VERSION=8.11.1"
set "GRADLE_SHA256=f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6"
set "GRADLE_URL=https://services.gradle.org/distributions/gradle-%GRADLE_VERSION%-bin.zip"

if defined JAVA_HOME (
    set "JAVA_BIN=%JAVA_HOME%\bin\java.exe"
) else (
    set "JAVA_BIN=java.exe"
)

if exist "%WRAPPER_JAR%" (
    "%JAVA_BIN%" -Xmx64m -Xms64m -classpath "%WRAPPER_JAR%" org.gradle.wrapper.GradleWrapperMain %*
    exit /b %ERRORLEVEL%
)

if defined GRADLE_USER_HOME (
    set "CACHE_ROOT=%GRADLE_USER_HOME%\wrapper\dists\agydroid-gradle-%GRADLE_VERSION%"
) else (
    set "CACHE_ROOT=%USERPROFILE%\.gradle\wrapper\dists\agydroid-gradle-%GRADLE_VERSION%"
)

set "GRADLE_BAT=%CACHE_ROOT%\gradle-%GRADLE_VERSION%\bin\gradle.bat"
if not exist "%GRADLE_BAT%" (
    powershell -NoProfile -ExecutionPolicy Bypass -Command ^
        "$ErrorActionPreference = 'Stop'; New-Item -ItemType Directory -Force -Path '%CACHE_ROOT%' | Out-Null; $zip = '%CACHE_ROOT%\gradle.zip'; Invoke-WebRequest -Uri '%GRADLE_URL%' -OutFile $zip; $hash = (Get-FileHash -Algorithm SHA256 $zip).Hash.ToLower(); if ($hash -ne '%GRADLE_SHA256%') { Remove-Item -Force $zip; throw 'Gradle SHA-256 mismatch' }; Expand-Archive -Force -Path $zip -DestinationPath '%CACHE_ROOT%'" || exit /b 1
)

call "%GRADLE_BAT%" -p "%APP_HOME%" %*
exit /b %ERRORLEVEL%
