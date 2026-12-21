/*
 * J30 시안 공통 스크립트 — 셸·알람 목록 그리기, 테마 토글, 클릭 누계, 거르기 알약, 실시간 갱신 흉내.
 * 네트워크를 쓰지 않는다. 데이터는 전부 아래의 가짜 값(사설·문서용 IP, example 도메인)이다.
 *
 * 클릭 누계: 화면마다 <body data-clicks="N">이 "주 흐름으로 왔을 때"의 값이다. 다른 길로 오면 링크가 ?c=N을 실어 와
 * 그 값을 쓴다. 화면을 옮기는 링크(data-nav)와 제자리 동작(data-act)을 누를 때마다 1씩 더한다 — 그래야
 * 어떤 길로 눌러 와도 누계가 실제 클릭 수와 같다.
 */
(function () {
  'use strict';

  var params = new URLSearchParams(location.search);

  // ── 테마: 다크 기본. 파일로 열면 localStorage가 막힐 수 있어 주소(?t=)로도 넘긴다. ──
  function storedTheme() {
    try { return localStorage.getItem('cf-theme'); } catch (e) { return null; }
  }
  var theme = params.get('t') || storedTheme() || 'dark';
  if (theme !== 'light' && theme !== 'dark') theme = 'dark';
  document.documentElement.setAttribute('data-theme', theme);

  function setTheme(next) {
    theme = next;
    document.documentElement.setAttribute('data-theme', theme);
    try { localStorage.setItem('cf-theme', theme); } catch (e) { /* 파일 열기에서 막히면 주소로만 넘긴다 */ }
    var b = document.getElementById('theme-btn');
    if (b) b.textContent = theme === 'dark' ? '☀ 라이트' : '☾ 다크';
  }

  // ── 클릭 누계 ──
  var clicks = 0;
  var LIMIT = 5;
  function renderClicks() {
    var el = document.getElementById('clicks');
    if (!el) return;
    var step = document.body.getAttribute('data-step') || '';
    el.className = 'clicks' + (clicks > LIMIT ? ' over' : '');
    el.innerHTML =
      '시안 · 클릭 누계 <b>' + clicks + '</b> / ' + LIMIT +
      (step ? '<br>' + step : '') +
      '<a href="index.html" data-nav-free>시안 목차</a>';
  }

  function withState(href, nextClicks) {
    var u = href.split('#');
    var base = u[0];
    var sep = base.indexOf('?') >= 0 ? '&' : '?';
    return base + sep + 'c=' + nextClicks + '&t=' + theme + (u[1] ? '#' + u[1] : '');
  }

  // ── 셸 ──
  var MENU = [
    ['Dashboard', [['개요', '#']]],
    ['Monitor', [['보안 관제', '#'], ['알람', '01-alerts.html', 'alerts'], ['장비', '#']]],
    ['Search', [['검색', '#'], ['통계', '#']]],
    ['Analysis', [['조사', '#'], ['위협 분석', '#']]],
    ['Report', [['보고서', '#']]],
    ['System', [['Ingestion', '#'], ['알람 룰', '#'], ['Users', '#']]],
  ];

  function renderShell() {
    var g = document.getElementById('gnb');
    if (g) {
      g.className = 'gnb';
      g.innerHTML =
        '<span class="mark">T</span><span class="product">Clips</span>' +
        '<span class="crumb">' + (document.body.getAttribute('data-crumb') || 'Monitor › 알람') + '</span>' +
        '<span class="spacer"></span>' +
        '<span class="small sec">기간: 최근 24시간</span>' +
        '<a class="gbtn" href="01-alerts.html" data-nav title="열린 알람(종). 누르면 알람 목록">🔔 <span class="bell-badge">6</span></a>' +
        '<button class="gbtn" id="theme-btn" type="button"></button>' +
        '<span class="gbtn">kim.sec · 운영자</span>';
      document.getElementById('theme-btn').addEventListener('click', function () {
        setTheme(theme === 'dark' ? 'light' : 'dark');
      });
      setTheme(theme);
    }
    var s = document.getElementById('side');
    if (s) {
      s.className = 'side';
      var h = '';
      MENU.forEach(function (m) {
        h += '<div class="grp">' + m[0] + '</div>';
        m[1].forEach(function (it) {
          var on = it[2] === 'alerts';
          h += '<a href="' + it[1] + '"' + (on ? ' class="on" data-nav' : ' data-dead') + '>' + it[0] +
            (on ? '<span class="cnt bell-badge">6</span>' : '') + '</a>';
        });
      });
      s.innerHTML = h;
    }
  }

  // ── 알람 목록(가짜 데이터) ──
  // 대상 칸: ent = 개체 값(옆 패널), 장비·심각도 = 범주 값(거르기) — G7 규칙을 시안에서 보이기 위해.
  var ALERTS = [
    { id: 'A-1043', sev: 'high', title: 'IPS: 높은 심각도 공격 탐지 — SQL Injection 시도', tgt: ['203.0.113.45', '10.10.20.15'],
      n: 37, first: '10:03:40', last: '10:07:12', dev: 'IPS-01', dtype: 'IPS', cond: 'on', st: 'new', who: '', fresh: true },
    { id: 'A-1042', sev: 'high', title: '방화벽: 같은 출발지 대량 차단', tgt: ['203.0.113.45'],
      n: 34, first: '10:02:14', last: '10:07:51', dev: 'FW-01', dtype: '방화벽', cond: 'on', st: 'new', who: '', main: true },
    { id: 'A-1041', sev: 'critical', title: 'DDoS: 공격 시작 — UDP flood', tgt: ['10.10.0.20'],
      n: 1, first: '09:51:08', last: '09:51:08', dev: 'DDOS-01', dtype: 'DDoS', cond: 'on', st: 'assigned', who: 'lee.soc' },
    { id: 'A-1039', sev: 'high', title: 'IPS: 높은 심각도 공격 탐지 — Apache Struts RCE 시도', tgt: ['198.51.100.23', '10.10.20.31'],
      n: 4, first: '09:12:30', last: '09:40:02', dev: 'IPS-01', dtype: 'IPS', cond: 'off', st: 'ack', who: 'kim.sec' },
    { id: 'A-1038', sev: 'medium', title: '디스크 부족 — /data 87%', tgt: null, tgtText: 'server · /data',
      n: 1, first: '08:55:00', last: '10:07:00', dev: '–', dtype: '시스템', cond: 'on', st: 'ack', who: 'admin' },
    { id: 'A-1037', sev: 'high', title: '장비 로그 끊김', tgt: null, tgtText: 'FW-02',
      n: 1, first: '08:47:10', last: '08:47:10', dev: 'FW-02', dtype: '방화벽', cond: 'on', st: 'new', who: '' },
    { id: 'A-1036', sev: 'high', title: '방화벽: 같은 출발지 대량 차단', tgt: ['192.0.2.77'],
      n: 71, first: '08:40:22', last: '08:52:10', dev: 'FW-01', dtype: '방화벽', cond: 'off', st: 'resolved', who: 'kim.sec', why: '조치함' },
    { id: 'A-1035', sev: 'high', title: 'IPS: 높은 심각도 공격 탐지 — Log4Shell 시도', tgt: ['198.51.100.61', '10.10.20.15'],
      n: 2, first: '07:58:41', last: '07:58:44', dev: 'IPS-01', dtype: 'IPS', cond: 'off', st: 'resolved', who: 'lee.soc', why: '오탐' },
  ];
  var SEV = { critical: '심각', high: '높음', medium: '중간' };
  var ST = { new: '발생', ack: '확인', assigned: '담당', resolved: '해결' };

  function fmtN(n) { return n.toLocaleString('en-US'); }

  function ipCell(ip, isEntityStart) {
    // 시안에서 이어지는 개체는 203.0.113.45 하나다. 나머지는 눌러도 안내만 띄운다.
    if (ip === '203.0.113.45' && isEntityStart) {
      return '<a class="ent" href="03-entity-ip.html?from=list" data-nav title="옆 패널: IP 개체">' + ip + '</a>';
    }
    return '<span class="ent" data-dead title="옆 패널: IP 개체">' + ip + '</span>';
  }

  function renderAlerts() {
    var host = document.getElementById('alert-list');
    if (!host) return;
    var sel = document.body.getAttribute('data-selected');
    var compact = document.body.classList.contains('has-panel');
    var head = '<tr><th style="width:28px"><input type="checkbox" aria-label="모두 고르기"></th><th>심각도</th><th>알람</th><th>대상</th>' +
      '<th class="num" title="같은 룰·같은 대상으로 다시 발동한 횟수(AL-K2)">묶인 건수</th>' + (compact ? '' : '<th>처음</th>') + '<th>마지막</th><th>장비</th><th>조건</th><th>처리</th><th>담당</th></tr>';
    var rows = ALERTS.map(function (a) {
      var tgt = a.tgt
        ? a.tgt.map(function (ip, i) { return ipCell(ip, i === 0); }).join(' <span class="muted">→</span> ')
        : '<span class="sec">' + a.tgtText + '</span>';
      var cls = 'row' + (a.id === sel ? ' sel' : '') + (a.st === 'resolved' ? ' resolved' : '') + (a.fresh ? ' fresh' : '');
      var href = a.main ? '02-alert-panel.html' : '';
      return '<tr class="' + cls + '" data-row-href="' + href + '" data-id="' + a.id + '">' +
        '<td><input type="checkbox" aria-label="' + a.id + ' 고르기"></td>' +
        '<td><span class="sev ' + a.sev + ' cat" data-filter="심각도 = ' + SEV[a.sev] + '">' + SEV[a.sev] + '</span></td>' +
        '<td class="title-cell"><span class="muted small mono">' + a.id + '</span> ' + a.title +
        (a.fresh ? ' <span class="tag info">새</span>' : '') + '</td>' +
        '<td>' + tgt + '</td>' +
        '<td class="num"><span class="count" data-count-of="' + a.id + '">' + fmtN(a.n) + '</span></td>' +
        (compact ? '' : '<td class="mono small">' + a.first + '</td>') +
        '<td class="mono small" data-last-of="' + a.id + '">' + a.last + '</td>' +
        '<td><span class="cat" data-filter="장비 = ' + a.dev + '">' + a.dev + '</span> <span class="muted small cat" data-filter="장비 유형 = ' + a.dtype + '">' + a.dtype + '</span></td>' +
        '<td><span class="cond ' + a.cond + '">' + (a.cond === 'on' ? '진행 중' : '해소됨') + '</span></td>' +
        '<td><span class="st ' + a.st + '">' + ST[a.st] + (a.why ? ' · ' + a.why : '') + '</span></td>' +
        '<td class="small">' + (a.who || '<span class="muted">–</span>') + '</td></tr>';
    }).join('');
    host.innerHTML = '<table class="grid"><thead>' + head + '</thead><tbody>' + rows + '</tbody></table>';
  }

  // ── 실시간 갱신 흉내: A-1042 건수·마지막 시각이 오르고, "n초 전" 표시가 흐른다. ──
  function startLive() {
    var live = document.getElementById('live');
    if (!live) return;
    var age = 0;
    var a = ALERTS[1];
    var sec = 51;
    setInterval(function () {
      age++;
      if (age >= 5) {
        age = 0;
        a.n += 1;
        sec += 5;
        var m = 7 + Math.floor(sec / 60);
        var s = sec % 60;
        var t = '10:' + String(m).padStart(2, '0') + ':' + String(s).padStart(2, '0');
        document.querySelectorAll('[data-count-of="A-1042"]').forEach(function (el) { el.textContent = fmtN(a.n); });
        document.querySelectorAll('[data-last-of="A-1042"]').forEach(function (el) { el.textContent = t; });
      }
      live.querySelector('.age').textContent = age === 0 ? '방금 갱신' : age + '초 전 갱신';
    }, 1000);
  }

  // ── 거르기 알약(범주 값 누르기) ──
  function addPill(text) {
    var host = document.getElementById('pills');
    if (!host) { toast('이 화면에서는 "' + text + '"로 걸러집니다'); return; }
    var exists = Array.prototype.some.call(host.querySelectorAll('.pill span'), function (s) { return s.textContent === text; });
    if (exists) return;
    var p = document.createElement('span');
    p.className = 'pill';
    p.innerHTML = '<span></span><button type="button" aria-label="알약 지우기">✕</button>';
    p.firstChild.textContent = text;
    p.lastChild.addEventListener('click', function () { p.remove(); });
    host.appendChild(p);
    toast('필터 추가됨: ' + text + ' · 되돌리기 Ctrl+Z');
  }

  var toastTimer;
  function toast(msg) {
    var t = document.getElementById('toast');
    if (!t) {
      t = document.createElement('div');
      t.id = 'toast';
      t.className = 'toast';
      document.body.appendChild(t);
    }
    t.textContent = msg;
    t.classList.add('show');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { t.classList.remove('show'); }, 2600);
  }

  function bump() { clicks++; renderClicks(); }

  function onClick(e) {
    var el = e.target.closest('[data-filter],[data-nav],[data-act],[data-dead],[data-row-href],[data-nav-free]');
    if (!el) return;
    if (el.hasAttribute('data-nav-free')) return; // 시안 목차는 누계에 넣지 않는다
    if (el.hasAttribute('data-filter')) {
      e.preventDefault();
      e.stopPropagation();
      bump();
      addPill(el.getAttribute('data-filter'));
      return;
    }
    if (el.hasAttribute('data-dead')) {
      e.preventDefault();
      e.stopPropagation();
      toast('시안은 A-1042 → 203.0.113.45 흐름만 이어 두었습니다');
      return;
    }
    if (el.hasAttribute('data-nav')) {
      e.preventDefault();
      location.href = withState(el.getAttribute('href'), clicks + 1);
      return;
    }
    if (el.hasAttribute('data-act')) {
      bump();
      return; // 화면별 스크립트가 동작을 붙인다
    }
    if (el.hasAttribute('data-row-href')) {
      if (e.target.closest('input')) return;
      var href = el.getAttribute('data-row-href');
      if (!href) { toast('시안은 A-1042 흐름만 이어 두었습니다'); return; }
      location.href = withState(href, clicks + 1);
    }
  }

  window.CF = { toast: toast, bump: bump, addPill: addPill };

  document.addEventListener('DOMContentLoaded', function () {
    var c = parseInt(params.get('c'), 10);
    clicks = isNaN(c) ? parseInt(document.body.getAttribute('data-clicks') || '0', 10) : c;
    renderShell();
    renderAlerts();
    if (!document.getElementById('clicks')) {
      var d = document.createElement('div');
      d.id = 'clicks';
      document.body.appendChild(d);
    }
    renderClicks();
    startLive();
    document.addEventListener('click', onClick);
    document.addEventListener('keydown', function (e) {
      // Esc = 옆 패널 닫기(설계 §2.4). 시안에서는 목록 화면으로 간다.
      if (e.key === 'Escape' && document.body.classList.contains('has-panel')) {
        location.href = withState('01-alerts.html', clicks + 1);
      }
    });
  });
})();
