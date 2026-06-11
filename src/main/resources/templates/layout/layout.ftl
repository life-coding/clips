<#--
  공통 레이아웃 매크로 (AhnLab TMS 스타일)

  구조:
    [GNB]    상단 다크바 - 브랜드 + 섹션 메뉴(아이콘+라벨) + 타이머/사용자/도움말
    [서브바]  흰 바 - 좌측 햄버거 + breadcrumb / 우측 알림 벨
    [사이드]  좌측 - 활성 섹션의 그룹(아코디언) + 하위 항목, 활성 항목 파란 강조
    [본문]    나머지 영역

  사용법:
    <#import "/layout/layout.ftl" as layout>
    <@layout.page section="system" group="setting" item="info"
                  crumb=["System","시스템 설정","시스템 정보"]>
        ...본문...
    </@layout.page>
-->

<#-- ===== GNB 섹션 아이콘 (라인 SVG) ===== -->
<#macro secIcon key>
    <#if key == "dashboard">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="12" cy="13" r="8"/><path d="M12 13l4-3"/></svg>
    <#elseif key == "search">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="11" cy="11" r="7"/><path d="M16 16l5 5"/></svg>
    <#elseif key == "analysis">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="12" cy="12" r="9"/><path d="M12 12V3 M12 12l7 4"/></svg>
    <#elseif key == "report">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><rect x="6" y="3" width="12" height="18" rx="1.5"/><path d="M9 8h6 M9 12h6 M9 16h4"/></svg>
    <#elseif key == "monitor">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="12" cy="12" r="9"/><path d="M7 13l3-3 2 2 4-5"/></svg>
    <#elseif key == "system">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="12" cy="12" r="3.2"/><path d="M12 2v3 M12 19v3 M2 12h3 M19 12h3 M5 5l2 2 M17 17l2 2 M19 5l-2 2 M7 17l-2 2"/></svg>
    </#if>
</#macro>

<#--
  섹션 정의 (GNB). 각 섹션은 사이드 그룹(group)을 가지며,
  그룹은 하위 항목(item)을 가진다. (캡처의 System 섹션 기준)
-->
<#assign sections = [
    {"key":"dashboard", "name":"Dashboard", "groups":[]},
    {"key":"search",    "name":"Search",    "groups":[]},
    {"key":"analysis",  "name":"Analysis Profiles", "groups":[]},
    {"key":"report",    "name":"Report",    "groups":[]},
    {"key":"monitor",   "name":"Monitor",   "groups":[]},
    {"key":"system",    "name":"System",    "groups":[
        {"key":"setting", "name":"시스템 설정", "icon":"⚙️", "items":[
            {"key":"info",      "name":"시스템 정보",        "url":"/"},
            {"key":"dist",      "name":"분산 관리",          "url":"/system/dist"},
            {"key":"tier",      "name":"계층 관리",          "url":"/system/tier"},
            {"key":"license",   "name":"라이선스",           "url":"/system/license"},
            {"key":"update",    "name":"업데이트",           "url":"/system/update"},
            {"key":"disk",      "name":"디스크 정리",        "url":"/system/disk"},
            {"key":"snmp",      "name":"SNMP",               "url":"/system/snmp"},
            {"key":"integrity", "name":"무결성 검사",        "url":"/system/integrity"},
            {"key":"integrityCfg","name":"무결성 검사 설정", "url":"/system/integrity-config"},
            {"key":"restart",   "name":"다시 시작/시스템종료","url":"/system/restart"}
        ]},
        {"key":"syslog",  "name":"시스템 로그", "icon":"🗄️", "items":[]},
        {"key":"admin",   "name":"관리자",      "icon":"👤", "items":[
            {"key":"adminList","name":"관리자 목록","url":"/system/admin"},
            {"key":"role",     "name":"권한 관리","url":"/system/role"}
        ]},
        {"key":"network", "name":"네트워크",    "icon":"🔗", "items":[
            {"key":"ip",   "name":"IP 설정","url":"/system/network/ip"},
            {"key":"route","name":"라우팅","url":"/system/network/route"}
        ]},
        {"key":"device",  "name":"장비 관리",   "icon":"🛠️", "items":[]},
        {"key":"assetIp", "name":"자산 IP 그룹","icon":"🧩", "items":[]},
        {"key":"geoIp",   "name":"지역 기반 IP 정책","icon":"📍","items":[]},
        {"key":"integ",   "name":"통합 관리",   "icon":"🧰", "items":[
            {"key":"link","name":"연동 설정","url":"/system/integ/link"}
        ]},
        {"key":"logmng",  "name":"로그 관리",   "icon":"🗂️", "items":[
            {"key":"policy","name":"보관 정책","url":"/system/logmng/policy"}
        ]},
        {"key":"loganal", "name":"로그 해석",   "icon":"🔁", "items":[
            {"key":"parser","name":"파서 설정","url":"/system/loganal/parser"}
        ]},
        {"key":"ftp",     "name":"보고서 FTP 서버","icon":"📑","items":[]},
        {"key":"alarm",   "name":"경보",        "icon":"🔔", "items":[
            {"key":"alarmRule","name":"경보 규칙","url":"/system/alarm/rule"}
        ]}
    ]}
]>

<#macro page title="" section="" group="" item="" crumb=[] noSidebar=false>
<#-- 활성 섹션 찾기 -->
<#assign activeSec = {}>
<#list sections as s><#if s.key == section><#assign activeSec = s></#if></#list>
<!DOCTYPE html>
<html lang="ko">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>Clips<#if title?has_content> - ${title}</#if></title>
    <link rel="stylesheet" href="/css/layout.css">
</head>
<body>
    <#-- ===== GNB ===== -->
    <header class="gnb">
        <a href="/" class="gnb__brand">
            <span class="gnb__brand-main">Clips</span>
            <span class="gnb__brand-sub">Log Manager</span>
            <span class="gnb__brand-caret">▾</span>
        </a>

        <nav class="gnb__nav">
            <#list sections as s>
                <a href="<#if s.groups?has_content && s.groups[0].items?has_content>${s.groups[0].items[0].url}<#else>#</#if>"
                   class="gnb__sec<#if s.key == section> gnb__sec--active</#if>">
                    <span class="gnb__sec-icon"><@secIcon s.key/></span>
                    <span class="gnb__sec-text">${s.name}</span>
                </a>
            </#list>
        </nav>

        <div class="gnb__right">
            <span class="gnb__timer">로그인 연장 <strong>59:59</strong></span>
            <a href="/aiplus" class="gnb__aiplus<#if section == 'aiplus'> gnb__aiplus--active</#if>" aria-label="AI PLUS">
                <span class="gnb__aiplus-icon">
                    <img src="/images/ai-icon.svg" alt="" aria-hidden="true">
                </span>
                <span class="gnb__aiplus-text">AI PLUS</span>
            </a>
            <button type="button" class="gnb__ico" aria-label="사용자">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="12" cy="8" r="4"/><path d="M4 20c0-4 4-6 8-6s8 2 8 6"/></svg>
            </button>
            <button type="button" class="gnb__ico" aria-label="도움말">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><circle cx="12" cy="12" r="9"/><path d="M9.5 9a2.5 2.5 0 1 1 3.5 2.3c-.8.4-1 .9-1 1.7"/><circle cx="12" cy="17" r="0.6" fill="currentColor"/></svg>
            </button>
        </div>
    </header>

    <#-- ===== 서브바 (breadcrumb / 알림) ===== -->
    <div class="subbar">
        <div class="subbar__left">
            <button type="button" class="subbar__ham" id="sidebarToggle" aria-label="메뉴">☰</button>
            <nav class="crumb">
                <#list crumb as c>
                    <#if c?index gt 0><span class="crumb__sep">&gt;</span></#if>
                    <span class="crumb__item<#if c?is_last> crumb__item--current</#if>">${c}</span>
                </#list>
            </nav>
        </div>
        <div class="subbar__right">
            <button type="button" class="bell" id="bellBtn" aria-label="알림">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"><path d="M6 9a6 6 0 1 1 12 0c0 5 2 6 2 6H4s2-1 2-6Z"/><path d="M10 20a2 2 0 0 0 4 0"/></svg>
                <span class="bell__badge">1</span>
            </button>
        </div>
    </div>

    <#-- ===== 탐지 알림 패널 ===== -->
    <div class="notify" id="notifyPanel">
        <div class="notify__head">
            <span class="notify__title">탐지 알림</span>
            <div class="notify__tools">
                <button type="button" title="모두 확인">✓</button>
                <button type="button" title="펼치기">⤢</button>
                <button type="button" title="복사">▭</button>
                <button type="button" title="닫기" id="notifyClose">›</button>
            </div>
        </div>
        <div class="notify__item">
            <span class="notify__dot">1</span>
            <div class="notify__body">
                <div class="notify__row">
                    <span class="notify__text">전원 장치 이상 탐지</span>
                    <span class="notify__act"><button title="수정">✎</button><button title="삭제">✕</button></span>
                </div>
                <div class="notify__time">2026-06-11 01:59:50</div>
            </div>
        </div>
    </div>

    <div class="app">
        <#-- ===== 좌측 사이드 (그룹 아코디언) ===== -->
        <#if !noSidebar>
        <aside class="sidebar" id="sidebar">
            <#if activeSec?has_content>
                <nav class="tree">
                    <#list activeSec.groups as g>
                        <#assign hasItems = g.items?has_content>
                        <#assign groupActive = (g.key == group)>
                        <div class="tree__group<#if groupActive> tree__group--open</#if>">
                            <#if hasItems>
                                <button type="button" class="tree__head js-acc">
                                    <span class="tree__icon">${g.icon}</span>
                                    <span class="tree__name">${g.name}</span>
                                    <span class="tree__caret">▾</span>
                                </button>
                                <ul class="tree__items">
                                    <#list g.items as it>
                                        <li>
                                            <a href="${it.url}"
                                               class="tree__item<#if groupActive && it.key == item> tree__item--active</#if>">
                                                ${it.name}
                                            </a>
                                        </li>
                                    </#list>
                                </ul>
                            <#else>
                                <a href="#" class="tree__head tree__head--link">
                                    <span class="tree__icon">${g.icon}</span>
                                    <span class="tree__name">${g.name}</span>
                                </a>
                            </#if>
                        </div>
                    </#list>
                </nav>
            </#if>
        </aside>
        </#if>

        <#-- ===== 본문 ===== -->
        <main class="content<#if noSidebar> content--full content--no-pad</#if>">
            <#nested>
        </main>
    </div>

    <script>
        // 사이드 그룹 아코디언
        document.querySelectorAll('.js-acc').forEach(function (btn) {
            btn.addEventListener('click', function () {
                btn.closest('.tree__group').classList.toggle('tree__group--open');
            });
        });
        // 사이드 접기/펼치기
        document.getElementById('sidebarToggle').addEventListener('click', function () {
            document.body.classList.toggle('sidebar-collapsed');
        });
        // 알림 패널 토글
        var panel = document.getElementById('notifyPanel');
        document.getElementById('bellBtn').addEventListener('click', function () {
            panel.classList.toggle('notify--open');
        });
        document.getElementById('notifyClose').addEventListener('click', function () {
            panel.classList.remove('notify--open');
        });
    </script>
</body>
</html>
</#macro>
