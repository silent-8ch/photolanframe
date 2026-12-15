@echo off
rem Starts the Photo Wall host on this Windows PC (Ctrl-C stops it). Extra arguments are passed on,
rem e.g.  run-host.bat --data D:\some\other\dir
rem Needs a JDK 17 or 21 (set PHOTOWALL_JAVA_HOME to choose one), ffmpeg on the PATH, and
rem Bonjour (dns-sd.exe) so the frames find the host by themselves.
setlocal
if defined PHOTOWALL_JAVA_HOME set "JAVA_HOME=%PHOTOWALL_JAVA_HOME%"
rem Gradle 8.11 cannot run on a JDK newer than 23: prefer an installed 17 or 21
if not defined PHOTOWALL_JAVA_HOME for /d %%D in ("%ProgramFiles%\Eclipse Adoptium\jdk-21*" "%ProgramFiles%\Eclipse Adoptium\jdk-17*") do set "JAVA_HOME=%%D"
cd /d "%~dp0.."
call "%~dp0..\gradlew.bat" -q :desktop:installDist
if errorlevel 1 exit /b 1
rem run from desktop\ so the default state directory is desktop\host-data
cd /d "%~dp0"
call "%~dp0build\install\photowall-host\bin\photowall-host.bat" %*
