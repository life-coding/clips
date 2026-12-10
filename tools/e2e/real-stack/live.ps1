# B7 실시간 흉내: 장비 4대가 지금 시각으로 로그를 계속 보낸다(낮은 속도, 최대 8시간). stop.ps1이 함께 끈다.
# 사용: powershell -File <실행 폴더>\live.ps1
$root = if ($env:CLIPS_E2E_ROOT) { $env:CLIPS_E2E_ROOT } else { "$env:USERPROFILE\clips-e2e" }
$loggen = "$root\bin\loggen.exe"
$t = '--proto tcp --addr 127.0.0.1:5515 --duration 8h'
$runs = @(
    "--source-ip 127.0.0.11 --mix traffic_allow=60,traffic_deny=30,security_ips=10 --eps 40 $t",
    "--source-ip 127.0.0.21 --mix traffic_allow=50,traffic_deny=40,security_ips=10 --eps 15 $t",
    "--source-ip 127.0.0.12 --module Aips_Event --eps 10 $t",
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
