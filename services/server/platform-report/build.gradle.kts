// platform-report: 보고서 그리기 엔진 (작업 H38, docs/spec/report.md §4.4·§4.5·§4.10).
//
// **도메인을 모르는 문서 모델**(제목·머리·숫자 타일·표·선·막대 차트·안내)을 PDF·xlsx 바이트로 바꾼다. 위젯·질의·보안의 뜻은 모른다 —
// 그것을 문서 모델로 옮기는 일은 제품 앱(app-visibility-report)이 한다. 플랫폼 공통 계층이라 위를 보지 않는다(ADR-0001, ArchUnit).
//
// 폐쇄망(RP-N3): 글꼴은 jar 리소스로 들어 있다(Noto Sans KR, SIL OFL 1.1 — fonts/OFL.txt). OS 글꼴·인터넷을 찾지 않는다.

dependencies {
    // Apache PDFBox (Apache License 2.0): 순수 Java PDF 생성. 한글 글꼴을 쓴 글자만 심는다(PDType0Font 부분 내장, RP-D1).
    // 따라오는 것: pdfbox-io·fontbox(같은 프로젝트, Apache-2.0), commons-logging(Apache-2.0). 네이티브 코드 없음.
    "implementation"("org.apache.pdfbox:pdfbox:3.0.8")
    // fastexcel (dhatim, Apache License 2.0): 흐름식 xlsx 쓰기(메모리 작음, 차트 없음 — RP-D6). 따라오는 것: opczip(Apache-2.0).
    "implementation"("org.dhatim:fastexcel:0.20.4")

    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만). 다른 모듈과 같은 판.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
}
