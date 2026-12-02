package main

import (
	"fmt"
	"math"
	"strings"

	"github.com/life-coding/clips/tools/internal/queryset"
)

// explain.go는 `bench report`가 결과 표마다 붙이는 쉬운 설명을 만든다.
// 리포트를 읽는 사람이 벤치마크 용어(eps, p95, RSS…)를 몰라도 표를 읽을 수 있게 한다.
// 설명 문구는 metricDocs 한 곳에만 둔다. 표의 행 이름(D1)도 여기서 가져와 표와 설명이 어긋나지 않는다.
// "한눈에 보기" 문장은 측정값에서 계산한다. 값이 없거나 비교할 수 없으면 그 문장을 내지 않는다.

// metricDoc은 지표 하나의 설명이다.
type metricDoc struct {
	Label   string // 표에 나오는 이름
	Stage   string // 데이터 경로의 어느 구간을 재는지(pipelineFigure의 번호)
	Meaning string // 뜻: 쉬운 말 한 문장
	Read    string // 읽는 법: 큰 게 좋은지 작은 게 좋은지, 무엇과 비교하는지, 주의점
}

// 데이터 경로 구간. pipelineFigure의 번호와 같다.
const (
	stageNone     = "—"
	stageLoggen   = "①"
	stageIngest   = "②"
	stageJournal  = "③"
	stageStore    = "④"
	stageSearch   = "⑤"
	stageDisk     = "③+④"
	stageCost     = "②+④"
	stageToStore  = "①→④"
	stageToSearch = "①→⑤"
)

// stageOrder는 리포트 앞쪽의 "구간별로 재는 지표" 목록 순서다.
var stageOrder = []struct{ code, name string }{
	{stageLoggen, "loggen(보내기)"},
	{stageIngest, "ingest(수신·파싱)"},
	{stageJournal, "Journal(디스크에 먼저 적기)"},
	{stageStore, "저장소(ClickHouse·Lucene)"},
	{stageSearch, "검색(server 질의 API)"},
	{stageDisk, "Journal + 저장소의 디스크 쓰기"},
	{stageCost, "ingest + 저장소의 자원(저장 비용)"},
	{stageToStore, "보내기부터 저장 완료까지 전체"},
	{stageToSearch, "보내기부터 검색에 보일 때까지 전체"},
}

// 표마다 설명할 지표 키. 리포트가 이 순서로 설명 표를 쓴다.
var (
	envKeys       = []string{"env.os", "env.cpu", "env.mem", "env.virt", "env.datadir", "env.device", "env.raid"}
	d1Keys        = []string{"d1.recv_eps", "d1.e2e_eps", "d1.cpu", "d1.eps_per_core", "d1.rss", "d1.gc_p99", "d1.steady_eps", "d1.parse_p99", "d1.append_p99", "d1.insert_p99", "d1.loss"}
	d3LoadKeys    = []string{"d3.span", "d3.stored", "d3.load_eps", "d3.store_disk", "d3.bpe", "d3.journal_disk", "d3.drained"}
	d3ResKeys     = []string{"d3.recv_eps", "d3.fresh", "d3.write_mbps", "d3.write_iops", "d3.cost_rss", "d3.cost_cpu"}
	queryColKeys  = []string{"q.client", "q.server", "q.store", "q.rows", "q.note"}
	stabilityKeys = []string{"st.up", "st.caught", "st.variation"}
	weightKeys    = []string{"w.weight", "w.basis", "w.score"}
	reproKeys     = []string{"r.runs", "r.variation"}
)

// queryDocKey는 질의 이름(Q1, Q7.sig …)의 설명 키다.
func queryDocKey(name string) string { return "query." + name }

// missingDoc은 설명이 없는 지표에 쓰는 표시다. 테스트가 리포트에 이 표시가 없는지 본다.
const missingDoc = "(설명 없음)"

var metricDocs = map[string]metricDoc{
	// §1 환경
	"env.os":      {"OS / 커널", stageNone, "측정한 기계의 운영체제와 리눅스 커널 버전.", "커널 이름에 `microsoft`가 있으면 WSL(윈도 안에서 도는 리눅스)이다. 같은 환경에서 잰 숫자끼리만 비교한다."},
	"env.cpu":     {"CPU", stageNone, "CPU 모델과 논리 코어(스레드) 수.", "측정 대상·loggen·bench가 이 코어를 나눠 쓴다. 코어 수가 다른 기계의 eps는 직접 비교하지 않는다."},
	"env.mem":     {"메모리", stageNone, "기계의 전체 메모리(RAM).", "데이터가 메모리에 다 들어가면 디스크가 느려도 질의가 빠르게 나온다. 데이터 규모와 함께 본다."},
	"env.virt":    {"가상화", stageNone, "기계 제조사·제품 이름. 가상 머신이면 가상화 제품 이름이 나온다.", "—이면 알아내지 못했다는 뜻이다. 가상 환경의 디스크·CPU 값은 실제 장비와 다를 수 있다."},
	"env.datadir": {"데이터 디렉터리", stageNone, "측정 데이터를 쓴 폴더와 파일 시스템.", "재려는 디스크 위에 있어야 한다. 다른 디스크면 디스크 관련 숫자가 그 디스크의 값이 된다."},
	"env.device":  {"장치", stageNone, "데이터 디렉터리가 놓인 디스크와 종류(HDD/SSD).", "HDD(회전 디스크)는 흩어진 데이터를 읽을 때 SSD보다 훨씬 느리다. 가상 디스크는 실제와 관계없이 HDD로 보일 수 있다."},
	"env.raid":    {"RAID(mdstat)", stageNone, "여러 디스크를 하나로 묶은 구성(RAID) 정보.", "RAID 5는 쓸 때마다 복구용 값(패리티)을 함께 써서 쓰기가 느려진다. 어플라이언스 판정은 이 구성에서 잰다."},

	// §2 D1
	"d1.recv_eps":     {"수신 eps (최대 부하, loggen 기준)", stageLoggen, "loggen이 제한 없이 보낼 때 1초에 보낸 로그 수(eps = events per second, 초당 이벤트 수).", "받는 입구의 속도일 뿐이다. 저장까지 따라갔는지는 '지속 최대 eps'로 본다."},
	"d1.e2e_eps":      {"**지속 최대 eps** (저장 완료 기준)", stageToStore, "보낸 로그가 저장소까지 다 들어갈 때까지의 시간으로 나눈 초당 건수. 오래 버틸 수 있는 실제 처리량이다.", "클수록 좋다. 수신 eps보다 많이 낮으면 뒤 단계(저장)가 못 따라가 밀린 것이다."},
	"d1.cpu":          {"CPU % (최대 부하 중앙값, 코어 1개=100)", stageIngest, "ingest 프로세스가 쓴 CPU. 코어 하나를 꽉 쓰면 100, 두 개면 200이다. 중앙값은 측정값을 줄 세웠을 때 가운데 값이다.", "같은 처리량이면 작을수록 좋다. CPU가 낮은데 처리량도 낮으면 ingest가 아니라 다른 단계(저장)를 기다리는 것일 수 있다."},
	"d1.eps_per_core": {"**코어당 eps**", stageIngest, "지속 최대 eps를 쓴 코어 수(CPU % ÷ 100)로 나눈 값. 코어 하나로 1초에 처리하는 건수(효율)다.", "클수록 좋다. 같은 장비에서 더 많은 로그를 받을 수 있다. CPU가 아주 낮으면 값이 부풀 수 있다."},
	"d1.rss":          {"RSS 최대 (MiB)", stageIngest, "프로세스가 실제로 차지한 메모리(RSS)의 가장 큰 값. 1 MiB는 약 1.05 MB다.", "작을수록 좋다. 장비 메모리를 다른 구성요소와 나눠 쓰므로 여유가 중요하다."},
	"d1.gc_p99":       {"GC 멈춤 p99 최대 (ms)", stageIngest, "GC(쓰레기 수집: 안 쓰는 메모리를 치우는 일) 때문에 프로그램이 잠깐 멈춘 시간. p99는 100번 중 99번은 이 값 이하라는 뜻이다.", "작을수록 좋다. 멈추는 동안 수신이 밀린다. ms는 1/1000초다."},
	"d1.steady_eps":   {"정속 eps", stageLoggen, "처리 지연을 재려고 일정한 속도(기본 20,000)로 보낸 실제 초당 건수.", "설정값에 가까우면 정상이다. 아래 처리 지연 세 줄은 이 속도에서 잰다."},
	"d1.parse_p99":    {"처리 지연 p99: parse (ms)", stageIngest, "받은 로그 한 묶음을 필드로 나누는(파싱) 데 걸린 시간의 p99.", "작을수록 좋다."},
	"d1.append_p99":   {"처리 지연 p99: journal_append (ms)", stageJournal, "파싱한 묶음을 Journal(디스크에 먼저 적는 기록 파일)에 쓰는 데 걸린 시간의 p99.", "작을수록 좋다. 디스크 속도의 영향을 크게 받는다."},
	"d1.insert_p99":   {"처리 지연 p99: store_insert (ms)", stageStore, "저장소(ClickHouse)에 한 묶음을 넣는 데 걸린 시간의 p99.", "작을수록 좋다. 묶음이 크면 길어진다. —는 그 언어가 값을 내지 않아 모른다는 뜻이다."},
	"d1.loss":         {"**유실률** (보낸 건수 대비 저장 건수)", stageToStore, "보냈는데 저장되지 않은 로그의 비율.", "0%여야 한다. 0이 아니면 처리량보다 먼저 원인을 본다."},

	// §3.1 적재와 디스크
	"d3.span":         {"기간", stageNone, "채워 넣은 데이터의 기간. 1d는 하루치, 30d는 30일치다(누적).", "기간이 길수록 데이터가 많아 질의가 느려지는 경향을 본다."},
	"d3.stored":       {"누적 건수", stageStore, "그 기간까지 저장소에 들어간 로그 수.", "목표 건수(하루치 × 기간)와 같아야 한다. 모자라면 '다 들어갔나' 칸에 나온다."},
	"d3.load_eps":     {"적재 eps(저장 완료)", stageToStore, "과거 데이터를 채워 넣을 때 저장까지 끝난 초당 건수.", "클수록 좋다. 수신 경로는 같고 저장소만 다르므로 저장소의 쓰기 속도를 비교하는 값이다."},
	"d3.store_disk":   {"저장소 디스크", stageStore, "저장소(ClickHouse·Lucene)가 디스크에 차지한 크기. 압축·병합 뒤 크기다.", "작을수록 좋다. 건수가 다르면 '이벤트당 바이트'로 비교한다."},
	"d3.bpe":          {"이벤트당 바이트", stageStore, "로그 한 건이 저장소 디스크를 평균 몇 바이트 차지하는지(저장소 디스크 ÷ 건수).", "작을수록 좋다. 이 값 × 하루 건수 = 하루 디스크 사용량 추정. 엔진끼리 디스크를 비교하기 가장 좋은 값이다."},
	"d3.journal_disk": {"Journal 디스크", stageJournal, "Journal(수신 직후 디스크에 먼저 적는 기록)이 차지한 크기.", "두 엔진의 수신 경로가 같아 비슷해야 한다. 저장소와 별도로 보관 기간만큼 디스크가 든다."},
	"d3.drained":      {"다 들어갔나", stageToStore, "목표 건수가 제한 시간 안에 저장소에 모두 들어갔는지.", "'예'여야 한다. '아니오'면 모자란 건수와 원인이 괄호에 나온다: 'loggen이 끝내 못 보낸 N건'이면 보내는 쪽 문제, '다시 연결 N번'이면 연결이 끊긴 순간 오가던 건을 잃었을 수 있다, 'loggen은 모두 보냈다'면 수신·저장 쪽 문제다. 수신이 느린 것만으로는 모자라지 않는다(loggen이 기다린다)."},

	// §3.2 수신 부하 중 자원
	"d3.recv_eps":   {"수신 eps", stageIngest, "질의를 재는 동안 함께 걸어 둔 수신 부하의 실제 초당 건수.", "설정값(D3_LOAD_EPS, 기본 2,000)에 가까우면 정상이다. 두 엔진이 같은 부하에서 쟀는지 확인하는 칸이다."},
	"d3.fresh":      {"검색 가능 지연 p50 / p95 (ms)", stageToSearch, "로그가 만들어진 뒤 검색에 보이기까지 걸린 시간. p50은 절반이 이보다 빠르고, p95는 95%가 이보다 빠르다는 뜻이다.", "작을수록 좋다. '방금 들어온 로그'가 화면에 얼마나 늦게 보이는지다. 1초 간격으로 재서 1초보다 작은 차이는 구분하지 못한다."},
	"d3.write_mbps": {"디스크 쓰기 MB/s 평균 / 최대", stageDisk, "측정 디스크에 1초에 쓴 양. 평균과 가장 높았던 순간이다.", "같은 수신 부하라면 작을수록 디스크 여유가 크다. 최대가 크면 병합(작은 파일을 큰 파일로 합치기)이 몰린 순간이다."},
	"d3.write_iops": {"쓰기 IOPS 평균", stageDisk, "디스크에 1초에 보낸 쓰기 요청 수(IOPS = I/O operations per second).", "작을수록 좋다. HDD는 1초에 처리할 수 있는 요청 수가 적어(보통 수백) HDD RAID에서 특히 중요하다."},
	"d3.cost_rss":   {"RSS 최대 (MiB) (a) 저장소 / (b) ingest-go / (c) 합계", stageCost, "저장에 드는 메모리. (a) 저장소 프로세스, (b) 수신 프로세스, (c) 둘의 합이다.", "작을수록 좋다. 엔진 비교는 (c) 합계로 한다. ClickHouse는 저장 소비자가 (b) 안에 있어 (a)만 보면 불공평하다."},
	"d3.cost_cpu":   {"CPU % 중앙값 (a) / (b) / (c)", stageCost, "저장에 드는 CPU(코어 1개 = 100). (a)·(b)·(c)는 메모리 칸과 같다.", "작을수록 좋다. (c) 합계로 비교한다."},

	// §3.3 질의
	"q.client": {"client p50 / p95", stageSearch, "bench가 질의를 보내고 답을 다 받기까지 걸린 시간(네트워크·변환 포함). 사용자가 느끼는 시간에 가장 가깝다.", "작을수록 좋다. p50은 보통 때, p95는 느린 때(20번 중 1번꼴)의 값이다. 단위 ms."},
	"q.server": {"server p50 / p95", stageSearch, "server가 질의를 처리한 시간(`took_ms`). 네트워크 왕복은 빠진다.", "client와 차이가 크면 결과를 주고받는 데(변환·전송) 시간이 든 것이다."},
	"q.store":  {"[store] (store_took_ms)", stageStore, "저장소 엔진 안에서만 걸린 시간(`store_took_ms`).", "server 값과 비슷하면 시간 대부분이 저장소에서 든다. 엔진이 값을 낼 때만 있다."},
	"q.rows":   {"rows", stageSearch, "질의가 돌려준 행(결과) 수.", "엔진끼리 같아야 같은 일을 한 것이다. 다르면 시간 비교 전에 원인을 본다. 0이면 찾은 것이 없어 시간 비교의 의미가 약하다."},
	"q.note":   {"비고", stageNone, "오류, 롤업 사용, 행 수 차이.", "'롤업'은 미리 계산해 둔 요약 표로 답했다는 뜻이다(빠르다). 오류가 있는 질의는 비교에서 뺀다."},

	// 질의 세트 (spec/ir/examples, docs/architecture.md §13.1)
	"query.Q1":     {"Q1", stageSearch, "최근 로그 목록: 최근 1시간 최신순 100건과 다음 페이지.", "검색 화면을 처음 열 때의 시간이다. client는 다음 페이지 요청까지 더한 값이다."},
	"query.Q2":     {"Q2", stageSearch, "필드 일치: 24시간 동안 action = deny이고 dst_port = 445인 로그.", "가장 흔한 조건 검색이다."},
	"query.Q3":     {"Q3", stageSearch, "특정 IP 장기 이력: 출발지나 목적지가 그 IP인 30일치 로그.", "사고 조사에서 IP 하나를 길게 훑는 검색이다."},
	"query.Q4":     {"Q4", stageSearch, "부분 일치: URL에 login이 들어간 7일치 로그.", "글자 일부로 찾는다. 색인을 쓰기 어려워 무거운 편이다."},
	"query.Q5":     {"Q5", stageSearch, "복합 조건: 장비·정책·국가·심각도·필드 존재·부정을 섞은 검색.", "rows가 0이면 예제 값과 맞는 데이터가 없었다는 뜻이다."},
	"query.Q6":     {"Q6", stageSearch, "대량 내보내기: 하루치 조건 결과 10만 건을 받는다.", "보고서·외부 반출용이다. 결과가 커서 메모리와 전송량이 많이 든다."},
	"query.Q7":     {"Q7", stageSearch, "Top-N: 하루 동안 가장 많이 나온 출발지 IP 10개.", "대시보드 순위 위젯이다."},
	"query.Q7.sig": {"Q7.sig", stageSearch, "Top-N: 하루 동안 가장 많이 나온 공격명 10개(threat 분류).", "Q7과 같은 순위 위젯을 다른 필드로 잰다."},
	"query.Q7.dev": {"Q7.dev", stageSearch, "Top-N: 모듈 하나로 좁힌 장비 고유 필드(host_name) 10개.", "장비별 추가 필드를 모아 둔 칸(Map 컬럼)을 읽는 비용을 본다."},
	"query.Q8.5m":  {"Q8.5m", stageSearch, "시계열: 하루를 5분 단위로 나눈 장비별 건수 추이(상위 5개).", "추이 그래프 위젯이다."},
	"query.Q8.1d":  {"Q8.1d", stageSearch, "시계열: 30일 일별 차단 건수.", "긴 기간 추이 그래프다."},
	"query.Q9":     {"Q9", stageSearch, "다차원 통계: 국가 × 공격 유형 × 장비별 건수(7일).", "여러 기준으로 나눠 세는 통계다."},
	"query.Q10":    {"Q10", stageSearch, "고유값 개수: 하루 동안 서로 다른 출발지 IP 수.", "중복을 빼고 세야 해서 무거운 편이다."},
	"query.Q11":    {"Q11 (대시보드)", stageSearch, "대시보드 동시 부하: 사용자 여러 명이 위젯 10개짜리 대시보드를 동시에 연다.", "값은 대시보드 하나가 다 뜨는 시간(p50 / p95, ms)이다. 위젯 수만큼 질의가 겹친다."},
	"query.Q12":    {"Q12", stageSearch, "세션 추적: session_id 하나로 여러 장비 로그를 모아 시간순으로 본다.", "장비를 넘나드는 조사 검색이다."},

	// §3.4 안정성
	"st.up":        {"재시작 → 지표 응답 (s)", stageStore, "저장 프로세스를 강제 종료(kill -9)한 뒤 다시 띄워 응답하기까지 걸린 초.", "작을수록 좋다. 장애 뒤 다시 일을 시작하는 시간이다."},
	"st.caught":    {"재시작 → 검색 지연 회복 (s)", stageToSearch, "다시 띄운 뒤 밀린 로그를 따라잡아 검색 가능 지연이 5초 이하로 돌아오기까지 걸린 초. 괄호는 재시작한 프로세스다.", "작을수록 좋다. '못 따라잡음'이면 장애 뒤 회복이 안 된 것이다."},
	"st.variation": {"질의 변동(p95/p50, 최대 기간 중앙값)", stageSearch, "질의마다 느린 때(p95)가 보통 때(p50)의 몇 배인지를 구해, 그 가운데 값을 적은 것.", "1에 가까울수록 응답이 고르다. 2를 넘으면 가끔 크게 느려진다는 뜻이다(병합 등)."},

	// §4 판정 가중치
	"w.weight": {"가중치", stageNone, "그 항목이 최종 판정에서 차지하는 비중.", "합이 100%다. 비중이 큰 항목의 차이가 판정에 더 크게 작용한다."},
	"w.basis":  {"근거 지표", stageNone, "그 항목을 판단할 때 볼 측정값. 앞 절의 표에서 가장 긴 기간 값을 옮겨 왔다.", "각 숫자의 뜻은 앞 절의 지표 설명을 본다."},
	"w.score":  {"점수(사람)", stageNone, "사람이 근거 숫자를 보고 매길 점수 칸.", "자동으로 채우지 않는다. 숫자를 점수로 바꾸는 식이 정해지지 않았다."},

	// §6 재현성
	"r.runs":      {"1회 / 2회", stageNone, "같은 패키지를 같은 기계에서 두 번 돌린 각각의 값.", "두 값이 가까울수록 믿을 만하다."},
	"r.variation": {"변동폭", stageNone, "두 값의 차이를 두 값의 평균으로 나눈 비율.", "작을수록 좋다. 대략 10% 안이면 다시 재도 같은 결론이 나온다고 볼 수 있다. 변동폭보다 작은 엔진 간 차이는 우연일 수 있다."},
}

// commonTerms는 리포트 앞쪽에 한 번 적는 공통 용어다.
var commonTerms = []string{
	"**eps**(events per second): 1초에 처리한 로그 건수. 클수록 많이 처리한다.",
	"**p50 / p95 / p99**: 여러 번 잰 값을 작은 것부터 줄 세웠을 때 50% / 95% / 99% 위치의 값. p50은 '보통 때', p95·p99는 '느린 때'다.",
	"**중앙값**: 줄 세웠을 때 가운데 값. 평균과 달리 가끔 튀는 값에 흔들리지 않는다.",
	"**ms**: 1/1000초. 1,000 ms = 1초.",
	"**MiB / GiB**: 메모리·디스크 크기 단위. 1 MiB ≈ 1.05 MB, 1 GiB ≈ 1.07 GB.",
	"**CPU %**: 코어 하나를 꽉 쓰면 100, 두 개면 200.",
	"**—**: 값이 없다(재지 못했거나 그 구성요소가 값을 내지 않는다). 0과 다르다.",
}

// pipelineFigure는 데이터가 지나는 길이다. 번호는 지표 설명 표의 '구간' 칸과 같다.
const pipelineFigure = "```\n" +
	"① loggen    가짜 장비 로그를 만들어 TCP로 보낸다\n" +
	"     │\n" +
	"     ▼\n" +
	"② ingest    로그를 받아(수신) 필드로 나눈다(파싱)\n" +
	"     │\n" +
	"     ▼\n" +
	"③ Journal   디스크에 순서대로 먼저 적어 둔다(꺼져도 잃지 않게)\n" +
	"     │\n" +
	"     ▼\n" +
	"④ 저장소    ClickHouse 또는 Lucene에 넣는다(적재)\n" +
	"     │\n" +
	"     ▼\n" +
	"⑤ 검색      server가 질의를 받아 저장소에서 찾고 센다\n" +
	"```\n"

// writeGuide는 리포트 앞쪽의 "읽는 법" 절을 쓴다: 데이터 경로 그림, 구간별 지표, 공통 용어.
func writeGuide(p func(string, ...any)) {
	p("## 0. 이 리포트 읽는 법\n\n")
	p("각 결과 표 바로 아래에 **한눈에 보기**(측정값에서 계산한 요약)와 **지표 설명**(뜻·읽는 법)이 있다. 먼저 한눈에 보기를 읽고, 숫자가 궁금하면 표와 지표 설명을 본다.\n\n")
	p("### 데이터가 지나는 길\n\n%s\n", pipelineFigure)
	p("구간별로 재는 지표(지표 설명 표의 '구간' 칸):\n\n")
	groups := map[string][]string{}
	seen := map[string]bool{}
	for _, keys := range [][]string{d1Keys, d3LoadKeys, d3ResKeys, queryColKeys, stabilityKeys} {
		for _, k := range keys {
			d, ok := metricDocs[k]
			if !ok || d.Stage == stageNone || seen[plainLabel(d.Label)] {
				continue
			}
			seen[plainLabel(d.Label)] = true
			groups[d.Stage] = append(groups[d.Stage], plainLabel(d.Label))
		}
	}
	groups[stageSearch] = append(groups[stageSearch], "질의 Q1~Q12 응답 시간")
	for _, s := range stageOrder {
		if g := groups[s.code]; len(g) > 0 {
			p("- **%s %s**: %s\n", s.code, s.name, strings.Join(g, ", "))
		}
	}
	p("\n### 자주 나오는 말\n\n")
	for _, t := range commonTerms {
		p("- %s\n", t)
	}
	p("\n")
}

func plainLabel(s string) string { return strings.ReplaceAll(s, "**", "") }

// explainBlock은 결과 표 바로 아래에 한눈에 보기(문장이 있을 때만)와 지표 설명 표를 쓴다.
// keys에 설명이 없으면 missingDoc을 적는다 — 리포트를 멈추지 않고 테스트가 잡게 한다.
func explainBlock(p func(string, ...any), summary []string, keys ...string) {
	if len(summary) > 0 {
		p("**한눈에 보기**\n\n")
		for _, s := range summary {
			p("- %s\n", s)
		}
		p("\n")
	}
	p("**지표 설명**\n\n%s\n", explainHeader)
	for _, k := range keys {
		d, ok := metricDocs[k]
		if !ok {
			d = metricDoc{Label: k, Stage: stageNone, Meaning: missingDoc, Read: missingDoc}
		}
		p("| %s | %s | %s | %s |\n", plainLabel(d.Label), d.Stage, d.Meaning, d.Read)
	}
	p("\n")
}

const explainHeader = "| 지표 | 구간 | 뜻 | 읽는 법 |\n|---|---|---|---|"

// ---- 한눈에 보기: 측정값에서 계산한 문장 ----

// similarRatio 안의 차이는 "비슷하다"로 적는다. 한 번 잰 값의 잡음보다 작을 수 있는 차이를
// 우열로 읽지 않게 하려는 것이다(재현성 절의 변동폭 기준 10%와 맞춘다).
const similarRatio = 1.1

// maxSummaryLines는 한눈에 보기의 최대 줄 수다. 길면 "한눈에"가 아니다.
const maxSummaryLines = 4

// ratioOf는 큰 값 ÷ 작은 값과 a가 더 큰지를 돌려준다. 둘 중 하나라도 없거나 0 이하이면 ok=false.
func ratioOf(a, b *float64) (r float64, aBigger, ok bool) {
	if a == nil || b == nil || *a <= 0 || *b <= 0 || math.IsNaN(*a) || math.IsNaN(*b) {
		return 0, false, false
	}
	if *a >= *b {
		return *a / *b, true, true
	}
	return *b / *a, false, true
}

// subj는 이름에 주격 조사를 붙인다. 이 리포트에 나오는 이름만 다룬다.
func subj(name string) string {
	switch name {
	case "Lucene":
		return "Lucene이"
	default: // ClickHouse, Go, Java: 받침 없이 읽는다
		return name + "가"
	}
}

// commas는 정수 부분에 천 단위 쉼표를 넣는다(21836 → 21,836).
func commas(v float64) string {
	s := fmt.Sprintf("%.0f", v)
	neg := strings.HasPrefix(s, "-")
	s = strings.TrimPrefix(s, "-")
	var b strings.Builder
	for i, c := range s {
		if i > 0 && (len(s)-i)%3 == 0 {
			b.WriteByte(',')
		}
		b.WriteRune(c)
	}
	if neg {
		return "-" + b.String()
	}
	return b.String()
}

// compareSentence는 "<주어> 약 N배 <word>" 또는 "비슷하다"를 만든다. 비교할 수 없으면 "".
// bigWord는 a·b 중 큰 쪽을 주어로 했을 때의 말(예: "높다"), smallWord는 작은 쪽을 주어로 했을 때의 말(예: "적게 쓴다").
// preferSmall이면 작은 쪽을 주어로 쓴다(디스크·시간처럼 작은 게 좋은 지표).
func compareSentence(na string, a *float64, nb string, b *float64, preferSmall bool, bigWord, smallWord string) string {
	r, aBig, ok := ratioOf(a, b)
	if !ok {
		return ""
	}
	if r < similarRatio {
		return "비슷하다"
	}
	big, small := na, nb
	if !aBig {
		big, small = nb, na
	}
	if preferSmall {
		return fmt.Sprintf("%s %s보다 약 %.1f배 %s", subj(small), big, r, smallWord)
	}
	return fmt.Sprintf("%s %s보다 약 %.1f배 %s", subj(big), small, r, bigWord)
}

func capLines(s []string) []string {
	if len(s) > maxSummaryLines {
		return s[:maxSummaryLines]
	}
	return s
}

// envSummary는 측정 환경이 숫자 해석에 주는 영향을 적는다.
func envSummary(e *EnvReport) []string {
	if e == nil {
		return nil
	}
	var out []string
	wsl := strings.Contains(strings.ToLower(e.Kernel), "microsoft")
	if wsl {
		out = append(out, "WSL(윈도 안에서 도는 리눅스)에서 쟀다. 디스크·CPU가 가상이라 숫자는 절대값이 아니라 경향을 보는 데만 쓴다.")
	}
	if e.Rotational != nil && *e.Rotational {
		s := "데이터 디스크가 HDD(회전 디스크)로 보인다. 흩어진 데이터를 읽는 질의는 SSD보다 느릴 수 있다."
		if wsl {
			s += " 단, WSL 가상 디스크는 실제 디스크와 관계없이 HDD로 보일 수 있다."
		}
		out = append(out, s)
	}
	if e.CPUs > 0 && e.MemTotalBytes > 0 {
		out = append(out, fmt.Sprintf("CPU 스레드 %d개, 메모리 %s를 loggen·bench·측정 대상이 함께 쓴다. 전용 송신기를 둔 경우보다 eps가 낮게 나온다.", e.CPUs, fmtBytes(e.MemTotalBytes)))
	}
	return capLines(out)
}

// storeBound는 ingest가 저장 단계를 기다리는 모양인지 본다: 저장 완료 속도가 받는 속도의
// 절반도 안 되는데 ingest CPU는 코어 하나도 다 쓰지 않는다. 숫자만으로 원인을 단정할 수
// 없어 문장은 "~일 수 있다"로 쓴다.
func storeBound(m d1Metrics) bool {
	return m.RecvEPS != nil && m.E2EEPS != nil && m.CPU != nil && *m.E2EEPS < *m.RecvEPS/2 && *m.CPU < 100
}

func d1Summary(g, j d1Metrics) []string {
	var out []string
	if c := compareSentence("Go", g.E2EEPS, "Java", j.E2EEPS, false, "높다", ""); c != "" {
		s := fmt.Sprintf("끝까지 저장된 처리량(지속 최대 eps)은 Go %s, Java %s", commas(*g.E2EEPS), commas(*j.E2EEPS))
		if c == "비슷하다" {
			s += "로 비슷하다."
			if storeBound(g) && storeBound(j) {
				s += " 둘 다 받는 속도(수신 eps)보다 크게 낮고 ingest CPU는 코어 1개도 다 쓰지 않는다 — 언어보다 저장 단계(ClickHouse)가 병목이기 때문일 수 있다."
			}
		} else {
			s += "로 " + c + "."
		}
		out = append(out, s)
	}
	if c := compareSentence("Go", g.EPSPerCore, "Java", j.EPSPerCore, false, "많다", ""); c != "" {
		if c == "비슷하다" {
			out = append(out, "코어 하나로 처리하는 양(코어당 eps)은 두 언어가 비슷하다.")
		} else {
			out = append(out, "코어 하나로 처리하는 양(코어당 eps)은 "+c+". 같은 CPU로 더 많이 받는다는 뜻이다.")
		}
	}
	if c := compareSentence("Go", g.RSSMaxMB, "Java", j.RSSMaxMB, true, "", "적게 쓴다"); c != "" {
		s := fmt.Sprintf("메모리(RSS 최대)는 Go %s MiB, Java %s MiB", commas(*g.RSSMaxMB), commas(*j.RSSMaxMB))
		if c == "비슷하다" {
			s += "로 비슷하다."
		} else {
			s += "로 " + c + "."
		}
		out = append(out, s+" Java 값에는 약 400 MB의 배치 힙이 들어 있다.")
	}
	out = append(out, lossSentences(g, j)...)
	return capLines(out)
}

func lossSentences(g, j d1Metrics) []string {
	if g.Loss != nil && j.Loss != nil && *g.Loss == 0 && *j.Loss == 0 {
		return []string{"두 언어 모두 보낸 로그를 하나도 잃지 않았다(유실률 0%)."}
	}
	var out []string
	for _, x := range []struct {
		name string
		v    *float64
	}{{"Go", g.Loss}, {"Java", j.Loss}} {
		if x.v != nil && *x.v > 0 {
			out = append(out, fmt.Sprintf("%s는 보낸 로그의 %s를 저장하지 못했다 — 처리량보다 먼저 원인을 본다.", x.name, fmtPct(x.v)))
		}
	}
	return out
}

// sameSpan은 두 엔진의 가장 긴 기간이 같을 때만 둘을 돌려준다. 기간이 다르면 건수가 달라 비교하지 않는다.
func sameSpan(r *runData) (ch, lu *d3Span) {
	ch, lu = lastSpan(r, "clickhouse"), lastSpan(r, "lucene")
	if ch == nil || lu == nil || ch.Span != lu.Span {
		return nil, nil
	}
	return ch, lu
}

func bytesPerEvent(s *d3Span) *float64 {
	if s == nil || s.Load == nil || s.Load.Stored <= 0 || s.Load.StoreBytes <= 0 {
		return nil
	}
	return fv(float64(s.Load.StoreBytes) / float64(s.Load.Stored))
}

func loadEPS(s *d3Span) *float64 {
	if s == nil {
		return nil
	}
	return endToEndEPS(s.Load)
}

func d3LoadSummary(r *runData) []string {
	var out []string
	if ch, lu := sameSpan(r); ch != nil {
		cb, lb := bytesPerEvent(ch), bytesPerEvent(lu)
		if c := compareSentence("ClickHouse", cb, "Lucene", lb, true, "", "적게 쓴다"); c != "" {
			if c == "비슷하다" {
				out = append(out, fmt.Sprintf("저장소 디스크(이벤트당 바이트)는 두 엔진이 비슷하다(%s 기준).", ch.Span))
			} else {
				out = append(out, fmt.Sprintf("같은 양을 저장하는 데 디스크를 %s(이벤트당 %.0f B vs %.0f B, %s 기준).", c, *cb, *lb, ch.Span))
			}
		}
		if c := compareSentence("ClickHouse", loadEPS(ch), "Lucene", loadEPS(lu), false, "빠르다", ""); c != "" {
			if c == "비슷하다" {
				out = append(out, "과거 데이터를 채워 넣는 속도(적재 eps)는 두 엔진이 비슷하다.")
			} else {
				out = append(out, "과거 데이터를 채워 넣는 속도(적재 eps)는 "+c+".")
			}
		}
	}
	// 다 들어갔는지는 비교보다 먼저 읽어야 하므로 앞에 둔다(줄 수 상한에 잘리지 않게).
	return capLines(append(loadCompleteness(r), out...))
}

// loadCompleteness는 적재가 목표만큼 들어갔는지와, 수신이 밀려 loggen이 기다린 일을 쉬운 말로 적는다.
func loadCompleteness(r *runData) []string {
	var out []string
	for _, eng := range engines {
		d := r.D3[eng]
		if d == nil {
			continue
		}
		for _, s := range d.Spans {
			if s.Load == nil {
				continue
			}
			if loadDone(s.Load) != "예" {
				out = append(out, fmt.Sprintf("%s %s는 목표 건수만큼 다 들어가지 않았다 — '다 들어갔나' 칸에서 모자란 건수와 원인을 본다.", eng, s.Span))
				continue
			}
			if s.Load.SlowWrites > 0 || s.Load.Reconnects > 0 {
				out = append(out, fmt.Sprintf("%s %s 적재 중 수신 쪽이 밀려 loggen이 기다린 일이 있었다(5초 넘게 기다린 쓰기 %d번, 다시 연결 %d번). "+
					"버리지 않고 기다려 목표 건수는 다 들어갔다. 그 기다림만큼 적재 eps가 낮게 나온다.",
					eng, s.Span, s.Load.SlowWrites, s.Load.Reconnects))
			}
		}
	}
	return out
}

func d3ResSummary(r *runData) []string {
	var out []string
	ch, lu := sameSpan(r)
	if ch == nil {
		return nil
	}
	var cf, lf *float64
	if ch.Fresh != nil {
		cf = ch.Fresh.LagP95
	}
	if lu.Fresh != nil {
		lf = lu.Fresh.LagP95
	}
	if c := compareSentence("ClickHouse", cf, "Lucene", lf, true, "", "빠르다"); c != "" {
		s := fmt.Sprintf("로그가 들어와 검색에 보이기까지 95%%는 ClickHouse %.1f초, Lucene %.1f초 안이다 — ", *cf/1000, *lf/1000)
		if c == "비슷하다" {
			s += "비슷하다."
		} else {
			s += c + "."
		}
		out = append(out, s)
	}
	cc, lc := storeCostOf(ch.LoadWatch, "clickhouse"), storeCostOf(lu.LoadWatch, "lucene")
	if c := compareSentence("ClickHouse", cc.rss[2], "Lucene", lc.rss[2], true, "", "적다"); c != "" && c != "비슷하다" {
		out = append(out, "저장에 드는 메모리((c) 합계 RSS 최대)는 "+c+".")
	}
	if c := compareSentence("ClickHouse", cc.cpu[2], "Lucene", lc.cpu[2], true, "", "적게 쓴다"); c != "" && c != "비슷하다" {
		out = append(out, "저장에 드는 CPU((c) 합계 중앙값)는 "+c+".")
	}
	if cc.legacy {
		out = append(out, "ClickHouse (a) 저장소 칸은 잘못된 프로세스를 잰 이전 결과라 비웠다. 저장 비용 비교는 재측정 뒤에 한다.")
	}
	return capLines(out)
}

// querySummary는 검색형·통계형 질의를 각각 몇 개에서 어느 엔진이 빨랐는지 센다(client p50 기준).
func querySummary(ch, lu *QueryReport) []string {
	if ch == nil || lu == nil {
		return nil
	}
	var out []string
	for _, k := range []struct{ kind, name string }{{string(queryset.KindSearch), "검색"}, {string(queryset.KindStats), "통계"}} {
		if s := kindSentence(ch, lu, k.kind, k.name); s != "" {
			out = append(out, s)
		}
	}
	if ch.Dashboard != nil && lu.Dashboard != nil && ch.Dashboard.DashboardP50 != nil && lu.Dashboard.DashboardP50 != nil {
		cd, ld := ch.Dashboard.DashboardP50, lu.Dashboard.DashboardP50
		if c := compareSentence("ClickHouse", cd, "Lucene", ld, true, "", "빠르다"); c != "" {
			out = append(out, fmt.Sprintf("대시보드 하나가 다 뜨는 시간(Q11 p50)은 ClickHouse %.1f초, Lucene %.1f초다 — %s.", *cd/1000, *ld/1000, c))
		}
	}
	var failed []string
	diffRows := 0
	for _, name := range queryNames(ch, lu) {
		a, b := findQ(ch, name), findQ(lu, name)
		if a != nil && a.Samples == 0 {
			failed = append(failed, "ClickHouse "+name)
		}
		if b != nil && b.Samples == 0 {
			failed = append(failed, "Lucene "+name)
		}
		if a != nil && b != nil && a.ReturnedRows != nil && b.ReturnedRows != nil && *a.ReturnedRows != *b.ReturnedRows {
			diffRows++
		}
	}
	if len(failed) > 0 {
		out = append(out, strings.Join(failed, ", ")+"은(는) 실행하지 못했다 — 비고 칸의 오류를 본다. 이 질의는 비교에서 뺐다.")
	}
	if diffRows > 0 {
		out = append(out, fmt.Sprintf("결과 행 수가 엔진끼리 다른 질의가 %d개 있다 — 시간 비교 전에 같은 일을 했는지 본다.", diffRows))
	}
	return capLines(out)
}

func kindSentence(ch, lu *QueryReport, kind, kindName string) string {
	var ratios []float64 // ClickHouse 시간 ÷ Lucene 시간
	chWins, luWins := 0, 0
	for _, a := range ch.Queries {
		b := findQ(lu, a.Name)
		if a.Kind != kind || b == nil || a.Samples == 0 || b.Samples == 0 || a.ClientP50 == nil || b.ClientP50 == nil || *a.ClientP50 <= 0 || *b.ClientP50 <= 0 {
			continue
		}
		x := *a.ClientP50 / *b.ClientP50
		ratios = append(ratios, x)
		switch {
		case x > 1:
			luWins++
		case x < 1:
			chWins++
		}
	}
	if len(ratios) == 0 {
		return ""
	}
	s := fmt.Sprintf("%s 질의 %d개 중 Lucene이 %d개, ClickHouse가 %d개에서 빨랐다(client p50 기준)", kindName, len(ratios), luWins, chWins)
	med := *quantile(ratios, 0.5)
	switch {
	case med >= similarRatio:
		s += fmt.Sprintf(". 가운데 값으로 Lucene이 약 %.1f배 빠르다.", med)
	case med <= 1/similarRatio:
		s += fmt.Sprintf(". 가운데 값으로 ClickHouse가 약 %.1f배 빠르다.", 1/med)
	default:
		s += ". 가운데 값은 비슷하다."
	}
	return s
}

// variationOf는 가장 긴 기간의 질의별 p95/p50 비의 중앙값이다(§3.4 표와 같은 값).
func variationOf(d *d3Data) *float64 {
	var ratios []float64
	if n := len(d.Spans); n > 0 && d.Spans[n-1].Query != nil {
		for _, q := range d.Spans[n-1].Query.Queries {
			if q.ClientP50 != nil && q.ClientP95 != nil && *q.ClientP50 > 0 {
				ratios = append(ratios, *q.ClientP95 / *q.ClientP50)
			}
		}
	}
	return quantile(ratios, 0.5)
}

// stableVariation 아래의 p95/p50 비는 "응답이 고른 편"으로 읽는다. 느린 때가 보통 때의
// 1.5배를 넘지 않으면 사용자가 들쭉날쭉함을 크게 느끼지 않는다고 보는 작업자 기준이다.
const stableVariation = 1.5

func stabilitySummary(r *runData) []string {
	var out, rec, vars []string
	allCaught, anyRestart, allStable, anyVar := true, false, true, false
	for _, eng := range engines {
		d := r.D3[eng]
		if d == nil {
			continue
		}
		if d.Restart != nil {
			anyRestart = true
			rec = append(rec, fmt.Sprintf("%s %.1f초", eng, d.Restart.CaughtUpSeconds))
			if !d.Restart.CaughtUp {
				allCaught = false
				out = append(out, eng+"는 재시작 뒤 제한 시간 안에 검색 지연을 회복하지 못했다.")
			}
		}
		if v := variationOf(d); v != nil {
			anyVar = true
			vars = append(vars, fmt.Sprintf("%s %.2f", eng, *v))
			allStable = allStable && *v < stableVariation
		}
	}
	if anyRestart {
		s := "저장 프로세스를 강제로 끈 뒤 검색이 다시 따라잡기까지 " + strings.Join(rec, ", ") + " 걸렸다."
		if allCaught {
			s += " 모두 기준(검색 가능 지연 5초 이하) 안으로 돌아왔다."
		}
		out = append([]string{s}, out...)
	}
	if anyVar {
		s := "느린 때가 보통 때의 몇 배인지(p95/p50): " + strings.Join(vars, ", ") + "."
		if allStable {
			s += fmt.Sprintf(" 모두 %.1f 아래라 응답이 고른 편이다.", stableVariation)
		}
		out = append(out, s)
	}
	return capLines(out)
}

// betterOf는 두 엔진 중 더 나은 쪽 이름을 돌려준다. 비슷하면 "비슷", 비교할 수 없으면 "".
func betterOf(ch, lu *float64, lowerBetter bool) string {
	r, chBig, ok := ratioOf(ch, lu)
	switch {
	case !ok:
		return ""
	case r < similarRatio:
		return "비슷"
	case chBig != lowerBetter:
		return "ClickHouse"
	default:
		return "Lucene"
	}
}

func weightSummary(r *runData) []string {
	ch, lu := lastSpan(r, "clickhouse"), lastSpan(r, "lucene")
	if ch == nil || lu == nil {
		return nil
	}
	qOf := func(s *d3Span) *QueryReport { return s.Query }
	frOf := func(s *d3Span) *float64 {
		if s.Fresh == nil {
			return nil
		}
		return s.Fresh.LagP95
	}
	items := []struct {
		name string
		best string
	}{
		{"검색 응답", betterOf(medianClient(qOf(ch), searchIDs, false), medianClient(qOf(lu), searchIDs, false), true)},
		{"통계 응답", betterOf(medianClient(qOf(ch), statsIDs, false), medianClient(qOf(lu), statsIDs, false), true)},
		{"적재 속도", betterOf(loadEPS(ch), loadEPS(lu), false)},
		{"검색 가능 지연", betterOf(frOf(ch), frOf(lu), true)},
		{"디스크 효율", betterOf(bytesPerEvent(ch), bytesPerEvent(lu), true)},
	}
	var parts []string
	for _, it := range items {
		switch it.best {
		case "":
		case "비슷":
			parts = append(parts, it.name+" 비슷")
		default:
			parts = append(parts, it.name+" "+it.best)
		}
	}
	if len(parts) == 0 {
		return nil
	}
	return []string{
		"근거 숫자로 더 나은 쪽: " + strings.Join(parts, ", ") + ". (차이가 10% 안이면 비슷)",
		"점수는 가중치와 측정 밖 항목(확장성·멀티테넌시·개발 비용)까지 보고 사람이 매긴다.",
	}
}

// reproRow는 재현성 표의 한 줄이다.
type reproRow struct {
	name string
	a, b *float64
}

func (r reproRow) variation() *float64 {
	if r.a == nil || r.b == nil || (*r.a+*r.b) == 0 {
		return nil
	}
	return fv(math.Abs(*r.a-*r.b) / ((*r.a + *r.b) / 2))
}

// reproThreshold는 재현성 판단 기준(10%)이다. similarRatio와 같은 크기다.
const reproThreshold = 0.10

func reproSummary(rows []reproRow) []string {
	var worst *reproRow
	var worstV float64
	over := 0
	for i := range rows {
		v := rows[i].variation()
		if v == nil {
			continue
		}
		if *v > reproThreshold {
			over++
		}
		if worst == nil || *v > worstV {
			worst, worstV = &rows[i], *v
		}
	}
	if worst == nil {
		return nil
	}
	out := []string{fmt.Sprintf("두 번 잰 값이 가장 크게 다른 지표는 %s(변동폭 %.1f%%)다.", worst.name, worstV*100)}
	if over == 0 {
		out = append(out, "모든 지표의 변동폭이 10% 안이다 — 다시 재도 같은 결론이 나온다고 볼 수 있다.")
	} else {
		out = append(out, fmt.Sprintf("변동폭이 10%%를 넘는 지표가 %d개다 — 그 지표에서 10%% 안팎의 엔진·언어 차이는 우연일 수 있다.", over))
	}
	return out
}
