param([string]$JavaHome = $env:JAVA_HOME)
$ErrorActionPreference = 'Stop'
$repository = Split-Path $PSScriptRoot
if (-not $JavaHome) { throw 'JavaHome or JAVA_HOME is required (Java 21).' }
$java = Join-Path $JavaHome 'bin/java.exe'
$exampleJar = @(Get-ChildItem (Join-Path $PSScriptRoot 'build/libs') -Filter '*.jar' | Where-Object Name -NotLike '*-plain.jar')[0].FullName
$backendJar = @(Get-ChildItem (Join-Path $repository 'build/libs') -Filter '*.jar' | Where-Object Name -NotLike '*-plain.jar')[0].FullName
$workerJar = @(Get-ChildItem (Join-Path $repository 'worker/build/libs') -Filter '*.jar' | Where-Object Name -NotLike '*-plain.jar')[0].FullName
$suffix = [guid]::NewGuid().ToString('N').Substring(0,12)
$container = "easybpm-extension-smoke-$suffix"
$logs = Join-Path $repository "build/extension-classpath-smoke/$suffix"
New-Item -ItemType Directory -Force -Path $logs | Out-Null
try {
    $null = & docker run -d --name $container -e POSTGRES_USER=test -e POSTGRES_PASSWORD=classpath-test-only -e POSTGRES_DB=classpath_test -p '127.0.0.1::5432' postgres:16-alpine
    if ($LASTEXITCODE -ne 0) { throw 'Could not start the isolated smoke-test database.' }
    $ready = $false
    for ($i=0; $i -lt 45; $i++) {
        $null = & docker exec $container pg_isready -U test -d classpath_test 2>$null
        if ($LASTEXITCODE -eq 0) { $ready=$true; break }
        Start-Sleep -Seconds 1
    }
    if (-not $ready) { throw 'Smoke-test database readiness timed out.' }
    $binding = (& docker port $container '5432/tcp').Trim()
    if ($binding -notmatch '^127\.0\.0\.1:(\d+)$') { throw 'Unexpected local database port binding.' }
    $databasePort = $matches[1]
    foreach ($app in @(@{Name='backend';Jar=$backendJar;Main='com.easy.bpm.BpmApplicationKt'},@{Name='worker';Jar=$workerJar;Main='com.easy.bpm.worker.WorkerApplicationKt'})) {
        $socket = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback,0)
        $socket.Start(); $port = $socket.LocalEndpoint.Port; $socket.Stop()
        $start = [System.Diagnostics.ProcessStartInfo]::new()
        $start.FileName=$java; $start.WorkingDirectory=$repository
        $start.UseShellExecute=$false; $start.CreateNoWindow=$true; $start.WindowStyle=[System.Diagnostics.ProcessWindowStyle]::Hidden
        $start.RedirectStandardOutput=$true; $start.RedirectStandardError=$true
        $arguments = @("-Dloader.path=$exampleJar","-Dloader.main=$($app.Main)",'-cp',$app.Jar,'org.springframework.boot.loader.launch.PropertiesLauncher',
            '--server.address=127.0.0.1',"--server.port=$port", "--spring.datasource.url=jdbc:postgresql://127.0.0.1:$databasePort/classpath_test",
            '--spring.datasource.username=test','--spring.datasource.password=classpath-test-only','--spring.flyway.enabled=true','--spring.jpa.hibernate.ddl-auto=none',
            '--spring.rabbitmq.listener.simple.auto-startup=false','--spring.rabbitmq.listener.direct.auto-startup=false',
            '--easybpm.extensions.runtime.enabled=false','--easybpm.security.enabled=false','--easybpm.test-data.enabled=false',
            '--logging.level.root=WARN','--logging.level.org.hibernate=WARN')
        foreach($argument in $arguments) { $start.ArgumentList.Add($argument) }
        $process = [System.Diagnostics.Process]::new(); $process.StartInfo=$start
        $null=$process.Start(); $stdout=$process.StandardOutput.ReadToEndAsync(); $stderr=$process.StandardError.ReadToEndAsync()
        try {
            $verified=$false; $deadline=[DateTime]::UtcNow.AddSeconds(100)
            while([DateTime]::UtcNow -lt $deadline -and -not $process.HasExited) {
                try {
                    $catalog=Invoke-RestMethod -Uri "http://127.0.0.1:$port/extensions" -TimeoutSec 2
                    if (@($catalog.extensions | Where-Object { $_.id -eq 'org.example.customer' -and $_.version -eq '1.0.0' -and $_.actionCount -eq 1 }).Count -eq 1) { $verified=$true; break }
                } catch { }
                Start-Sleep -Milliseconds 500
            }
            if(-not $verified) { throw "External provider not discovered by packaged $($app.Name). Inspect generated smoke logs." }
            Write-Output "PASS packaged $($app.Name): PropertiesLauncher discovered the external example JAR, runtime disabled."
        } finally {
            if(-not $process.HasExited) { $process.Kill($true) }
            $process.WaitForExit()
            [System.IO.File]::WriteAllText((Join-Path $logs "$($app.Name).stdout.log"),$stdout.GetAwaiter().GetResult())
            [System.IO.File]::WriteAllText((Join-Path $logs "$($app.Name).stderr.log"),$stderr.GetAwaiter().GetResult())
            $process.Dispose()
        }
    }
} finally {
    if($container -match '^easybpm-extension-smoke-[0-9a-f]{12}$') { $null = & docker rm -f $container 2>$null }
}
