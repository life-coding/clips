// platform-scheduler: 정해진 시각에 등록된 종류를 깨우는 최소판 (작업 H38, docs/spec/report.md §4.2 #1·§4.10, ADR-0007 §6).
//
// "예약의 뜻"은 모른다 — 1분마다 등록된 종류(ScheduledWork)를 부르고, 주기(Cadence: 매일·매주·매월 + 시각, 시간대)의 다음 시각만 계산한다.
// 실제 일은 종류가 작업 실행기(platform-job)에 **작업으로만** 만든다(ADR-0007 §6 "스케줄은 작업만 만든다") — 그래서 이 모듈은
// platform-job을 부르지 않는다. 여러 server여도 한 번인 것은 종류가 주는 작업 멱등 키(RP-N8)가 지킨다.
// 의존이 없다(JDK만). 플랫폼 공통 계층이라 위를 보지 않는다(ADR-0001).

dependencies {
    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만). 다른 모듈과 같은 판.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
}
