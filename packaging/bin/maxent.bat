@echo off
setlocal
set "MAXENT_JAVA=java.exe"
if defined JAVA_HOME set "MAXENT_JAVA=%JAVA_HOME%\bin\java.exe"
"%MAXENT_JAVA%" -Djava.awt.headless=true -jar "%~dp0maxent-matrix.jar" %*
exit /b %ERRORLEVEL%
