param(
    [Parameter(Mandatory=$true)][string]$PackRoot,
    [Parameter(Mandatory=$true)][string]$ExtensionId,
    [Parameter(Mandatory=$true)][string]$ExtensionVersion,
    [string]$JavaHome = $env:JAVA_HOME
)
$ErrorActionPreference = 'Stop'
$repository = Split-Path $PSScriptRoot
if (-not $JavaHome) { throw 'JavaHome or JAVA_HOME is required (Java 21).' }
$java = Join-Path $JavaHome $(if ($IsWindows) { 'bin/java.exe' } else { 'bin/java' })
$approved = (Resolve-Path -LiteralPath $PackRoot).Path
$backendJar = @(Get-ChildItem (Join-Path $repository 'build/libs') -Filter '*.jar' | Where-Object Name -NotLike '*-plain.jar')[0].FullName
$workerJar = @(Get-ChildItem (Join-Path $repository 'worker/build/libs') -Filter '*.jar' | Where-Object Name -NotLike '*-plain.jar')[0].FullName
$suffix = [guid]::NewGuid().ToString('N').Substring(0,12)
$container = "easybpm-action-pack-smoke-$suffix"
$logs = Join-Path $repository "build/action-pack-smoke/$suffix"
$adminPassword = [guid]::NewGuid().ToString('N')
New-Item -ItemType Directory -Force -Path $logs | Out-Null
try {
    $null = & docker run -d --name $container -e POSTGRES_USER=test -e POSTGRES_PASSWORD=pack-test-only -e POSTGRES_DB=pack_test -p '127.0.0.1::5432' postgres:16-alpine
    if ($LASTEXITCODE -ne 0) { throw 'Could not start isolated smoke-test PostgreSQL.' }
    $ready = $false
    for ($i=0; $i -lt 45; $i++) {
        $null = & docker exec $container pg_isready -U test -d pack_test 2>$null
        if ($LASTEXITCODE -eq 0) { $ready=$true; break }
        Start-Sleep -Seconds 1
    }
    if (-not $ready) { throw 'Smoke-test database readiness timed out.' }
    $binding = (& docker port $container '5432/tcp').Trim()
    if ($binding -notmatch '^127\.0\.0\.1:(\d+)$') { throw 'Unexpected loopback database binding.' }
    $databasePort = $matches[1]
    foreach ($app in @(@{Name='backend';Jar=$backendJar},@{Name='worker';Jar=$workerJar})) {
        $socket = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback,0)
        $socket.Start(); $port = $socket.LocalEndpoint.Port; $socket.Stop()
        $start = [System.Diagnostics.ProcessStartInfo]::new()
        $start.FileName=$java; $start.WorkingDirectory=$repository
        $start.UseShellExecute=$false; $start.CreateNoWindow=$true; $start.WindowStyle=[System.Diagnostics.ProcessWindowStyle]::Hidden
        $start.RedirectStandardOutput=$true; $start.RedirectStandardError=$true
        # Actual standard executable launch: no PropertiesLauncher, loader.path or custom classpath.
        foreach ($argument in @('-jar',$app.Jar,'--server.address=127.0.0.1',"--server.port=$port",
            "--spring.datasource.url=jdbc:postgresql://127.0.0.1:$databasePort/pack_test",'--spring.datasource.username=test',
            '--spring.flyway.enabled=true','--spring.jpa.hibernate.ddl-auto=none',
            '--spring.rabbitmq.listener.simple.auto-startup=false','--spring.rabbitmq.listener.direct.auto-startup=false',
            '--easybpm.extensions.runtime.enabled=false','--easybpm.security.enabled=true','--easybpm.test-data.enabled=false',
            '--logging.level.root=WARN','--logging.level.org.hibernate=WARN')) { $start.ArgumentList.Add($argument) }
        $start.Environment['SPRING_DATASOURCE_PASSWORD']='pack-test-only'
        $start.Environment['EASYBPM_EXTENSIONS_DIRECTORY']=$approved
        $start.Environment['EASY_BPM_SERVER_SECURITY_BOOTSTRAP_ADMIN_USERNAME']='pack-smoke-admin'
        $start.Environment['EASY_BPM_SERVER_SECURITY_BOOTSTRAP_ADMIN_PASSWORD']=$adminPassword
        $process = [System.Diagnostics.Process]::new(); $process.StartInfo=$start
        $null=$process.Start(); $stdout=$process.StandardOutput.ReadToEndAsync(); $stderr=$process.StandardError.ReadToEndAsync()
        try {
            $verified=$false; $deadline=[DateTime]::UtcNow.AddSeconds(100)
            while([DateTime]::UtcNow -lt $deadline -and -not $process.HasExited) {
                try {
                    $login=Invoke-RestMethod -Uri "http://127.0.0.1:$port/auth/login" -Method Post -ContentType 'application/json' -Body (@{username='pack-smoke-admin';password=$adminPassword}|ConvertTo-Json -Compress) -TimeoutSec 3
                    $catalog=Invoke-RestMethod -Uri "http://127.0.0.1:$port/extensions" -Headers @{Authorization="Bearer $($login.token)"} -TimeoutSec 3
                    if (@($catalog.extensions | Where-Object { $_.id -eq $ExtensionId -and $_.version -eq $ExtensionVersion }).Count -eq 1) { $verified=$true; break }
                } catch { }
                Start-Sleep -Milliseconds 500
            }
            if(-not $verified) { throw "Action Pack not discovered by packaged $($app.Name); inspect owned smoke logs." }
            Write-Output "PASS packaged $($app.Name): standard java -jar, authenticated catalog, exact Action Pack, execution disabled."
        } finally {
            if(-not $process.HasExited) { $process.Kill($true) }
            $process.WaitForExit()
            [System.IO.File]::WriteAllText((Join-Path $logs "$($app.Name).stdout.log"),$stdout.GetAwaiter().GetResult())
            [System.IO.File]::WriteAllText((Join-Path $logs "$($app.Name).stderr.log"),$stderr.GetAwaiter().GetResult())
            $process.Dispose()
        }
    }
} finally {
    if($container -match '^easybpm-action-pack-smoke-[0-9a-f]{12}$') { $null = & docker rm -f $container 2>$null }
}
