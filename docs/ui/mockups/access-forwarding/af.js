/*
 * J33 시안 공통 스크립트 — 셸, 테마 토글, 클릭 누계, 보는 사람(계정 종류) 바꾸기, 알림, 거르기 알약.
 * 네트워크를 쓰지 않는다. 데이터는 전부 가짜(사설 IP·문서용 IP·example.com)다.
 *
 * 클릭 누계는 확정 시안(core-flow/shared.js)과 같은 규칙이다: <body data-clicks="N">이 주 흐름으로 왔을 때의 값,
 * 다른 길로 오면 주소의 ?c=N. 화면을 옮기는 링크(data-nav)·제자리 동작(data-act)을 누를 때마다 +1.
 *
 * 보는 사람(?r=super|admin|readonly): access.md §4.2 굵은 권한 표대로 [data-need="change|export|account"] 요소를 숨긴다.
 * 시안에서 읽기 관리자·일반 관리자 화면 차이를 같은 파일로 보이기 위해서다. 제품에서는 서버가 준 권한 집합으로 같은 일을 한다(AC-R12).
 */
(function () {
  'use strict';

  var params = new URLSearchParams(location.search);

  // ── 테마: core-flow 시안과 같은 키를 써서 두 시안을 오가도 테마가 이어진다. ──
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
    document.querySelectorAll('[data-theme-toggle]').forEach(function (b) {
      b.textContent = theme === 'dark' ? '☀ 라이트' : '☾ 다크';
    });
  }

  // ── 보는 사람 ──
  var ROLES = {
    super: { who: 'admin', label: '최상위 관리자', perms: ['view', 'change', 'export', 'account'] },
    admin: { who: 'kim.sec', label: '일반 관리자', perms: ['view', 'change', 'export'] },
    readonly: { who: 'park.view', label: '읽기 관리자', perms: ['view'] },
  };
  var role = 'super';
  function can(p) { return ROLES[role].perms.indexOf(p) >= 0; }

  // ── 클릭 누계 ──
  var clicks = 0;
  function renderClicks() {
    var el = document.getElementById('clicks');
    if (!el) return;
    var b = document.body;
    var step = b.getAttribute('data-step') || '';
    var h = '시안 · 클릭 누계 <b>' + clicks + '</b>' + (b.getAttribute('data-goal') ? ' <span class="muted">' + b.getAttribute('data-goal') + '</span>' : '') +
      (step ? '<br>' + step : '');
    if (b.hasAttribute('data-timer')) {
      h += '<br>경과 <span class="timer" id="fw-elapsed">0:00</span> / 기준 2:00 <span id="fw-est"></span>';
    }
    if (!b.hasAttribute('data-no-roles')) {
      h += '<div class="roles" title="시안 전용: 계정 종류별 화면 차이">' +
        ['super', 'admin', 'readonly'].map(function (r) {
          return '<button type="button" data-role="' + r + '" class="' + (r === role ? 'on' : '') + '">' + ROLES[r].label.replace(' 관리자', '') + '</button>';
        }).join('') + '</div>';
    }
    h += '<a href="index.html" data-nav-free>시안 목차</a>';
    el.className = 'clicks' + (b.hasAttribute('data-timer') ? ' fw' : '');
    el.innerHTML = h;
  }

  function withState(href, nextClicks, extra) {
    var u = href.split('#');
    var base = u[0];
    if (/^\.\.\//.test(base)) return href; // 다른 시안으로 가는 링크는 그대로
    var sep = base.indexOf('?') >= 0 ? '&' : '?';
    var ts = params.get('ts');
    extra = extra || '';
    // 전송 만들기 시계(ts)는 만들기를 시작한 화면에서 정하고 저장 뒤 화면까지 이어 간다.
    var carryTs = ts && extra.indexOf('&ts=') < 0 ? '&ts=' + ts : '';
    return base + sep + 'c=' + nextClicks + '&t=' + theme + '&r=' + role + carryTs + extra + (u[1] ? '#' + u[1] : '');
  }

  // ── 셸 ──
  // System 아래 배치는 이 시안의 제안이다(docs/ui/access-forwarding.md §3, 결정 필요 AF-Q1).
  var MENU = [
    ['Dashboard', [['개요', '#']]],
    ['Monitor', [['보안 관제', '#'], ['알람', '../core-flow/01-alerts.html', 'alerts'], ['Devices', '#'], ['System', '#']]],
    ['Search', [['Logs', '#']]],
    ['Analysis', [['조사', '#'], ['Statistics', '#']]],
    ['Report', [['Reports', '#']]],
    ['System', [['Ingestion', '#'], ['Devices', '#'], ['알람 룰', '#'], ['Forwarding', '06-forwarding.html', 'forwarding'],
      ['·Access', null], ['Users', '03-users.html', 'users', 'account'], ['보안 정책', '04-security-policy.html', 'policy', 'account'], ['Audit', '05-audit.html', 'audit']]],
  ];

  function renderShell() {
    var g = document.getElementById('gnb');
    if (g) {
      g.className = 'gnb';
      g.innerHTML =
        '<span class="mark">T</span><span class="product">Clips</span>' +
        '<span class="crumb">' + (document.body.getAttribute('data-crumb') || '') + '</span>' +
        '<span class="spacer"></span>' +
        '<a class="gbtn" href="#" data-dead title="열린 알람">🔔 <span class="bell-badge" id="bell">' + (document.body.getAttribute('data-bell') || '6') + '</span></a>' +
        '<button class="gbtn" type="button" data-theme-toggle></button>' +
        '<a class="gbtn" href="02-change-password.html?s=self" data-nav title="내 계정: 비밀번호 바꾸기 · 로그아웃">' + ROLES[role].who + ' · ' + ROLES[role].label + ' ▾</a>';
    }
    var s = document.getElementById('side');
    if (s) {
      s.className = 'side';
      var cur = document.body.getAttribute('data-menu');
      var h = '';
      MENU.forEach(function (m) {
        h += '<div class="grp">' + m[0] + '</div>';
        m[1].forEach(function (it) {
          if (it[1] === null) { h += '<div class="grp small muted" style="padding-left:28px;font-weight:400">' + it[0].slice(1) + '</div>'; return; }
          if (it[3] && !can(it[3])) return; // 권한 없는 메뉴는 숨긴다(AC-R12)
          var on = it[2] && it[2] === cur;
          var live = it[2];
          h += '<a href="' + it[1] + '"' + (on ? ' class="on"' : '') + (live ? ' data-nav' : ' data-dead') + '>' + it[0] + '</a>';
        });
      });
      s.innerHTML = h;
    }
  }

  // 권한 없는 단추·칸을 숨긴다. data-lack="change"는 반대로 권한이 없을 때만 보인다(안내 문구).
  function applyRole() {
    document.querySelectorAll('[data-need]').forEach(function (el) { el.hidden = !can(el.getAttribute('data-need')); });
    document.querySelectorAll('[data-lack]').forEach(function (el) { el.hidden = can(el.getAttribute('data-lack')); });
    var need = document.body.getAttribute('data-page-need');
    if (need && !can(need)) {
      // 주소를 직접 쳐서 들어온 경우: 메뉴에는 없지만 서버가 403을 주고 화면은 "권한 없음"을 보인다(AC-R14).
      var main = document.querySelector('.main');
      if (main) {
        main.innerHTML = '<div class="pagehead"><h1>' + (document.body.getAttribute('data-title') || '') + '</h1></div>' +
          '<div class="card"><div class="empty"><div class="t lock">이 화면을 볼 권한이 없습니다</div>' +
          '지금 계정(' + ROLES[role].label + ')으로는 열 수 없습니다. ' +
          (document.body.getAttribute('data-deny') || '계정 관리·보안 정책은 최상위 관리자만 합니다.') + '<br>' +
          '내 비밀번호는 오른쪽 위 내 계정에서 바꿉니다. <a href="02-change-password.html?s=self" data-nav>내 비밀번호 바꾸기</a></div></div>';
      }
      var p = document.querySelector('.panel');
      if (p) p.remove();
      document.body.classList.remove('has-panel');
    }
  }

  // ── 알림 ──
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
    toastTimer = setTimeout(function () { t.classList.remove('show'); }, 2800);
  }

  // ── 거르기 알약 ──
  function addPill(text) {
    var host = document.getElementById('pills');
    if (!host) { toast('이 화면에서는 "' + text + '"로 걸러집니다'); return; }
    var exists = Array.prototype.some.call(host.querySelectorAll('.pill span'), function (s) { return s.textContent === text; });
    if (exists) return;
    var p = document.createElement('span');
    p.className = 'pill';
    p.innerHTML = '<span></span><button type="button" aria-label="알약 지우기">✕</button>';
    p.firstChild.textContent = text;
    p.lastChild.addEventListener('click', function () { p.remove(); document.dispatchEvent(new CustomEvent('af:pills')); });
    host.appendChild(p);
    document.dispatchEvent(new CustomEvent('af:pills'));
  }

  function bump() { clicks++; renderClicks(); }
  function go(href, extra) { location.href = withState(href, clicks + 1, extra); }

  function onClick(e) {
    var r = e.target.closest('[data-role]');
    if (r && r.closest('#clicks')) {
      // 시안 전용: 같은 화면을 다른 계정 종류로 다시 연다(누계는 그대로).
      location.href = location.pathname.split('/').pop() + '?' + (function () {
        var q = new URLSearchParams(location.search);
        q.set('r', r.getAttribute('data-role'));
        q.set('c', String(clicks));
        q.set('t', theme);
        return q.toString();
      })() + location.hash;
      return;
    }
    if (e.target.closest('[data-theme-toggle]')) { setTheme(theme === 'dark' ? 'light' : 'dark'); return; }
    var el = e.target.closest('[data-filter],[data-nav],[data-act],[data-dead],[data-row-href],[data-nav-free]');
    if (!el) return;
    if (el.hasAttribute('data-nav-free')) return; // 시안 목차는 누계에 넣지 않는다
    if (el.hasAttribute('data-filter')) {
      e.preventDefault();
      bump();
      addPill(el.getAttribute('data-filter'));
      return;
    }
    if (el.hasAttribute('data-dead')) {
      e.preventDefault();
      e.stopPropagation();
      toast(el.getAttribute('data-dead') || '시안은 이 묶음(로그인·계정·감사·전송)의 흐름만 이어 두었습니다');
      return;
    }
    if (el.hasAttribute('data-nav')) {
      e.preventDefault();
      go(el.getAttribute('href'));
      return;
    }
    if (el.hasAttribute('data-act')) {
      bump();
      return; // 화면별 스크립트가 동작을 붙인다
    }
    if (el.hasAttribute('data-row-href')) {
      if (e.target.closest('input,button,a')) return;
      var href = el.getAttribute('data-row-href');
      if (!href) { toast('시안은 표시된 행만 이어 두었습니다'); return; }
      go(href);
    }
  }

  window.AF = {
    toast: toast, bump: bump, addPill: addPill, go: go, can: can,
    role: function () { return role; }, clicks: function () { return clicks; },
    roleInfo: function () { return ROLES[role]; },
    params: params, withState: withState, applyRole: applyRole,
  };

  document.addEventListener('DOMContentLoaded', function () {
    var c = parseInt(params.get('c'), 10);
    clicks = isNaN(c) ? parseInt(document.body.getAttribute('data-clicks') || '0', 10) : c;
    var r = params.get('r') || document.body.getAttribute('data-role') || 'super';
    role = ROLES[r] ? r : 'super';
    renderShell();
    setTheme(theme);
    if (!document.getElementById('clicks')) {
      var d = document.createElement('div');
      d.id = 'clicks';
      document.body.appendChild(d);
    }
    renderClicks();
    document.dispatchEvent(new CustomEvent('af:render')); // 화면별 스크립트가 그린 뒤 권한을 적용한다
    applyRole();
    document.addEventListener('click', onClick);
    document.addEventListener('keydown', function (e) {
      // Esc = 옆 패널 닫기(core-flow 설계와 같다).
      var close = document.body.getAttribute('data-close');
      if (e.key === 'Escape' && close && document.body.classList.contains('has-panel')) go(close);
    });
    document.dispatchEvent(new CustomEvent('af:ready'));
  });
})();
