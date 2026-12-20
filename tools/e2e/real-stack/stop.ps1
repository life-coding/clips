# B7 실제 스택 내리기: ingest → server → 콘솔·loggen(있으면). pid 파일로 찾아 프로세스 트리째 끝낸다.
# 사용: powershell -File <실행 폴더>\stop.ps1
$root = if ($env:CLIPS_E2E_ROOT) { $env:CLIPS_E2E_ROOT } else { "$env:USERPROFILE\clips-e2e" }
foreach ($name in 'loggen-live', 'console', 'ingest', 'server') {
    $pidFile = "$root\logs\$name.pid"
    if (Test-Path $pidFile) {
        foreach ($id in Get-Content $pidFile) {
            # server.bat은 java를 자식으로 띄운다 — 트리째 끝낸다.
            & taskkill.exe /PID $id /T /F 2>$null | Out-Null
        }
        Remove-Item $pidFile
        "stopped $name"
    }
}
