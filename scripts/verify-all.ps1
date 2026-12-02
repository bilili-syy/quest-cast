param(
    [switch]$SkipAndroid,
    [switch]$SkipDesktop,
    [string]$VersionName = "1.0.0",
    [int]$VersionCode = 100,
    [string]$UpdateManifestUrl = "",
    [ValidateSet("release", "debug")]
    [string]$BuildMode = "release"
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot

$GitCommit = "dev"
try {
    $sha = (git -C $RepoRoot rev-parse --short HEAD 2>$null)
    if ($LASTEXITCODE -eq 0 -and -not [string]::IsNullOrWhiteSpace($sha)) {
        $GitCommit = $sha.Trim()
    }
} catch {}

Write-Host "========================================" -ForegroundColor Cyan
Write-Host " QuestLinkCast Full Verification Suite  " -ForegroundColor Cyan
Write-Host " Version: $VersionName ($VersionCode) | Commit: $GitCommit | Mode: $BuildMode" -ForegroundColor Cyan
Write-Host "========================================" -ForegroundColor Cyan

if (-not $SkipDesktop) {
    Write-Host "`n[1/3] Verifying Go Desktop Agent (Windows + Linux vet, race tests, buildinfo ldflags)..." -ForegroundColor Yellow
    Push-Location (Join-Path $RepoRoot "desktop-agent")
    try {
        go vet ./...
        if ($LASTEXITCODE -ne 0) { throw "go vet (windows) failed" }

        $prevGOOS = $env:GOOS
        $prevGOARCH = $env:GOARCH
        try {
            $env:GOOS = "linux"
            $env:GOARCH = "amd64"
            go vet ./...
            if ($LASTEXITCODE -ne 0) { throw "go vet (linux/amd64) failed" }
        } finally {
            $env:GOOS = $prevGOOS
            $env:GOARCH = $prevGOARCH
        }

        $prevSkipExplorer = $env:QUESTCAST_SKIP_EXPLORER
        try {
            $env:QUESTCAST_SKIP_EXPLORER = "1"
            go test -v -race -count=1 ./...
            if ($LASTEXITCODE -ne 0) { throw "go test failed" }
        } finally {
            $env:QUESTCAST_SKIP_EXPLORER = $prevSkipExplorer
        }

        New-Item -ItemType Directory -Force -Path "bin" | Out-Null
        $ldflags = @(
            "-X questcast-desktop/internal/buildinfo.Version=$VersionName",
            "-X questcast-desktop/internal/buildinfo.BuildNumber=$VersionCode",
            "-X questcast-desktop/internal/buildinfo.Commit=$GitCommit",
            "-X questcast-desktop/internal/buildinfo.BuildMode=$BuildMode"
        )
        if (-not [string]::IsNullOrWhiteSpace($UpdateManifestUrl)) {
            $ldflags += "-X questcast-desktop/internal/buildinfo.DefaultUpdateURL=$UpdateManifestUrl"
        }
        $ldflagsStr = $ldflags -join " "
        go build -ldflags $ldflagsStr -o "bin\questcast-desktop.exe" ./cmd/questcast-desktop
        if ($LASTEXITCODE -ne 0) { throw "go build failed" }

        $exe = Get-Item "bin\questcast-desktop.exe"
        Write-Host "[OK] Desktop agent built: $($exe.FullName) ($($exe.Length) bytes)" -ForegroundColor Green
    } finally {
        Pop-Location
    }
}

Write-Host "`n[2/3] Verifying Web Consoles (JS syntax & security hygiene)..." -ForegroundColor Yellow
node --check (Join-Path $RepoRoot "desktop-agent\web\app.js")
if ($LASTEXITCODE -ne 0) { throw "desktop-agent/web/app.js syntax check failed" }
node -e "const fs=require('fs');const p=process.argv[1];const html=fs.readFileSync(p,'utf8');const m=html.match(/<script>([\s\S]*?)<\/script>/);if(!m)process.exit(1);new Function(m[1]);if(html.includes('?token=')){console.error('Query token found!');process.exit(2);}console.log('[OK] Embedded web JS syntax & security hygiene passed');" (Join-Path $RepoRoot "android-app\app\src\main\assets\web\index.html")
if ($LASTEXITCODE -ne 0) { throw "android-app embedded web check failed" }

if (-not $SkipAndroid) {
    Write-Host "`n[3/3] Verifying Android Unified App (Quest / Phone / TV)..." -ForegroundColor Yellow
    $Jdk17 = "C:\Users\10750\AppData\Local\Programs\Microsoft\jdk-17.0.10.7-hotspot"
    if (Test-Path $Jdk17) {
        $env:JAVA_HOME = $Jdk17
    }

    Push-Location (Join-Path $RepoRoot "android-app")
    try {
        $gradleArgs = @(
            "-PappVersionName=$VersionName",
            "-PappVersionCode=$VersionCode",
            "-PbuildCommit=$GitCommit"
        )
        if (-not [string]::IsNullOrWhiteSpace($UpdateManifestUrl)) {
            $gradleArgs += "-PupdateManifestUrl=$UpdateManifestUrl"
        }

        & .\gradlew.bat testDebugUnitTest --console=plain @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw "Android unit tests failed" }

        & .\gradlew.bat assembleDebug --console=plain @gradleArgs
        if ($LASTEXITCODE -ne 0) { throw "Android assembleDebug failed" }

        $apk = Get-Item "app\build\outputs\apk\debug\app-debug.apk"
        Write-Host "[OK] Android APK built: $($apk.FullName) ($($apk.Length) bytes)" -ForegroundColor Green
    } finally {
        Pop-Location
    }
}

Write-Host "`nALL CHECKS PASSED!" -ForegroundColor Green
