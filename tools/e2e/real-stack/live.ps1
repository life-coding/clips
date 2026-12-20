# B7·B8 실시간 흉내: 장비 5대(B8: 위협 정보 일치 모듈 + 현지 시각 장비)가 지금 시각으로 로그를 계속 보낸다(낮은 속도, 최대 8시간). stop.ps1이 함께 끈다.
# 사용: powershell -File <실행 폴더>\live.ps1
$root = if ($env:CLIPS_E2E_ROOT) { $env:CLIPS_E2E_ROOT } else { "$env:USERPROFILE\clips-e2e" }
$loggen = "$root\bin\loggen.exe"
$t = '--proto tcp --addr 127.0.0.1:5515 --duration 8h'
$runs = @(
    "--source-ip 127.0.0.11 --mix traffic_allow=55,traffic_deny=30,security_ips=8,security_cnc=2,traffic_blacklist=2,security_siteguard=1,security_dns=1,security_webfilter=1 --eps 40 $t",
    "--source-ip 127.0.0.21 --mix traffic_allow=50,traffic_deny=38,security_ips=8,security_cnc=2,traffic_blacklist=2 --eps 15 $t",
    "--source-ip 127.0.0.12 --mix Aips_Event=9,Aips_Blacklist=1 --eps 10 $t",
    # 장비 시간대 시험(B8): 대장에 Asia/Seoul로 등록한 IPS(127.0.0.32)가 현지 시각으로 보낸다
    "--source-ip 127.0.0.32 --mix Aips_Event=9,Aips_Blacklist=1 --device-tz Asia/Seoul --eps 5 $t",
    "--source-ip 127.0.0.13 --module dpxIps --eps 8 $t",
    "counters --devices 1 --source-ip 127.0.0.11 --module stat_interface,stat_allow_deny_traffic,stat_system $t",
    "counters --devices 1 --source-ip 127.0.0.21 --module stat_interface,stat_allow_deny_traffic,stat_system $t",
    "counters --devices 1 --source-ip 127.0.0.12 --module Aips_Interface,Aips_Securityzone,Aips_System_Resource $t",
    "counters --devices 1 --zones 4 --source-ip 127.0.0.13 --module Attack_Start,Attack_End,bridgePort,physicalPort,dpxStatus --attack-every 20m --attack-min 3m --attack-max 10m $t"
)
$ids = New-Object System.Collections.Generic.List[int]
for ($i = 0; $i -lt $runs.Count; $i++) {
    $p = Start-Process -FilePath $loggen -ArgumentList $runs[$i] -WorkingDirectory $root -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput "$root\logs\live-$i.out.log" -RedirectStandardError "$root\logs\live-$i.err.log"
    $ids.Add($p.Id)
}
$ids | Set-Content "$root\logs\loggen-live.pid"
"loggen live pids: $($ids -join ', ')"
