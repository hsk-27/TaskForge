@echo off
setlocal
echo ========================================================
echo  TaskForge Engine - Low-Resource Eco-Mode Launcher
echo  JVM Memory Limit: 256MB ^| Background Thread Priority: Low
echo ========================================================

set SCRIPT_DIR=%~dp0
set BACKEND_DIR=%SCRIPT_DIR%backend
set BACKEND_JAR=%BACKEND_DIR%\target\taskforge-backend-1.0.0.jar

if "%1"=="clean" (
    echo [INFO] Purging local database files for pristine zero-job startup...
    if exist "%SCRIPT_DIR%data" rmdir /s /q "%SCRIPT_DIR%data"
    if exist "%BACKEND_DIR%\data" rmdir /s /q "%BACKEND_DIR%\data"
)

set NEEDS_BUILD=0
if not exist "%BACKEND_JAR%" (
    set NEEDS_BUILD=1
) else (
    powershell -NoProfile -Command "$jar=(Get-Item '%BACKEND_JAR%').LastWriteTimeUtc; $src=Get-ChildItem -Path '%BACKEND_DIR%\src','%BACKEND_DIR%\pom.xml' -Recurse -File | Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1; if ($src -and $src.LastWriteTimeUtc -gt $jar) { exit 1 } else { exit 0 }"
    if errorlevel 1 set NEEDS_BUILD=1
)

if "%NEEDS_BUILD%"=="1" (
    echo [INFO] Packaging backend JAR for optimal low-memory startup...
    pushd "%BACKEND_DIR%"
    call mvn clean package -DskipTests
    if errorlevel 1 (
        popd
        exit /b 1
    )
    popd
)

echo [1/2] Starting TaskForge Backend with bounded heap (-Xms64m -Xmx256m)...
pushd "%SCRIPT_DIR%"
start "TaskForge Backend (Eco-Mode)" java -Xms64m -Xmx256m -XX:+UseG1GC -Dspring.profiles.active=local -Dtaskforge.engine.eco-mode=true -Dtaskforge.engine.worker-count=2 -jar "%BACKEND_JAR%"
popd

echo [2/2] Starting TaskForge Frontend dev server...
pushd "%SCRIPT_DIR%frontend"
start "TaskForge Frontend" cmd /c "npm.cmd run dev"
popd

echo.
echo ========================================================
echo  TaskForge is running in PC-Safe Eco-Mode!
echo  Backend API & Swagger: http://localhost:8080/swagger-ui.html
echo  Frontend Dashboard:    http://localhost:5173
echo ========================================================
