@echo off
setlocal
set "MAXENT_JAVA=java.exe"
set "MAXENT_JAVAW=javaw.exe"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "MAXENT_JAVA=%JAVA_HOME%\bin\java.exe"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javaw.exe" set "MAXENT_JAVAW=%JAVA_HOME%\bin\javaw.exe"
if exist "%~dp0..\runtime\bin\java.exe" set "MAXENT_JAVA=%~dp0..\runtime\bin\java.exe"
if exist "%~dp0..\runtime\bin\javaw.exe" set "MAXENT_JAVAW=%~dp0..\runtime\bin\javaw.exe"
if "%~1"=="" goto desktop
"%MAXENT_JAVA%" -Djava.awt.headless=true -jar "%~dp0maxent-matrix.jar" %*
exit /b %ERRORLEVEL%
:desktop
start "" /D "%~dp0." "%MAXENT_JAVAW%" -Dfile.encoding=UTF-8 -jar "maxent-matrix-desktop.jar"
exit /b %ERRORLEVEL%
