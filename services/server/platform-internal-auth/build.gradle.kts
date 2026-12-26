// platform-internal-auth: 프로세스 사이 내부 API(/internal/...)의 공유 토큰 (작업 FX10, spec/openapi/common.yaml internalToken).
//
// **의존이 없다.** 토큰을 환경 변수에서 읽어 검사하고, 받은 값을 상수 시간으로 비교하는 일만 한다. HTTP 서버·클라이언트는
// 쓰는 쪽(bootstrap 내부 포트, data-forwarding·app-visibility-ops의 클라이언트, realtime)이 가진다.
