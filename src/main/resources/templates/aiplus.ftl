<#import "/layout/layout.ftl" as layout>
<@layout.page section="aiplus" crumb=["AI PLUS"] noSidebar=true>

<div class="aiplus">

    <#-- ===== 왼쪽 패널 ===== -->
    <div class="aiplus__left">
        <div class="aiplus__left-body">

            <#-- 오늘의 AI 크레딧 -->
            <div class="aiplus__credits">
                <div class="aiplus__credits-row">
                    <span class="aiplus__credits-label">Today AI credits</span>
                    <span class="aiplus__credits-badge"><strong>100</strong>/500</span>
                </div>
                <div class="aiplus__credits-track">
                    <div class="aiplus__credits-bg"></div>
                    <div class="aiplus__credits-fill" style="width:20%"></div>
                </div>
            </div>

            <#-- 메뉴 -->
            <nav class="aiplus__menu">
                <a href="#" class="aiplus__menu-item" data-menu="log">
                    <span class="aiplus__menu-icon">
                        <img src="/images/icon-log-analysis-selected.svg" class="icon-sel" alt="" width="20" height="20">
                        <img src="/images/icon-log-analysis.svg" class="icon-def" alt="" width="20" height="20">
                    </span>
                    로그 분석
                </a>
                <a href="#" class="aiplus__menu-item" data-menu="report">
                    <span class="aiplus__menu-icon">
                        <img src="/images/icon-report-selected.svg" class="icon-sel" alt="" width="20" height="20">
                        <img src="/images/icon-report.svg" class="icon-def" alt="" width="20" height="20">
                    </span>
                    통합 보고서
                </a>
            </nav>

            <#-- 최근 항목 -->
            <div class="aiplus__recent">
                <div class="aiplus__recent-header">최근 항목</div>
                <div class="aiplus__recent-list" id="recentList"></div>
            </div>

        </div>
    </div>

    <#-- ===== 오른쪽 메인 영역 ===== -->
    <div class="aiplus__main" id="mainArea">

        <#-- 빈 상태 -->
        <div class="aiplus__empty" id="emptyState" style="display:none">
            <div class="aiplus__empty-orb">
                <div class="aiplus__orb-ring aiplus__orb-ring--1"></div>
                <div class="aiplus__orb-ring aiplus__orb-ring--2"></div>
                <div class="aiplus__orb-ring aiplus__orb-ring--3"></div>
                <div class="aiplus__orb-ring aiplus__orb-ring--4"></div>
                <div class="aiplus__orb-icon">
                    <img src="/images/ai-icon-orb.svg" alt="" width="72" height="71">
                </div>
            </div>
            <div class="aiplus__empty-text">
                <p>요청된 분석이 없습니다.</p>
                <p>로그 분석 또는 통합 보고서가 생성되면</p>
                <p>분석 이력이 나타납니다.</p>
            </div>
        </div>

        <#-- 목록 상태 -->
        <div class="ailist" id="listState" style="display:none">
            <div class="ailist__body">
                <div class="ailist__inner">
                    <div class="ailist__header" id="listHeader">
                        <span class="ailist__header-icon" id="listHeaderIcon"></span>
                        <span class="ailist__header-title" id="listHeaderTitle"></span>
                    </div>
                    <div class="ailist__search-wrap">
                        <input type="text" id="searchInput" class="ailist__search-input" placeholder="검색">
                        <button type="button" class="ailist__search-btn" id="searchBtn" title="검색">
                            <svg viewBox="0 0 16 16" width="14" height="14" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round">
                                <circle cx="6.5" cy="6.5" r="5"/>
                                <path d="M10.5 10.5L14 14"/>
                            </svg>
                        </button>
                    </div>
                    <div id="listBody"></div>
                </div>
            </div>
        </div>

        <#-- 상세 화면 -->
        <div class="aidetail" id="detailState" style="display:none">
            <div class="aidetail__body">
                <div class="aidetail__inner">

                    <#-- 뒤로가기 -->
                    <div class="aidetail__nav">
                        <button type="button" class="aidetail__back-btn" id="detailBackBtn">
                            <svg viewBox="0 0 16 16" width="16" height="16" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                                <path d="M10 3L5 8l5 5"/>
                            </svg>
                            <span id="detailBackLabel">로그 분석</span>
                        </button>
                    </div>

                    <#-- 정보 카드 -->
                    <div class="aidetail__info">
                        <div class="aidetail__info-head">
                            <span class="aidetail__type-badge" id="detailTypeBadge">AIPS</span>
                            <button type="button" class="aidetail__newwin" title="새 창에서 열기">
                                <svg viewBox="0 0 18 18" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
                                    <path d="M10 3h5v5M15 3 8 10M7 5H4a1 1 0 0 0-1 1v8a1 1 0 0 0 1 1h8a1 1 0 0 0 1-1v-3"/>
                                </svg>
                            </button>
                        </div>
                        <div class="aidetail__info-title" id="detailTitle"></div>
                        <div class="aidetail__info-desc" id="detailDesc"></div>
                        <div class="aidetail__info-admin" id="detailAdmin"></div>
                    </div>

                    <#-- 탭 바 -->
                    <div class="aidetail__tabs-section">
                        <div class="aidetail__tabs" id="detailTabs">
                            <div class="aidetail__tab aidetail__tab--active" data-tab="result">
                                <span>로그 분석 결과</span>
                                <div class="aidetail__tab-indicator"></div>
                            </div>
                            <div class="aidetail__tab" data-tab="thinking">
                                <span>사고 과정</span>
                                <div class="aidetail__tab-indicator"></div>
                            </div>
                        </div>

                        <#-- 탭 콘텐츠: 분석 결과 -->
                        <div class="aidetail__content" id="detailTabResult"></div>

                        <#-- 탭 콘텐츠: 사고 과정 -->
                        <div class="aidetail__content" id="detailTabThinking" style="display:none">
                            <div class="aidetail__thinking-empty">사고 과정 정보가 없습니다.</div>
                        </div>

                        <div class="aidetail__disclaimer">AI 대답에는 오류가 있을 수 있습니다.</div>
                    </div>

                </div>
            </div>
        </div>

    </div>
</div>

<script>
(function () {

    /* ── 목 데이터 ──────────────────────────────────────────── */
    var AI_DATA = {
        log: [
            {id:1, status:'loading', date:'2026-03-13', type:'AIPS',
             title:'장비 이름_로그 종류_로그 수신 시간',
             desc:'분석 결과 Summary를 한줄로 보여줌',
             admin:'토큰을 사용한 관리자 ID (관리자 IP)', credits:null},
            {id:2, status:'success', date:'2026-03-13', type:'AIPS',
             title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848',
             desc:'고위험 TCP SYN Flooding (1:1) 공격이 192.10.2.28 → 192.0.0.10:80으로 시도되었으며, SIP_DIP 방식으로 차단됨',
             admin:'admin (123.123.123.123)', credits:120},
            {id:3, status:'fail', date:'2026-03-13', type:'AIPS',
             title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848',
             desc:'고위험 TCP SYN Flooding (1:1) 공격이 192.10.2.28 → 192.0.0.10:80으로 시도되었으며, SIP_DIP 방식으로 차단됨',
             admin:'admin (123.123.123.123)', credits:120},
            {id:4, status:'success', date:'2026-03-12', type:'AIPS',
             title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848',
             desc:'고위험 TCP SYN Flooding (1:1) 공격이 192.10.2.28 → 192.0.0.10:80으로 시도되었으며, SIP_DIP 방식으로 차단됨',
             admin:'admin (123.123.123.123)', credits:120},
            {id:5, status:'success', date:'2026-03-11', type:'AIPS',
             title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848',
             desc:'고위험 TCP SYN Flooding (1:1) 공격이 192.10.2.28 → 192.0.0.10:80으로 시도되었으며, SIP_DIP 방식으로 차단됨',
             admin:'admin (123.123.123.123)', credits:120},
            {id:6, status:'success', date:'2026-03-11', type:'AIPS',
             title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848',
             desc:'고위험 TCP SYN Flooding (1:1) 공격이 192.10.2.28 → 192.0.0.10:80으로 시도되었으며, SIP_DIP 방식으로 차단됨',
             admin:'admin (123.123.123.123)', credits:120},
            {id:7, status:'success', date:'2026-03-10', type:'AIPS',
             title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848',
             desc:'고위험 TCP SYN Flooding (1:1) 공격이 192.10.2.28 → 192.0.0.10:80으로 시도되었으며, SIP_DIP 방식으로 차단됨',
             admin:'admin (123.123.123.123)', credits:120},
            {id:8, status:'success', date:'2026-03-10', type:'AIPS',
             title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848',
             desc:'고위험 TCP SYN Flooding (1:1) 공격이 192.10.2.28 → 192.0.0.10:80으로 시도되었으며, SIP_DIP 방식으로 차단됨',
             admin:'admin (123.123.123.123)', credits:120}
        ],
        report: [
            {id:1, status:'success', date:'2026-04-27', type:'보고서',
             title:'통합 보고서 (2026-04-27)',
             desc:'2026년 4월 27일 전체 보안 위협 통합 분석 결과입니다.',
             admin:'admin (123.123.123.123)', credits:200},
            {id:2, status:'success', date:'2026-04-26', type:'보고서',
             title:'통합 보고서 (2026-04-26)',
             desc:'2026년 4월 26일 전체 보안 위협 통합 분석 결과입니다.',
             admin:'admin (123.123.123.123)', credits:200},
            {id:3, status:'loading', date:'2026-04-25', type:'보고서',
             title:'통합 보고서 (2026-04-25)',
             desc:'분석 결과 Summary를 한줄로 보여줌',
             admin:'토큰을 사용한 관리자 ID (관리자 IP)', credits:null},
            {id:4, status:'fail', date:'2026-04-24', type:'보고서',
             title:'통합 보고서 (2026-04-24)',
             desc:'보안 위협 분석 중 오류가 발생했습니다. 재시작이 필요합니다.',
             admin:'admin (123.123.123.123)', credits:null}
        ]
    };

    /* 최근 항목 (사이드바 — 전체 혼합, 최신순) */
    var RECENT_ALL = [
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:2},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:3},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:4},
        {title:'통합 보고서 (2026-04-27)', menu:'report', id:1},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:5},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:6},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:7},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:8},
        {title:'통합 보고서 (2026-04-26)', menu:'report', id:2},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:2},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:3},
        {title:'통합 보고서 (2026-04-25)', menu:'report', id:3},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:4},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:5},
        {title:'통합 보고서 (2026-04-24)', menu:'report', id:4},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:6},
        {title:'AIPS20000C_5791_Aips_Blacklist_2026-05-14 13:52:37.848', menu:'log', id:7},
        {title:'통합 보고서 (2026-04-23)', menu:'report', id:1}
    ];

    var activeMenu = 'log';
    var selectedId  = null;
    var selectedRecentIdx = -1;
    var restartTimers = {};

    var MENU_META = {
        log:    {label:'로그 분석',   icon:'/images/icon-log-analysis.svg'},
        report: {label:'통합 보고서', icon:'/images/icon-report.svg'}
    };

    var BADGE_COLOR = {log: '#5fb57a', report: '#8a99b1'};

    /* ── 유틸 ────────────────────────────────────────────────── */
    function esc(s) {
        return String(s)
            .replace(/&/g,'&amp;').replace(/</g,'&lt;')
            .replace(/>/g,'&gt;').replace(/"/g,'&quot;');
    }

    /* ── 상태 아이콘 HTML ─────────────────────────────────────── */
    function statusIcon(status) {
        if (status === 'success')
            return '<span class="ai-status ai-status--success" title="성공"><img class="ai-status__img" src="/images/ai-icon.svg" alt=""></span>';
        if (status === 'loading')
            return '<span class="ai-status ai-status--loading" title="분석중"><img class="ai-status__img ai-status__img--spin" src="/images/icon-status-loading.svg" alt=""></span>';
        return '<span class="ai-status ai-status--fail" title="실패"><img class="ai-status__img" src="/images/icon-status-fail.svg" alt=""></span>';
    }

    var SVG_RESTART = '<svg viewBox="0 0 14 14" width="13" height="13" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M1.5 7a5.5 5.5 0 1 0 1-3.5"/><polyline points="0.5,1.5 1.5,5 5,4.2"/></svg>';
    var SVG_DELETE  = '<svg viewBox="0 0 14 14" width="13" height="13" fill="none" stroke="currentColor" stroke-width="1.4" stroke-linecap="round" stroke-linejoin="round"><polyline points="1,3 13,3"/><path d="M4.5,3V2a.5.5,0,0,1,.5-.5h4a.5.5,0,0,1,.5.5V3"/><path d="M2.5,3l.8,9a.5.5,0,0,0,.5.5h6.4a.5.5,0,0,0,.5-.5l.8-9"/><line x1="5.5" y1="6" x2="5.5" y2="10"/><line x1="8.5" y1="6" x2="8.5" y2="10"/></svg>';

    /* ── 최근 항목 렌더 ────────────────────────────────────────── */
    function renderRecent() {
        var el = document.getElementById('recentList');
        el.innerHTML = RECENT_ALL.map(function(item, idx) {
            var active = (idx === selectedRecentIdx) ? ' aiplus__recent-entry--active' : '';
            return '<div class="aiplus__recent-entry' + active + '" data-ridx="' + idx + '">' + esc(item.title) + '</div>';
        }).join('');
    }

    /* ── 헤더 업데이트 ───────────────────────────────────────── */
    function updateHeader() {
        var meta = MENU_META[activeMenu];
        document.getElementById('listHeaderIcon').innerHTML =
            '<img src="' + meta.icon + '" width="20" height="20" alt="">';
        document.getElementById('listHeaderTitle').textContent = meta.label;
    }

    /* ── 날짜별 그룹 렌더 ────────────────────────────────────── */
    function renderCards(filtered) {
        var body = document.getElementById('listBody');

        if (!filtered.length) {
            body.innerHTML = '<div class="ailist__empty">검색 결과가 없습니다.</div>';
            return;
        }

        var groups = {}, order = [];
        filtered.forEach(function(item) {
            if (!groups[item.date]) { groups[item.date] = []; order.push(item.date); }
            groups[item.date].push(item);
        });

        var html = '';
        order.forEach(function(date) {
            html += '<div class="ailist__date-group">';
            html += '<div class="ailist__date-sep">' + date + '</div>';
            groups[date].forEach(function(item) {
                var isLoading = item.status === 'loading';
                var isFail    = item.status === 'fail';
                var isSelected = (selectedId === item.id && activeMenu === activeMenu);
                var actions   = '';
                if (isFail)     actions += '<button class="ailist__btn ailist__btn--restart" title="재시작" data-action="restart" data-id="' + item.id + '">' + SVG_RESTART + '</button>';
                if (!isLoading) actions += '<button class="ailist__btn ailist__btn--delete"  title="삭제"   data-action="delete"  data-id="' + item.id + '">' + SVG_DELETE  + '</button>';

                var creditsHtml = (item.credits !== null && item.credits !== undefined && item.status !== 'fail')
                    ? '<span class="ailist__card-credits">' + item.credits + ' credits</span>'
                    : '';

                var cls = 'ailist__card';
                if (isLoading) cls += ' ailist__card--loading';

                html += '<div class="' + cls + '" data-id="' + item.id + '">' +
                        statusIcon(item.status) +
                        '<div class="ailist__card-body">' +
                          '<div class="ailist__card-titlegrp">' +
                            '<div class="ailist__card-title">' + esc(item.title) + '</div>' +
                            '<div class="ailist__card-desc">'  + esc(item.desc)  + '</div>' +
                          '</div>' +
                          '<div class="ailist__card-footer">' +
                            '<span class="ailist__card-admin">' + esc(item.admin) + '</span>' +
                            creditsHtml +
                          '</div>' +
                        '</div>' +
                        '<div class="ailist__card-actions">' + actions + '</div>' +
                        '</div>';
            });
            html += '</div>';
        });

        body.innerHTML = html;
    }

    /* ── 전체 렌더 (목록 상태로 복귀) ───────────────────────── */
    function render() {
        selectedId = null;
        selectedRecentIdx = -1;

        var q       = document.getElementById('searchInput').value;
        var items   = AI_DATA[activeMenu];
        var filtered = q
            ? items.filter(function(i) { return i.title.indexOf(q) !== -1 || i.desc.indexOf(q) !== -1; })
            : items;

        var mainArea   = document.getElementById('mainArea');
        var emptyState = document.getElementById('emptyState');
        var listState  = document.getElementById('listState');
        var detailState = document.getElementById('detailState');

        detailState.style.display = 'none';

        if (!items.length) {
            mainArea.classList.remove('aiplus__main--list');
            emptyState.style.display = '';
            listState.style.display  = 'none';
        } else {
            mainArea.classList.add('aiplus__main--list');
            emptyState.style.display = 'none';
            listState.style.display  = '';
            updateHeader();
            renderCards(filtered);
        }

        renderRecent();
    }

    /* ── 상세 콘텐츠 HTML 생성 ────────────────────────────────── */
    function getDetailContent(item) {
        var isLog = (activeMenu === 'log');
        var html  = '';

        /* 그룹 1: 요약 */
        var summaryText = isLog
            ? '이 로그는 상태 기반 패킷 검사(Stateful Packet Inspection) 결과로 보이며, 필터 상태가 1으로 기록되어 있습니다. 제공된 로그만 기준으로 보면, 이 로그는 차단된 패킷이 0, 허용된 패킷도 0으로 기록되어 있어, 실제 통신 세션이 발생하지 않았거나, 로그에 세션 내용이 포함되지 않은 상태입니다.'
            : '통합 보고서 분석 결과, 특이 사항이 확인되지 않았습니다. 전체 보안 이벤트는 정상 범위 내에서 처리되었습니다.';

        html += '<div class="aidetail__section-group">'
              + '<div class="aidetail__section">'
              + '<div class="aidetail__section-title">요약</div>'
              + '<div class="aidetail__section-body"><p>' + esc(summaryText) + '</p></div>'
              + '</div></div>';

        html += '<div class="aidetail__divider"></div>';

        /* 그룹 2: 상세 / 한계 / 보안 관점 */
        html += '<div class="aidetail__section-group">';

        if (isLog) {
            var logItems = [
                '장비 이름: QA_DPX','장비 종류: DPX','로그 발생 시간: 2026-05-14 10:29:40.000',
                '장비 ID: a47009','로그 종류: filterStatus','로그 상세 종류: Stateful_Packet_Inspection / 3391',
                '상위 그룹: Default','세션 유지 시간: 9998520','차단 TCP(pkts): 0','차단 TCP(bytes): 0',
                '허용 TCP (pkts): 0','허용 TCP (bytes): 0','필터 상태: 1',
                'Zone 이름: IPv4TotalZone','Zone 유형: ipv4','Zone 요약 유형: total',
                '로그 수신 시간: 2026-05-14 10:29:41.481','크기: 98','장비 IP 주소: 192.168.48.***'
            ];
            html += '<div class="aidetail__section">'
                  + '<div class="aidetail__section-title">상세 로그</div>'
                  + '<div class="aidetail__section-body"><ul>';
            logItems.forEach(function(d) { html += '<li>' + esc(d) + '</li>'; });
            html += '</ul></div></div>';

            var limitItems = ['출발지 IP','도착지 IP','포트','프로토콜','애플리케이션','사용자','차단 사유','적용된 정책명','규칙명'];
            html += '<div class="aidetail__section">'
                  + '<div class="aidetail__section-title">한계</div>'
                  + '<div class="aidetail__section-body">'
                  + '<p>이 로그만으로는 다음과 같은 정보가 부족합니다. 따라서 공격 여부, C2 통신, 스캐닝, 악성 트래픽 여부를 확인할 수 없습니다.</p>'
                  + '<ul>';
            limitItems.forEach(function(d) { html += '<li>' + esc(d) + '</li>'; });
            html += '</ul></div></div>';

            var secItems = [
                '차단 TCP(pkts) 0, 차단 TCP(bytes) 0: 이 로그 시점에서는 차단된 패킷이 확인되지 않았습니다.',
                '허용 TCP (pkts) 0, 허용 TCP (bytes) 0: 허용된 패킷도 확인되지 않았습니다.',
                '필터 상태 1: 정책 적용 결과가 기록되었지만, 실제 통신 이벤트나 세션 내용은 확인되지 않습니다.',
                '세션 유지 시간 9998520: 매우 긴 값으로 보이며, normal session duration 범위를 벗어난 값일 수 있습니다.'
            ];
            html += '<div class="aidetail__section">'
                  + '<div class="aidetail__section-title">보안 관점에서의 의미</div>'
                  + '<div class="aidetail__section-body"><ul>';
            secItems.forEach(function(d) { html += '<li>' + esc(d) + '</li>'; });
            html += '</ul></div></div>';
        } else {
            html += '<div class="aidetail__section">'
                  + '<div class="aidetail__section-title">분석 상세</div>'
                  + '<div class="aidetail__section-body"><p>'
                  + esc('보고 기간 내 전체 보안 이벤트를 분석한 결과입니다. 이상 트래픽 패턴이나 공격 징후는 발견되지 않았습니다.')
                  + '</p></div></div>';
        }

        html += '</div>';

        html += '<div class="aidetail__divider"></div>';

        /* 그룹 3: 결론 */
        var conclusionText = isLog
            ? '이 로그는 상태 기반 패킷 검사 결과 로그이며, 차단된 패킷이 0, 허용된 패킷도 0으로 기록되어 있습니다. 다만, 세션 내용이 포함되어 있지 않아 공격 여부나 침해 가능성을 확인할 수 없습니다. 추가로 세션 상세 정보, 정책 적용 내역, 통신 대상 IP/포트, 사용자 정보가 필요합니다.'
            : '보고 기간 내 전체 보안 이벤트가 정상적으로 처리되었습니다. 추가 모니터링이 권장됩니다.';

        html += '<div class="aidetail__section-group">'
              + '<div class="aidetail__section">'
              + '<div class="aidetail__section-title">결론</div>'
              + '<div class="aidetail__section-body"><p>' + esc(conclusionText) + '</p></div>'
              + '</div></div>';

        return html;
    }

    /* ── 상세 화면 열기 ──────────────────────────────────────── */
    function openDetail(item, recentIdx) {
        selectedId = item.id;
        selectedRecentIdx = (recentIdx !== undefined) ? recentIdx : -1;

        /* 뱃지 */
        var badge = document.getElementById('detailTypeBadge');
        badge.textContent = item.type || 'AI';
        badge.style.background = BADGE_COLOR[activeMenu] || '#8a99b1';

        /* 정보 */
        document.getElementById('detailBackLabel').textContent = MENU_META[activeMenu].label;
        document.getElementById('detailTitle').textContent     = item.title;
        document.getElementById('detailDesc').textContent      = item.desc;
        document.getElementById('detailAdmin').textContent     = item.admin;

        /* 탭 초기화 */
        document.querySelectorAll('.aidetail__tab').forEach(function(el) {
            el.classList.remove('aidetail__tab--active');
        });
        document.querySelector('.aidetail__tab[data-tab="result"]').classList.add('aidetail__tab--active');
        document.getElementById('detailTabResult').style.display  = '';
        document.getElementById('detailTabThinking').style.display = 'none';

        /* 콘텐츠 */
        document.getElementById('detailTabResult').innerHTML = getDetailContent(item);

        /* 화면 전환 */
        var mainArea = document.getElementById('mainArea');
        mainArea.classList.add('aiplus__main--list');
        document.getElementById('emptyState').style.display  = 'none';
        document.getElementById('listState').style.display   = 'none';
        document.getElementById('detailState').style.display = '';

        /* 스크롤 초기화 */
        document.querySelector('.aidetail__body').scrollTop = 0;

        renderRecent();
    }

    /* ── 삭제 ─────────────────────────────────────────────────── */
    function deleteItem(id) {
        if (selectedId === id) {
            selectedId = null;
            selectedRecentIdx = -1;
        }
        AI_DATA[activeMenu] = AI_DATA[activeMenu].filter(function(i) { return i.id !== id; });
        render();
    }

    /* ── 재시작 ────────────────────────────────────────────────── */
    function restartItem(id) {
        if (restartTimers[id]) return;
        var item = null;
        AI_DATA[activeMenu].forEach(function(i) { if (i.id === id) item = i; });
        if (!item) return;
        item.status = 'loading';
        if (!selectedId) render(); else renderRecent();
        restartTimers[id] = setTimeout(function() {
            item.status = 'success';
            delete restartTimers[id];
            if (!selectedId) render(); else renderRecent();
        }, 3000);
    }

    /* ── 이벤트 바인딩 ────────────────────────────────────────── */
    document.addEventListener('DOMContentLoaded', function() {

        /* 메뉴 클릭 */
        document.querySelectorAll('.aiplus__menu-item').forEach(function(link) {
            link.addEventListener('click', function(e) {
                e.preventDefault();
                activeMenu = this.getAttribute('data-menu');
                document.querySelectorAll('.aiplus__menu-item').forEach(function(el) {
                    el.classList.remove('aiplus__menu-item--active');
                });
                this.classList.add('aiplus__menu-item--active');
                document.getElementById('searchInput').value = '';
                render();
            });
        });

        /* 검색 */
        document.getElementById('searchInput').addEventListener('input', function() {
            if (!selectedId) render();
        });

        /* 검색 버튼 */
        document.getElementById('searchBtn').addEventListener('click', function() {
            document.getElementById('searchInput').focus();
        });

        /* 목록 카드 / 액션 버튼 (이벤트 위임) */
        document.getElementById('listBody').addEventListener('click', function(e) {
            var btn = e.target.closest('[data-action]');
            if (btn) {
                e.stopPropagation();
                var action = btn.getAttribute('data-action');
                var id     = parseInt(btn.getAttribute('data-id'), 10);
                if (action === 'delete')  deleteItem(id);
                if (action === 'restart') restartItem(id);
                return;
            }
            var card = e.target.closest('.ailist__card');
            if (card) {
                var cid = parseInt(card.getAttribute('data-id'), 10);
                var found = null;
                AI_DATA[activeMenu].forEach(function(i) { if (i.id === cid) found = i; });
                if (found) openDetail(found, -1);
            }
        });

        /* 최근 항목 클릭 */
        document.getElementById('recentList').addEventListener('click', function(e) {
            var entry = e.target.closest('.aiplus__recent-entry');
            if (!entry) return;
            var ridx = parseInt(entry.getAttribute('data-ridx'), 10);
            var rec  = RECENT_ALL[ridx];
            if (!rec) return;

            /* 메뉴 전환 */
            if (rec.menu !== activeMenu) {
                activeMenu = rec.menu;
                document.querySelectorAll('.aiplus__menu-item').forEach(function(el) {
                    el.classList.toggle('aiplus__menu-item--active',
                        el.getAttribute('data-menu') === rec.menu);
                });
                document.getElementById('searchInput').value = '';
            }

            /* 아이템 찾기 */
            var found = null;
            AI_DATA[rec.menu].forEach(function(i) { if (i.id === rec.id) found = i; });
            if (found) {
                selectedRecentIdx = ridx;
                openDetail(found, ridx);
            }
        });

        /* 뒤로가기 버튼 */
        document.getElementById('detailBackBtn').addEventListener('click', function() {
            selectedId = null;
            document.getElementById('detailState').style.display = 'none';
            var items = AI_DATA[activeMenu];
            var mainArea = document.getElementById('mainArea');
            if (items.length) {
                mainArea.classList.add('aiplus__main--list');
                document.getElementById('listState').style.display = '';
                updateHeader();
                renderCards(items);
            } else {
                mainArea.classList.remove('aiplus__main--list');
                document.getElementById('emptyState').style.display = '';
            }
            selectedRecentIdx = -1;
            renderRecent();
        });

        /* 탭 클릭 */
        document.getElementById('detailTabs').addEventListener('click', function(e) {
            var tab = e.target.closest('.aidetail__tab');
            if (!tab) return;
            var target = tab.getAttribute('data-tab');
            document.querySelectorAll('.aidetail__tab').forEach(function(el) {
                el.classList.remove('aidetail__tab--active');
            });
            tab.classList.add('aidetail__tab--active');
            document.getElementById('detailTabResult').style.display   = (target === 'result')   ? '' : 'none';
            document.getElementById('detailTabThinking').style.display = (target === 'thinking') ? '' : 'none';
        });

        /* 초기 렌더 */
        document.querySelector('[data-menu="log"]').classList.add('aiplus__menu-item--active');
        render();
    });
}());
</script>

</@layout.page>
