param (
    [switch]$Clean
)

Write-Host "========================================================" -ForegroundColor Cyan
Write-Host " TaskForge Engine - Low-Resource Eco-Mode Launcher" -ForegroundColor Green
Write-Host " JVM Memory Limit: 256MB | Background Thread Priority: Low" -ForegroundColor Yellow
Write-Host "========================================================" -ForegroundColor Cyan

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$BackendDir = Join-Path $ScriptDir "backend"
$BackendJar = Join-Path $BackendDir "target\taskforge-backend-1.0.0.jar"

if ($Clean) {
    foreach ($DataDir in @((Join-Path $ScriptDir "data"), (Join-Path $BackendDir "data"))) {
        if (Test-Path $DataDir) {
            Write-Host "[INFO] Purging local database files ($DataDir) for pristine zero-job startup..." -ForegroundColor Yellow
            Remove-Item $DataDir -Recurse -Force
        }
    }
}

$NeedsBuild = -not (Test-Path $BackendJar)
if (-not $NeedsBuild) {
    $JarTime = (Get-Item $BackendJar).LastWriteTimeUtc
    $LatestSource = Get-ChildItem -Path (Join-Path $BackendDir "src"), (Join-Path $BackendDir "pom.xml") -Recurse -File |
        Sort-Object LastWriteTimeUtc -Descending |
        Select-Object -First 1
    if ($LatestSource -and $LatestSource.LastWriteTimeUtc -gt $JarTime) {
        Write-Host "[INFO] Detected backend source changes newer than existing JAR; rebuilding..." -ForegroundColor Yellow
        $NeedsBuild = $true
    }
}

if ($NeedsBuild) {
    Write-Host "[INFO] Packaging backend JAR for optimal low-memory startup..." -ForegroundColor Yellow
    Push-Location $BackendDir
    try {
        mvn clean package -DskipTests
        if ($LASTEXITCODE -ne 0) {
            throw "Backend Maven build failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
    }
}

Write-Host "[1/2] Starting TaskForge Backend with bounded heap (-Xms64m -Xmx256m)..." -ForegroundColor Cyan
Start-Process java -WorkingDirectory $ScriptDir -ArgumentList "-Xms64m", "-Xmx256m", "-XX:+UseG1GC", "-Dspring.profiles.active=local", "-Dtaskforge.engine.eco-mode=true", "-Dtaskforge.engine.worker-count=2", "-jar", "`"$BackendJar`"" -WindowStyle Minimized

Write-Host "[2/2] Starting TaskForge Frontend dev server..." -ForegroundColor Cyan
$FrontendDir = Join-Path $ScriptDir "frontend"
Start-Process npm.cmd -WorkingDirectory $FrontendDir -ArgumentList "run", "dev"

Write-Host ""
Write-Host "========================================================" -ForegroundColor Cyan
Write-Host " TaskForge is running in PC-Safe Eco-Mode!" -ForegroundColor Green
Write-Host " Backend API & Swagger: http://localhost:8080/swagger-ui.html" -ForegroundColor White
Write-Host " Frontend Dashboard:    http://localhost:5173" -ForegroundColor White
Write-Host "========================================================" -ForegroundColor Cyan
