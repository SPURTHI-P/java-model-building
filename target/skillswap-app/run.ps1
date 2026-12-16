$ErrorActionPreference = "Stop"

$java = Get-Command java -ErrorAction SilentlyContinue
if (-not $java) {
    throw "Java was not found on PATH. Install nothing through this script; configure your existing JDK."
}

$applicationJar = Join-Path $PSScriptRoot "skillswap.jar"
$mysqlDriver = Join-Path $PSScriptRoot "lib\mysql-connector-j.jar"
if (-not (Test-Path -LiteralPath $applicationJar) -or -not (Test-Path -LiteralPath $mysqlDriver)) {
    throw "Build the application first by running .\build.ps1 from the project directory."
}

Push-Location $PSScriptRoot
try {
    & $java.Source --add-modules jdk.httpserver -cp "$applicationJar;$mysqlDriver" edu.skillswap.web.SkillSwapServer
    exit $LASTEXITCODE
}
finally {
    Pop-Location
}
