// platform-backup: 설정 백업·복원의 형식·암호화·표 복사 (작업 OP2 T4, docs/spec/operations.md §4.6, OP-Q11 결정 ①).
//
// 이 모듈은 **어느 표를 담을지 모른다.** 각 모듈(장비·수신 설정·알람·전송·계정·보고서)이 BackupSection으로 "내 표·순서·비밀 칸·
// 복원 뒤 할 일"을 등록하고 bootstrap이 잇는다 — 플랫폼 계층이 위 계층을 몰라야 해서다(ADR-0001). 여기서는 파일 형식
// (머리 + AES-256-GCM 본문, PBKDF2 키), zip 묶음 상한, PostgreSQL 표를 행 단위로 꺼내고 넣는 일, 보관 디렉터리만 맡는다.
// 암호화는 JDK 표준 라이브러리만 쓴다(새 외부 의존성 없음).
//
// 실제 표로 하는 백업 → 복원 왕복 시험은 모든 모듈을 아는 bootstrap에 있다(BackupRoundTripIT, DB clips_op2).

dependencies {
    // 백업 만들기·받기·복원은 감사에 남긴다(OP-R8). 복원 실행의 감사는 복원과 같은 트랜잭션이다.
    "api"(project(":services:server:platform-audit"))

    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
}
