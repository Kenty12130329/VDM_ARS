@echo off
chcp 65001 > nul

call build.bat
if %ERRORLEVEL% neq 0 (
    echo Build failed.
    exit /b %ERRORLEVEL%
)

set PORT=%1
if "%PORT%"=="" set PORT=8080

echo Starting Web UI Server on http://localhost:%PORT%/ ...
java -Dfile.encoding=UTF-8 -cp "bin;jar\vdmj-4.6.0.jar" com.fujitsu.robot.ArsWebServer %PORT%
