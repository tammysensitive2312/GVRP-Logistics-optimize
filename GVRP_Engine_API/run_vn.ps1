param(
    [string]$InstanceGlob = "target/vn/instances/*.json",
    [string]$Fleet = "truck_only",
    [string]$Lambdas = "1,100,1000",
    [string]$Seeds = "1..5",
    [int]$Iterations = 2000,
    [int]$Threads = 1,
    [string]$OutDir = "target/vn/out",
    [switch]$SkipCompile
)

$ErrorActionPreference = "Stop"
$EngineDir = $PSScriptRoot
Push-Location $EngineDir
try {
    $resolved = Get-ChildItem -Path $InstanceGlob -File -ErrorAction SilentlyContinue | Sort-Object Name
    if (-not $resolved -or $resolved.Count -eq 0) {
        throw "No instance files matched '$InstanceGlob' under '$EngineDir'."
    }

    if (-not $SkipCompile) {
        & .\mvnw.cmd -q test-compile
        if ($LASTEXITCODE -ne 0) {
            throw "mvnw test-compile failed with exit code $LASTEXITCODE"
        }
    }

    $cpFile = Join-Path $EngineDir "target\cp.txt"
    if (-not (Test-Path $cpFile)) {
        & .\mvnw.cmd -q dependency:build-classpath "-Dmdep.outputFile=target/cp.txt"
        if ($LASTEXITCODE -ne 0) {
            throw "mvnw dependency:build-classpath failed with exit code $LASTEXITCODE"
        }
    }

    $depCp = (Get-Content $cpFile -Raw).Trim()
    $classesDir = Join-Path $EngineDir "target\classes"
    $testClassesDir = Join-Path $EngineDir "target\test-classes"
    $fullCp = "$testClassesDir;$classesDir;$depCp"

    $javaExe = "java"
    if ($env:JAVA_HOME) {
        $candidate = Join-Path $env:JAVA_HOME "bin\java.exe"
        if (Test-Path $candidate) {
            $javaExe = $candidate
        }
    }

    $instanceList = ($resolved | ForEach-Object { $_.FullName }) -join ","
    Write-Host "Running VnRoadEmissionExperiment on $($resolved.Count) instance(s), fleet=$Fleet, lambdas=$Lambdas, seeds=$Seeds, iterations=$Iterations, threads=$Threads, out=$OutDir"

    & $javaExe -cp $fullCp org.truong.gvrp_engine_api.experiment.VnRoadEmissionExperiment `
        --instances $instanceList `
        --fleet $Fleet `
        --lambdas $Lambdas `
        --seeds $Seeds `
        --iterations $Iterations `
        --threads $Threads `
        --out $OutDir
    if ($LASTEXITCODE -ne 0) {
        throw "VnRoadEmissionExperiment failed with exit code $LASTEXITCODE"
    }

    Write-Host "Done. Analyze with:"
    Write-Host "  python ..\GVRP_Benchmark\results\load-emission-2026-12-15\vn_analyze.py --in-dir $OutDir"
} finally {
    Pop-Location
}
