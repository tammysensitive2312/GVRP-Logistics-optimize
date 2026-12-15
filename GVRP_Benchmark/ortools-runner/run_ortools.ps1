param(
    [int]$TimeLimitS = 30,
    [string]$Delta = "0.124",
    [string]$Arms = "ORT_M0,ORT_M1",
    [long]$CoeffScaleK = 20,
    [string]$FirstSolution = "PATH_CHEAPEST_ARC",
    [string[]]$WarmStartDir = @(),
    [string]$OutDir = "",
    [string]$InstancesDir = "",
    [string]$BundlesDir = "",
    [string[]]$Instances = @(),
    [switch]$SkipBuild
)

$ErrorActionPreference = "Stop"

$runnerDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = (Resolve-Path (Join-Path $runnerDir "..\..")).Path

if (-not $InstancesDir) {
    $InstancesDir = Join-Path $repoRoot "GVRP_Benchmark\datasets\solomon\raw\instances"
}
if (-not $BundlesDir) {
    $BundlesDir = Join-Path $repoRoot "GVRP_Engine_API\target\exp\e1\bundles"
}
if (-not $OutDir) {
    $OutDir = Join-Path $runnerDir "target\ortools-batch"
}

if (-not $SkipBuild) {
    Push-Location $runnerDir
    try {
        & .\mvnw.cmd -o -q package
        if ($LASTEXITCODE -ne 0) {
            throw "Offline Maven build failed with exit code $LASTEXITCODE"
        }
    }
    finally {
        Pop-Location
    }
}

$jarPath = Join-Path $runnerDir "target\ortools-runner-0.1.0.jar"
$libGlob = Join-Path $runnerDir "target\lib\*"
if (-not (Test-Path $jarPath)) {
    throw "Runner JAR not found at $jarPath. Run without -SkipBuild first."
}

if ($Instances.Count -gt 0) {
    $instanceFiles = foreach ($inst in $Instances) {
        $p = Join-Path $InstancesDir "$inst.txt"
        if (-not (Test-Path $p)) {
            throw "Instance file not found: $p"
        }
        Get-Item $p
    }
} else {
    $instanceFiles = Get-ChildItem -Path $InstancesDir -Filter "*.txt" -File | Sort-Object Name
}

if ($instanceFiles.Count -eq 0) {
    throw "No Solomon instance files found under $InstancesDir"
}

$instancesArg = ($instanceFiles | ForEach-Object { $_.FullName }) -join ","

$javaExe = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
$cp = "$jarPath;$libGlob"

Write-Host "Running SolomonOrToolsRunner on $($instanceFiles.Count) instance(s), arms=$Arms, delta=$Delta, timeLimitS=$TimeLimitS, K=$CoeffScaleK, firstSolution=$FirstSolution, warmStartDir=$($WarmStartDir -join ',') -> $OutDir"
$runnerArgs = @(
    "--instances", $instancesArg,
    "--arms", $Arms,
    "--delta", $Delta,
    "--time-limit-s", $TimeLimitS,
    "--coeff-scale-k", $CoeffScaleK,
    "--first-solution", $FirstSolution,
    "--out", $OutDir,
    "--bundles-dir", $BundlesDir
)
if ($WarmStartDir.Count -gt 0) {
    $runnerArgs += @("--warm-start-dir", ($WarmStartDir -join ","))
}

& $javaExe -cp $cp org.truong.gvrp.benchmark.SolomonOrToolsRunner @runnerArgs

exit $LASTEXITCODE
