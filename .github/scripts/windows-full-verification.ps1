param([int]$DiagnosticDelaySeconds = 1200)

$ErrorActionPreference = 'Stop'
$diagnostics = Join-Path $PWD.Path 'build/reports/ci/windows'
$jcmd = Join-Path $env:JAVA_HOME 'bin/jcmd.exe'

# Capture the Gradle worker stacks before Actions stops the verification step.
$watchdog = Start-Job -ArgumentList $DiagnosticDelaySeconds, $diagnostics, $jcmd -ScriptBlock {
    param($delay, $outputDirectory, $javaDiagnostics)

    Start-Sleep -Seconds $delay
    New-Item -ItemType Directory -Path $outputDirectory -Force | Out-Null
    $processes = & $javaDiagnostics -l | Where-Object {
        $_ -match '^\d+\s+(worker\.org\.gradle\.process\.internal\.worker\.GradleWorkerMain|org\.gradle\.launcher\.daemon\.bootstrap\.GradleDaemon)\b'
    }
    "Gradle processes at $(Get-Date -Format o):" | Set-Content (Join-Path $outputDirectory 'processes.txt')
    foreach ($process in $processes) {
        $processId = ($process -split '\s+')[0]
        $process | Add-Content (Join-Path $outputDirectory 'processes.txt')
        & $javaDiagnostics $processId Thread.print 2>&1 |
            Out-File (Join-Path $outputDirectory "threads-$processId.txt")
    }
}

try {
    & .\gradlew.bat clean check resolveAllDependencies build-logic:resolveAllDependencies `
        -PjgnashTestProgress --warning-mode=fail --no-daemon --stacktrace
    $gradleExit = $LASTEXITCODE
} finally {
    Stop-Job $watchdog
    Receive-Job $watchdog -ErrorAction Continue
    Remove-Job $watchdog
}

exit $gradleExit
