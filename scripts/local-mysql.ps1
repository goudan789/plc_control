# Dot-source this script to use a separate MySQL 8 instance for this checkout.
param([switch]$Stop)

$mysqlBin = Split-Path (Get-Command mysql.exe -ErrorAction Stop).Source
$serverBinary = Join-Path $mysqlBin 'mysqld.exe'
$localDir = Join-Path (Split-Path $PSScriptRoot) '.local'
$dataDir = Join-Path $localDir 'mysql'
$secretFile = Join-Path $localDir 'mysql.secret'
$initFile = Join-Path $localDir 'bootstrap.sql'
$adminFile = Join-Path $localDir 'mysql-admin.cnf'
if ($Stop) {
    if (-not (Test-Path -LiteralPath $adminFile)) { throw 'No local instance configuration.' }
    & (Join-Path $mysqlBin 'mysqladmin.exe') "--defaults-file=$adminFile" shutdown
    if ($LASTEXITCODE -ne 0) { throw 'Could not shut down the local database.' }
    return
}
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
function Test-WorkshopPort {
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
function Test-WorkshopDatabase {
    if (-not (Test-Path -LiteralPath $adminFile)) { return $false }
    $actualDir = & (Join-Path $mysqlBin 'mysql.exe') "--defaults-file=$adminFile" --connect-timeout=2 -N -B -r -e 'SELECT @@datadir' 2>$null
    return $LASTEXITCODE -eq 0 -and $actualDir.TrimEnd('\') -eq $dataDir
}
if (-not (Test-WorkshopPort)) {
    $rootPassword = [guid]::NewGuid().ToString('N')
    @('[client]', 'user=root', "password=$rootPassword", 'host=127.0.0.1', 'port=13316', 'protocol=TCP') |
        Set-Content -LiteralPath $adminFile -Encoding ascii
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
    try {
        $localServer = Start-Process -FilePath $serverBinary -ArgumentList $serverArgs -PassThru -WindowStyle Hidden
        for ($attempt = 0; $attempt -lt 80 -and -not $localServer.HasExited; $attempt++) {
            if ((Test-WorkshopPort) -and (Test-WorkshopDatabase)) { break }
            Start-Sleep -Milliseconds 250
        }
        if ($localServer.HasExited -or -not (Test-WorkshopDatabase)) { throw "Check MySQL log in $dataDir" }
    } finally {
        Remove-Item -LiteralPath $initFile
    }
}
if (-not (Test-WorkshopDatabase)) { throw 'Unexpected MySQL instance on port 13316.' }
$openingTestSetup = "CREATE DATABASE IF NOT EXISTS plc_control_opening_test CHARACTER SET utf8mb4; GRANT ALL ON plc_control_opening_test.* TO 'plc_control'@'localhost';"
& (Join-Path $mysqlBin 'mysql.exe') "--defaults-file=$adminFile" --connect-timeout=2 -e $openingTestSetup
if ($LASTEXITCODE -ne 0) { throw 'Could not prepare the isolated opening-stock test database.' }
Write-Host "Local MySQL configured on 127.0.0.1:$env:MYSQL_PORT"
