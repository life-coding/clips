## 프로젝트 개요
clips는 로그를 수집, 관리, 분석, 통계 서비스와 로그 기반의 모니터링을 제공하는 시스템이다.

## 주요 서비스
** 로그 실시간 수집 및 저장, 검색
** 로그 통계 분석
** 로그 기반 실시간 모니터링 및 대시보드
** 알림 시스템 - Websocket
** Report기능
** AI 서비스 기능

## 프로젝트 구조
clips
- com.clips.log/
	- controller // mvc 컨트롤러 (search, dashboard, analysis, monitor, report, ai, config)
	- service	// 비스즈니 로직 (search, dashboard, analysis, monitor, report, ai, config)
	- repository // Spring Data 
	- model
	- config	// 설정 클래스
	- common	// 공통 클래스 (utils)
	- api	// restapi
	- security

## 주요 사용 기술
- Java 24, Correto 
- Spring boot 4.0.6 
- Maven
- Freemaker // UI 템플릿
