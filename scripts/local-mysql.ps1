# Dot-source this script to use a separate MySQL 8 instance for this checkout.
$mysqlBin = Split-Path (Get-Command mysql.exe -ErrorAction Stop).Source
$serverBinary = Join-Path $mysqlBin 'mysqld.exe'
$localDir = Join-Path (Split-Path $PSScriptRoot) '.local'
$dataDir = Join-Path $localDir 'mysql'
$secretFile = Join-Path $localDir 'mysql.secret'
$initFile = Join-Path $localDir 'bootstrap.sql'
$env:MYSQL_PORT = '13316'
$env:MYSQL_USER = 'plc_control'
$null = New-Item -ItemType Directory -Force -Path $localDir
if (-not (Test-Path $secretFile)) {
    if (Test-Path $dataDir) { throw 'Existing MySQL directory without local credentials.' }
    [guid]::NewGuid().ToString('N') | Set-Content -LiteralPath $secretFile -Encoding ascii
}
$env:MYSQL_PASSWORD = (Get-Content -LiteralPath $secretFile -Raw).Trim()
if ($env:MYSQL_PASSWORD -notmatch '^[0-9a-f]{32}$') { throw 'Invalid local credential file.' }
if (-not (Test-Path $dataDir)) {
    & $serverBinary --no-defaults --initialize-insecure "--datadir=$dataDir" --console
    if ($LASTEXITCODE -ne 0) { throw 'MySQL initialization failed.' }
}
function Test-WorkshopDatabase {
    $socket = [System.Net.Sockets.TcpClient]::new()
    try {
        $socket.Connect('127.0.0.1', [int]$env:MYSQL_PORT)
        return $true
    } catch {
        return $false
    } finally {
        $socket.Dispose()
    }
}
if (-not (Test-WorkshopDatabase)) {
    $rootPassword = [guid]::NewGuid().ToString('N')
    @(
        "ALTER USER 'root'@'localhost' IDENTIFIED BY '$rootPassword';"
        "CREATE DATABASE IF NOT EXISTS plc_control CHARACTER SET utf8mb4;"
        "CREATE DATABASE IF NOT EXISTS plc_control_test CHARACTER SET utf8mb4;"
        "CREATE USER IF NOT EXISTS 'plc_control'@'localhost' IDENTIFIED BY '$env:MYSQL_PASSWORD';"
        "GRANT ALL ON plc_control.* TO 'plc_control'@'localhost';"
        "GRANT ALL ON plc_control_test.* TO 'plc_control'@'localhost';"
    ) | Set-Content -LiteralPath $initFile -Encoding ascii
    $serverArgs = @('--no-defaults', "--port=$env:MYSQL_PORT", '--mysqlx=OFF', '--bind-address=127.0.0.1',
        ('--datadir="{0}"' -f $dataDir), ('--init-file="{0}"' -f $initFile))
    $localServer = Start-Process -FilePath $serverBinary -ArgumentList $serverArgs -PassThru -WindowStyle Hidden
    for ($attempt = 0; $attempt -lt 40 -and -not $localServer.HasExited; $attempt++) {
        if (Test-WorkshopDatabase) { break }
        Start-Sleep -Milliseconds 250
    }
    if ($localServer.HasExited -or -not (Test-WorkshopDatabase)) { throw "Check MySQL log in $dataDir" }
    Remove-Item -LiteralPath $initFile
}
Write-Host "Local MySQL configured on 127.0.0.1:$env:MYSQL_PORT"
