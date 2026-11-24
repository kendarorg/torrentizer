$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot

# Pick a JDK >= 21: JAVA_HOME if valid, else the newest one in ~/.jdks, else whatever 'java' resolves to.
function Find-Jdk {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) { return $env:JAVA_HOME }
    $dir = Join-Path $env:USERPROFILE '.jdks'
    if (Test-Path $dir) {
        $best = Get-ChildItem $dir -Directory |
            Where-Object { $_.Name -match '(\d+)[.\d_]*$' -and [int]$Matches[1] -ge 21 -and (Test-Path (Join-Path $_.FullName 'bin\java.exe')) } |
            Sort-Object { [version](($_.Name -replace '^[^\d]*', '') -replace '_', '.') } -Descending | Select-Object -First 1
        if ($best) { return $best.FullName }
    }
    return $null
}

$jdk = Find-Jdk
if ($jdk) { $env:JAVA_HOME = $jdk; $env:PATH = "$jdk\bin;$env:PATH" }

$jar = Join-Path $root 'target\torrentizer-1.0.jar'
if (-not (Test-Path $jar)) {
    Push-Location $root
    mvn -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { Pop-Location; exit $LASTEXITCODE }
    Pop-Location
}
$java = if ($jdk) { Join-Path $jdk 'bin\java.exe' } else { 'java' }
& $java -jar $jar @args
exit $LASTEXITCODE
