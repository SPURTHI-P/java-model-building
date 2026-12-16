$ErrorActionPreference = "Stop"

function Require-Command([string] $Name) {
    $command = Get-Command $Name -ErrorAction SilentlyContinue
    if (-not $command) {
        throw "Required JDK command '$Name' was not found on PATH. This script does not install or download software."
    }
    return $command.Source
}

$projectRoot = $PSScriptRoot
$javac = Require-Command "javac"
$jar = Require-Command "jar"
$mysqlDriver = Join-Path $env:USERPROFILE ".m2\repository\com\mysql\mysql-connector-j\8.4.0\mysql-connector-j-8.4.0.jar"
if (-not (Test-Path -LiteralPath $mysqlDriver)) {
    throw "The MySQL JDBC driver is not already cached at $mysqlDriver. No software was installed or downloaded."
}

$appDir = Join-Path $projectRoot "target\skillswap-app"
$targetDir = Join-Path $projectRoot "target"
$classes = Join-Path $appDir "classes"
$libraries = Join-Path $appDir "lib"
$javaSourceRoot = Join-Path $projectRoot "src\main\java"
$assetSource = Join-Path $projectRoot "src\main\webapp\assets"

foreach ($generatedPath in @($classes, $libraries, (Join-Path $appDir "assets"))) {
    if (Test-Path -LiteralPath $generatedPath) {
        Remove-Item -LiteralPath $generatedPath -Recurse -Force
    }
}
foreach ($obsoletePath in @(
        (Join-Path $targetDir "skillswap-war"),
        (Join-Path $targetDir "skillswap"),
        (Join-Path $targetDir "skillswap.war")
    )) {
    if (Test-Path -LiteralPath $obsoletePath) {
        Remove-Item -LiteralPath $obsoletePath -Recurse -Force
    }
}
New-Item -ItemType Directory -Force -Path $classes, $libraries, (Join-Path $appDir "assets") | Out-Null

$sources = @(Get-ChildItem -LiteralPath $javaSourceRoot -Recurse -Filter "*.java" |
    ForEach-Object { $_.FullName })
if ($sources.Count -eq 0) {
    throw "No Java source files were found under src\main\java."
}

& $javac --release 17 --add-modules jdk.httpserver -encoding UTF-8 -d $classes $sources
if ($LASTEXITCODE -ne 0) {
    throw "Java compilation failed with exit code $LASTEXITCODE."
}

Copy-Item -Path (Join-Path $assetSource "*") -Destination (Join-Path $appDir "assets") -Recurse -Force
Copy-Item -LiteralPath $mysqlDriver -Destination (Join-Path $libraries "mysql-connector-j.jar")
Copy-Item -LiteralPath (Join-Path $projectRoot "src\main\resources\db\schema.sql") `
    -Destination (Join-Path $appDir "schema.sql")
Copy-Item -LiteralPath (Join-Path $projectRoot "run.ps1") -Destination (Join-Path $appDir "run.ps1")

$applicationJar = Join-Path $appDir "skillswap.jar"
& $jar --create --file $applicationJar -C $classes .
if ($LASTEXITCODE -ne 0) {
    throw "Application packaging failed with exit code $LASTEXITCODE."
}

Write-Output "Build complete: $appDir"
Write-Output "Run the app with: .\target\skillswap-app\run.ps1"
