# B7: PoC 콘솔(빌드물)을 http://127.0.0.1:5182 에서 띄운다. /api는 실제 server(:8080)로 넘긴다. stop.ps1이 함께 끈다.
# 사용: powershell -File <실행 폴더>\console.ps1
$root = if ($env:CLIPS_E2E_ROOT) { $env:CLIPS_E2E_ROOT } else { "$env:USERPROFILE\clips-e2e" }
$p = Start-Process -FilePath 'node' -ArgumentList "$root\scripts\serve-console.mjs" -WorkingDirectory $root `
    -WindowStyle Hidden -PassThru -RedirectStandardOutput "$root\logs\console.out.log" -RedirectStandardError "$root\logs\console.err.log"
$p.Id | Set-Content "$root\logs\console.pid"
"console pid $($p.Id) -> http://127.0.0.1:5182"
