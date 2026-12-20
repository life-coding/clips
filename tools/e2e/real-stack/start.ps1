# B7 실제 스택 띄우기: server(:8080, 내부 :8081) → ingest-go(syslog udp 5514·tcp 5515, 지표 :9101).
# 비밀번호는 deploy/compose/.env에서 읽어 이 프로세스들의 환경 변수로만 넘긴다(파일에 쓰지 않는다).
# 사용: powershell -File <실행 폴더>\start.ps1
$ErrorActionPreference = 'Stop'
$root = if ($env:CLIPS_E2E_ROOT) { $env:CLIPS_E2E_ROOT } else { "$env:USERPROFILE\clips-e2e" }
$envFile = if ($env:CLIPS_COMPOSE_ENV) { $env:CLIPS_COMPOSE_ENV } else { Join-Path $PSScriptRoot '..\..\..\deploy\compose\.env' }
$values = @{}
Get-Content $envFile | Where-Object { $_ -match '^\s*([A-Z_]+)=(.*)$' } | ForEach-Object {
    $values[$Matches[1]] = $Matches[2]
}
$env:DATA_STORE_CLICKHOUSE_PASSWORD = $values['CLICKHOUSE_PASSWORD']
$env:PLATFORM_DB_POSTGRESQL_PASSWORD = $values['POSTGRES_PASSWORD']
$env:CLIPS_CH_PASSWORD = $values['CLICKHOUSE_PASSWORD']

$server = Start-Process -FilePath "$root\server\bin\clips-server.bat" -ArgumentList '--config', "$root\server.properties" `
    -WorkingDirectory $root -WindowStyle Hidden -PassThru `
    -RedirectStandardOutput "$root\logs\server.out.log" -RedirectStandardError "$root\logs\server.err.log"
$server.Id | Set-Content "$root\logs\server.pid"

# server의 내부 설정 포트가 열린 뒤 ingest를 띄운다(ingest는 설정을 server에서 받는다).
$deadline = (Get-Date).AddSeconds(90)
while ((Get-Date) -lt $deadline) {
    if (Get-NetTCPConnection -State Listen -LocalPort 8081 -ErrorAction SilentlyContinue) { break }
    Start-Sleep -Seconds 1
}
$ingest = Start-Process -FilePath "$root\bin\ingest-go.exe" -ArgumentList '-config', "$root\ingest.json" `
    -WorkingDirectory $root -WindowStyle Hidden -PassThru `
    -RedirectStandardOutput "$root\logs\ingest.out.log" -RedirectStandardError "$root\logs\ingest.err.log"
$ingest.Id | Set-Content "$root\logs\ingest.pid"
"server pid $($server.Id), ingest pid $($ingest.Id)"
