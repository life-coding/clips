/*
 * J33 시안 — System › Forwarding 가짜 데이터와 목록·상세 그리기.
 * 06(목록·상세)과 07(만들기 — 뒤에 목록이 보인다)이 같이 쓴다.
 *
 * 장면(?scene=)은 forwarding.md §2.2 "대상이 끊겼다 돌아오기"의 시각표를 그대로 옮겼다:
 *   before  만들기 전(규칙 #7 없음)        new   방금 만듦(10:31)
 *   down    10:04 끊긴 지 4분, 알람 발생    long  10:25 아직 끊김(보류 10%)
 *   catchup 10:26 돌아옴, 따라잡는 중       back  10:31 복귀, 알람 해소
 *   gap     5시간 끊김 → 잃은 구간
 */
(function () {
  'use strict';

  function rule7(scene) {
    var base = { id: 'fw1', no: 7, name: '10.0.5.20 전송', dest: '10.0.5.20:514', proto: 'TCP', scope: '장비 유형 = NGFW', fmt: '원본 그대로',
      enabled: true, created: '12-22 10:31 kim.sec', gaps: [], bars: [] };
    var S = {
      new: { st: 'sending', stTxt: '전송 중', eps: '3,180', bps: '1.3 MB/s', lat: '1.2초', lag: '0', hold: 0, err: '–', fresh: true,
        msg: null, bars: [0, 0, 0, 0, 0, 0, 0, 0, 0, 3180], note: '방금 만듦 — 저장한 순간부터 보낸다' },
      down: { st: 'reconnecting', stTxt: '다시 연결 중 · 4분', eps: '0', bps: '0', lat: '–', lag: '4분 · 76만 건', hold: 2, err: '10:00:03 연결 거부', alarm: 'on',
        msg: 'down', bars: [3180, 3170, 3190, 3200, 0, 0, 0, 0, null, null] },
      long: { st: 'reconnecting', stTxt: '다시 연결 중 · 25분', eps: '0', bps: '0', lat: '–', lag: '25분 · 477만 건', hold: 10, err: '10:24:58 연결 거부', alarm: 'on',
        msg: 'long', bars: [3180, 0, 0, 0, 0, 0, 0, 0, 0, 0] },
      catchup: { st: 'catching_up', stTxt: '따라잡는 중 · 약 6분 남음', eps: '9,540', bps: '4.0 MB/s', lat: '19분', lag: '19분 · 362만 건', hold: 8, err: '10:24:58 연결 거부', alarm: 'on',
        msg: 'catchup', bars: [0, 0, 0, 0, 0, 0, 0, 0, 9540, 9520] },
      back: { st: 'sending', stTxt: '전송 중', eps: '3,190', bps: '1.3 MB/s', lat: '1.1초', lag: '0', hold: 0, err: '10:24:58 연결 거부', alarm: 'off',
        msg: 'back', bars: [0, 0, 9540, 9520, 9530, 9510, 9540, 3200, 3190, 3190] },
      gap: { st: 'sending', stTxt: '전송 중 · 잃은 구간 1', eps: '3,170', bps: '1.3 MB/s', lat: '1.3초', lag: '0', hold: 0, err: '15:00:12 연결 거부', alarm: 'gap',
        msg: 'gap', gaps: [['10:00:02', '10:58:40', '약 1,140만 건', 'offset 88,412,031 ~ 99,812,450']], bars: [0, 0, 0, 9540, 9530, 9520, 9510, 3200, 3180, 3170] },
    };
    var s = S[scene];
    if (!s) return null;
    for (var k in s) base[k] = s[k];
    return base;
  }

  var OTHERS = [
    { id: 'fw2', no: 3, name: 'SOC 전체 (TLS)', dest: '10.0.6.10:6514', proto: 'TLS', scope: '전체', fmt: 'syslog 5424', enabled: true, created: '12-02 kim.sec',
      st: 'sending', stTxt: '전송 중', eps: '20,640', bps: '9.8 MB/s', lat: '0.9초', lag: '0', hold: 0, err: '–', gaps: [], bars: [20500, 20700, 20600, 20640, 20580, 20620, 20700, 20660, 20610, 20640] },
    { id: 'fw3', no: 5, name: '백업 수집 (UDP)', dest: '192.168.50.30:514', proto: 'UDP', scope: '장비 유형 = IPS, DDOS', fmt: '정규화 JSON', enabled: false, created: '12-10 lee.soc',
      st: 'paused', stTxt: '꺼 둠 · 09:40부터', eps: '0', bps: '0', lat: '–', lag: '51분 · 13만 건', hold: 21, err: '–', gaps: [], bars: [450, 0, 0, 0, 0, 0, 0, 0, 0, 0],
      note: '꺼 둔 동안에도 위치를 지키고 보류한다 — 켜면 이어 보낸다(4시간 안)' },
  ];

  function rules(scene) {
    var r7 = rule7(scene);
    return (r7 ? [r7] : []).concat(OTHERS);
  }

  function meter(p) {
    var cls = p >= 80 ? ' crit' : p >= 50 ? ' warn' : '';
    return '<span class="meter' + cls + '" title="보류 한도 사용률(4시간 또는 디스크 한도 중 큰 쪽)"><span class="bar"><i style="width:' + Math.max(p, p ? 3 : 0) + '%"></i></span>' + p + '%</span>';
  }

  function renderList(host, scene, sel, compact) {
    var rs = rules(scene);
    host.innerHTML = '<table class="grid"><thead><tr><th>상태</th><th>이름</th><th>대상</th><th>범위</th>' + (compact ? '' : '<th>형식</th>') +
      '<th class="num">EPS</th><th class="num">지연</th><th>적체</th><th title="보류 한도 사용률 — 대상이 끊긴 동안 못 보낸 로그를 Journal이 지키는 한도(기본 4시간)">보류</th>' +
      '<th title="보류 한도를 넘어 끝내 못 보낸 구간">잃은 구간</th>' + (compact ? '' : '<th>켜기</th>') + '</tr></thead><tbody>' +
      rs.map(function (r) {
        return '<tr class="row' + (sel === r.id ? ' sel' : '') + (r.fresh ? ' fresh' : '') + '" data-act="open" data-id="' + r.id + '">' +
          '<td><span class="fst ' + r.st + '">' + r.stTxt + '</span></td>' +
          '<td>' + r.name + (r.fresh ? ' <span class="tag info">새</span>' : '') + '</td>' +
          '<td class="mono small">' + r.proto.toLowerCase() + '://' + r.dest + '</td><td class="small">' + r.scope + '</td>' +
          (compact ? '' : '<td class="small">' + r.fmt + '</td>') +
          '<td class="num">' + r.eps + '</td><td class="num small">' + r.lat + '</td><td class="small mono">' + r.lag + '</td>' +
          '<td>' + meter(r.hold) + '</td><td>' + (r.gaps.length ? '<span class="tag warn">' + r.gaps.length + '개 · ' + r.gaps[0][2] + '</span>' : '<span class="muted small">없음</span>') + '</td>' +
          (compact ? '' : '<td><button class="btn sm" type="button" data-act="toggle" data-id="' + r.id + '" data-need="change">' + (r.enabled ? '끄기' : '켜기') + '</button></td>') +
          '</tr>';
      }).join('') + '</tbody></table>';
    return rs;
  }

  function tiles(scene) {
    var rs = rules(scene);
    var on = rs.filter(function (r) { return r.enabled; }).length;
    var worst = rs.filter(function (r) { return r.st === 'reconnecting'; })[0] || rs.filter(function (r) { return r.st === 'catching_up'; })[0];
    var gaps = rs.reduce(function (n, r) { return n + r.gaps.length; }, 0);
    var eps = rs.reduce(function (n, r) { return n + (+String(r.eps).replace(/,/g, '') || 0); }, 0);
    return '<div class="tile"><div class="k">켜진 규칙 / 상한</div><div class="v">' + on + ' <span class="small muted">/ 8</span></div></div>' +
      '<div class="tile"><div class="k">보내는 양</div><div class="v">' + eps.toLocaleString('en-US') + ' <span class="small muted">EPS</span></div></div>' +
      '<div class="tile' + (worst && worst.st === 'reconnecting' ? ' crit' : '') + '"><div class="k">가장 나쁜 상태</div><div class="v" style="font-size:15px;font-family:var(--font-sans)">' +
      (worst ? '<span class="fst ' + worst.st + '">' + worst.stTxt + '</span>' : '<span class="fst sending">모두 정상</span>') + '</div></div>' +
      '<div class="tile' + (gaps ? ' crit' : '') + '"><div class="k">잃은 구간 (24시간)</div><div class="v">' + gaps + '</div></div>';
  }

  // 분당 전송 막대(10분). null = 아직 오지 않은 시각.
  function strip(bars, labels) {
    var max = Math.max.apply(null, bars.map(function (b) { return b || 0; }).concat([1000]));
    var w = 52;
    var g = bars.map(function (b, i) {
      if (b === null) return '';
      var h = b ? Math.max(2, Math.round(b / max * 48)) : 4; // 0도 보이게 낮은 빨간 막대로
      var fill = b ? 'var(--series-1)' : 'var(--status-critical)';
      return '<rect x="' + (i * w + 4) + '" y="' + (60 - h) + '" width="' + (w - 8) + '" height="' + h + '" fill="' + fill + '"' + (b ? '' : ' opacity="0.7"') + '/>';
    }).join('');
    return '<svg class="strip" viewBox="0 0 520 74" role="img" aria-label="분당 전송 건수"><line class="ax" x1="0" y1="60" x2="520" y2="60"/>' + g +
      labels.map(function (l, i) { return '<text x="' + (l[0] * w + 4) + '" y="72">' + l[1] + '</text>'; }).join('') +
      '<text x="4" y="9">' + max.toLocaleString('en-US') + ' /초</text></svg>';
  }

  var MSG = {
    down: '<b>10.0.5.20:514(TCP)에 연결할 수 없다 — 4분째.</b> 1초 → 2 → 4 … 최대 30초 간격으로 다시 연결하고 있다.<br>' +
      '<span class="sec">수신·저장은 그대로다. 못 보낸 로그는 Journal이 보류 한도(4시간) 안에서 <b>지우지 않고</b> 지킨다. 대상이 돌아오면 끊긴 곳부터 이어 보낸다.</span><br>' +
      '<span class="sec">할 일: SIEM(10.0.5.20)이 켜져 있는지, 514/TCP에서 받는지, 사이 방화벽이 막는지 확인한다.</span>',
    long: '<b>25분째 연결할 수 없다.</b> 보류 한도의 10%를 썼다 — 이대로면 약 3시간 35분 뒤 앞부분부터 잃는다.<br>' +
      '<span class="sec">할 일: SIEM(10.0.5.20) 쪽을 확인한다. 오래 걸리면 이 규칙을 꺼도 보류는 계속된다.</span>',
    catchup: '<b>대상이 돌아왔다(10:25:41).</b> 끊긴 곳(10:00:02)부터 이어 보내는 중 — 평소의 3배 속도 상한 안에서 따라잡는다. 약 6분 남음.<br>' +
      '<span class="sec">TCP는 최소 1회 보장이라 끊기기 직전 몇 건이 겹쳐 갈 수 있다(빠짐은 없다).</span>',
    back: '<b>복귀했다.</b> 10:00:02~10:25:41 사이 로그를 빠짐없이 보냈다(10:31:12 따라잡음). 알람 "전송 대상 끊김"은 해소됐다.',
    gap: '<b>못 보낸 구간이 있다.</b> 5시간 끊겨 보류 한도(4시간)를 넘은 앞부분이 Journal에서 지워졌다. 남은 곳부터 자동으로 이어 보냈다.<br>' +
      '<span class="sec">할 일: 그 구간이 SIEM에 필요하면 검색에서 같은 조건·시간으로 내보낸다.</span>',
  };

  function panel(r, scene) {
    var cls = r.st === 'reconnecting' || r.msg === 'gap' ? 'callout' : 'result ' + (r.st === 'catching_up' ? 'warn' : 'ok');
    var labels = scene === 'down' ? [[0, '09:56'], [4, '10:00'], [8, '10:04']] : scene === 'long' ? [[0, '10:15'], [5, '10:20'], [9, '10:24']]
      : scene === 'catchup' ? [[0, '10:17'], [5, '10:22'], [8, '10:25']] : scene === 'back' ? [[0, '10:22'], [5, '10:27'], [9, '지금']]
      : [[0, '-9분'], [5, '-4분'], [9, '지금']];
    var h = '<div class="panel-head"><div class="stack"><span class="here">전송 규칙 #' + r.no + '</span><a class="x" href="#" data-act="close" title="닫기 (Esc)">✕</a></div>' +
      '<div class="panel-title"><span class="fst ' + r.st + '">' + r.stTxt + '</span><h2>' + r.name + '</h2></div>' +
      '<div class="small sec" style="margin-top:2px"><span class="mono">' + r.proto.toLowerCase() + '://' + r.dest + '</span> · ' + r.scope + ' · ' + r.fmt + ' · 만든 때 ' + r.created + '</div></div>' +
      '<div class="panel-body">';
    if (r.msg && MSG[r.msg]) h += '<div class="' + cls + '" style="margin-top:4px">' + MSG[r.msg] + '</div>';
    if (r.note) h += '<div class="info-line">' + r.note + '</div>';
    h += '<div class="sect"><h3>지금</h3><div class="kv">' +
      '<div><div class="k">전송률</div><div class="v">' + r.eps + ' EPS</div></div><div><div class="k">바이트</div><div class="v">' + r.bps + '</div></div>' +
      '<div><div class="k">지연 p95</div><div class="v">' + r.lat + '</div></div><div><div class="k">적체</div><div class="v">' + r.lag + '</div></div>' +
      '<div><div class="k">실패(24시간)</div><div class="v">' + (r.st === 'reconnecting' ? '38' : r.msg ? '61' : '0') + '</div></div>' +
      '<div><div class="k">마지막 오류</div><div class="v small">' + r.err + '</div></div></div>' +
      '<div style="margin-top:6px" class="small sec">보류 한도 사용률 <span class="hint">— 시간 4시간 · 디스크 spill 한도의 50% 중 먼저 닿는 쪽</span></div>' +
      '<div class="meter wide' + (r.hold >= 80 ? ' crit' : r.hold >= 50 ? ' warn' : '') + '"><span class="bar"><i style="width:' + Math.max(r.hold, r.hold ? 2 : 0) + '%"></i></span>' + r.hold + '%</div></div>';
    h += '<div class="sect"><h3>분당 전송 <span class="r small muted">빨강 = 못 보냄</span></h3>' + strip(r.bars, labels) + '</div>';
    h += '<div class="sect"><h3>잃은 구간</h3>' + (r.gaps.length
      ? '<table class="logs">' + r.gaps.map(function (g) {
        return '<tr><td class="mono" title="' + g[3] + '">' + g[0] + ' ~ ' + g[1] + '</td><td><b>' + g[2] + '</b></td>' +
          '<td><a href="#" data-dead="시안: 검색 화면이 이 시간·범위로 열린다(내보내기는 일반 관리자 이상)">검색에서 열기 ↗</a></td></tr>';
      }).join('') + '</table>'
      : '<div class="small muted">없음 — 보류 한도 안에서는 끊겨도 빠짐이 없다</div>') + '</div>';
    h += '<div class="sect"><h3>설정</h3><dl class="w4"><dt>대상</dt><dd class="mono small">' + r.proto + ' ' + r.dest + (r.proto === 'TLS' ? ' · CA: soc-ca.pem (만료 2028-03)' : '') + '</dd>' +
      '<dt>무엇을</dt><dd>' + r.scope + '</dd><dt>형식</dt><dd>' + r.fmt + '</dd><dt>고급</dt><dd class="small sec">구분 ' + (r.proto === 'TLS' ? '길이 접두' : '줄바꿈') +
      ' · 메시지 상한 ' + (r.proto === 'UDP' ? '8,192' : '65,536') + ' B · 따라잡기 자동(평소 ×3)</dd></dl></div>';
    if (r.alarm) {
      h += '<div class="sect"><h3>관련 알람</h3><table class="logs"><tr class="row" data-act="alarm">' +
        (r.alarm === 'gap' ? '<td><span class="sev critical">심각</span></td><td>전송 구간 유실: ' + r.name + '</td><td class="mono">15:00:12</td><td><span class="st new">발생</span></td>'
          : '<td><span class="sev high">높음</span></td><td>전송 대상 끊김: ' + r.name + '</td><td class="mono">10:01:03~</td><td>' +
          (r.alarm === 'on' ? '<span class="cond on">진행 중</span>' : '<span class="cond off">해소됨 10:31</span>') + '</td>') + '</tr></table></div>';
    }
    h += '<div class="sect"><h3>기록</h3><a href="05-audit.html?cat=전송 규칙" data-nav>이 규칙의 변경·테스트 전송 감사 기록</a></div>';
    h += '<div class="ro-note" data-lack="change" style="margin-top:var(--space-3)">읽기 관리자는 상태만 본다 — 고치기·켜기·끄기·지우기는 일반 관리자 이상</div>';
    h += '</div><div class="panel-foot" data-need="change"><div class="acts">' +
      (r.st === 'reconnecting' ? '<button class="btn sm primary" type="button" data-act="retry">지금 다시 연결</button>' : '') +
      '<button class="btn sm" type="button" data-act="edit">고치기</button><button class="btn sm" type="button" data-act="toggle" data-id="' + r.id + '">' + (r.enabled ? '끄기(일시 정지)' : '켜기') + '</button>' +
      '<span style="flex:1"></span><button class="btn sm danger" type="button" data-act="del">지우기…</button></div></div>';
    return h;
  }

  window.FW = { rules: rules, renderList: renderList, tiles: tiles, panel: panel };
})();
