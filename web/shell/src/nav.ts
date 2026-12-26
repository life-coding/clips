/**
 * 콘솔 메뉴 트리 (J6 2단계 → J10 대메뉴 6개).
 *
 * - 1단계(대메뉴)는 상단 전역 바(GNB)에, 지금 대메뉴의 화면은 좌측 메뉴(LNB)에 보인다.
 * - 대메뉴 안의 **묶음**(System › Ingestion 등)은 좌측 메뉴의 작은 제목으로만 그린다. 누를 수 없고 경로도 없다 —
 *   메뉴 단계는 J6대로 둘이다(docs/plan/tasks/J10.md "메뉴 트리와 경로", docs/ui/navigation.md §1).
 * - 화면이 아직 없는 항목은 `enabled: false`로 자리만 둔다. 숨겨지고, 그 경로로 와도 기본 화면으로 돌린다.
 * - 바깥 도구(loggen 화면)는 `externalUrl`을 가진 항목이다. 해시 경로가 아니라 새 탭으로 열린다.
 *
 * 메뉴 글자: **대메뉴는 영문, 하위 화면과 묶음 제목은 한국어**다(사용자 결정 2026-12-27 — 영문·한글이 섞여 있던 것을 하나로.
 * 2026-12-06의 "메뉴 글자는 영문"을 대메뉴에만 남긴다). 화면 안 글자는 한국어다.
 *
 * 단계 2에서는 capability·권한으로 걸러진다 (target-architecture.md §3.2). PoC는 권한 검사가 없다 —
 * **권한은 서버에서 한다** (docs/coding-rules.md §3.3).
 */
import type { IconName } from '@web/design-system';

export interface NavScreen {
  /**
   * 해시 경로(`/monitor/system` 등). 바깥 항목(`externalUrl`)이면 메뉴 안에서 항목을 구분하는 키로만 쓰고 라우팅하지 않는다.
   */
  readonly path: string;
  readonly label: string;
  readonly icon: IconName;
  /** `false`면 화면이 아직 없다. 메뉴에서 숨기고 경로로도 열지 않는다. 기본 `true`. */
  readonly enabled?: boolean;
  /** 대메뉴 안의 묶음 이름(`Ingestion`). 같은 묶음의 화면은 이어서 둔다. 없으면 묶음 밖이다. */
  readonly group?: string;
  /** 바깥 주소(`http(s)`). 있으면 새 탭으로 연다. 이 항목은 화면이 아니라서 경로 판별·기본 화면에서 빠진다. */
  readonly externalUrl?: string;
  /**
   * 흐리게 보인다(J14, SC-D4: 그 장비 유형의 등록 장비가 없는 콘텐츠 화면). 숨기지 않고 열 수 있다 — 열면 "장비 등록" 안내가 나온다.
   * `note`가 그 이유를 말한다(툴팁·접근성 설명).
   */
  readonly dimmed?: boolean;
  readonly note?: string;
  /** 메뉴 글자 옆 건수 배지(예: 알람의 열린 알람 수, 시안 core-flow ①). 0이나 없으면 그리지 않는다. */
  readonly badge?: number;
}

export interface NavSection {
  readonly id: string;
  readonly label: string;
  readonly icon: IconName;
  /**
   * 대메뉴의 화면들. 2단계가 없는 대메뉴는 화면 하나만 둔다 — 그러면 대메뉴 링크가 곧 그 화면이다.
   * 첫 번째로 보이는 (바깥이 아닌) 화면이 대메뉴의 기본 화면이다.
   */
  readonly screens: readonly NavScreen[];
}

/** 경로. 화면 코드·테스트·드릴다운 링크가 문자열을 흩어 쓰지 않게 한 곳에 둔다. */
export const PATHS = {
  dashboard: '/dashboard',
  search: '/search',
  stats: '/analysis/stats',
  /** Analysis › 조사(개체 중심, SC2-D18) — `?entity=<종류>&v=<값>`. */
  investigate: '/analysis/investigate',
  /** Monitor › 보안 관제(화면 하나 + 탭, SC2-D15) — `?tab=<보기>`. */
  monitorSecurity: '/monitor/security',
  /** Monitor › 알람(J31, CF-D1) — 전역 종도 여기로 온다. `?alert=<id>`면 그 알람의 옆 패널을 연다. */
  monitorAlerts: '/monitor/alerts',
  monitorDevices: '/monitor/devices',
  monitorSystem: '/monitor/system',
  report: '/report',
  /** Report › 예약(J40) — `?schedule=<id>` 그 예약의 옆 패널, `?new=1&template=<보드>&preset=<프리셋>` 새 예약. */
  reportSchedules: '/report/schedules',
  /** Report › 이력(J40) — `?run=<id>`면 그 실행의 옆 패널. 보고서 메일의 콘솔 링크가 이 주소다(RP-R5). */
  reportHistory: '/report/history',
  listeners: '/system/ingestion/listeners',
  logTypes: '/system/ingestion/log-types',
  ingestionStatus: '/system/ingestion/status',
  devices: '/system/devices',
  /** System › 로그 전송(J34) — 전송 규칙 목록. `?new=1`이면 새 전송 패널, `?peek=rule:<id>`면 그 규칙의 옆 패널. */
  forwarding: '/system/forwarding',
  /**
   * System › Alerting(J41) — 알람 룰·통지 채널·유지보수 창. 설정이라 System에 둔다(alerting.md §4.10 "System > 알람 룰·알림").
   * 룰 `?rule=<id>` 그 룰의 옆 패널·`?new=1` 새 룰, 채널 `?channel=<id>`·`?new=email|webhook`, 유지보수 `?window=<id>`·`?new=1`.
   */
  alertRules: '/system/alerting/rules',
  alertChannels: '/system/alerting/channels',
  alertMaintenance: '/system/alerting/maintenance',
  /** System › Access(J34, AF-D1). Users·보안 정책은 최상위 관리자만 메뉴에 있다. */
  accessUsers: '/system/access/users',
  accessSecurity: '/system/access/security',
  accessAudit: '/system/access/audit',
  /** System › 설정 백업(OP2) — 설정 백업 목록·만들기·올리기·받기·복원. 최상위 관리자만 메뉴에 있다(system.yaml §6). `?backup=<id>`면 그 백업의 옆 패널. */
  systemBackup: '/system/backup',
} as const;

/**
 * 콘텐츠 화면(J14, spec/content/README.md §4.4 "경로 모양은 J14가 J10 라우팅에 맞춰 정한다")의 경로: `#/board/<화면 id>`.
 * 메뉴 구역과 상관없이 한 모양이다 — 드릴다운 전용 화면(메뉴 없음)도 같은 경로로 열리고, 화면 상태는 `?` 뒤(`range`·`device`·`p.*`)다.
 * 화면 목록은 서버에서 늦게 오므로, 목록이 오기 전에도 이 모양의 경로는 아는 경로로 본다(새로고침해도 기본 화면으로 튀지 않게).
 */
const CONTENT_BOARD_PREFIX = '/board/';
/** content.yaml `ContentId`. */
const CONTENT_ID = /^[a-z][a-z0-9_]{0,31}(\.[a-z][a-z0-9_]{0,47}){1,3}$/;

export function contentBoardPath(boardId: string): string {
  return `${CONTENT_BOARD_PREFIX}${boardId}`;
}

/** 콘텐츠 화면 경로면 화면 id, 아니면 `null`. id 규칙에 맞지 않으면 `null`(주소는 외부 입력이다). */
export function contentBoardId(path: string): string | null {
  if (!path.startsWith(CONTENT_BOARD_PREFIX)) return null;
  const id = path.slice(CONTENT_BOARD_PREFIX.length);
  return id.length <= 128 && CONTENT_ID.test(id) ? id : null;
}

/** System의 묶음 제목. 화면 코드·테스트가 글자를 흩어 쓰지 않게 한 곳에 둔다. */
export const GROUP_PIPELINE = '수신·전송';
export const GROUP_ALERTING = '알람';
export const GROUP_ACCESS = '계정·감사';
export const GROUP_OPERATIONS = '운영';

/** 메뉴를 만들 때 바깥에서 받는 값. 빌드 설정에 따라 달라지는 항목만 둔다. */
export interface NavOptions {
  /**
   * loggen 화면 주소(B3 `loggen serve`). `null`이면 System › Tools를 그리지 않는다.
   * 보일지·주소는 앱이 정한다(개발 빌드 또는 설정에 주소가 있을 때, J10 결정 2b).
   */
  readonly loggenUrl: string | null;
  /**
   * 계정 관리(Users·보안 정책)와 설정 백업(Backup, OP2)을 메뉴에 둘까(J34). 최상위 관리자(권한 `account`)만 `true`다 — 다른 계정은 메뉴에 처음부터 없고,
   * 주소로 열면 화면이 "권한 없음"을 그린다(access-forwarding.md §1.2). 숨김은 편의이고 막는 것은 server다. 기본 `true`.
   */
  readonly accountAdmin?: boolean;
}

/** 대메뉴 트리. 순서가 곧 메뉴 순서다(docs/ui/navigation.md §1). */
export function buildNavSections({ loggenUrl, accountAdmin = true }: NavOptions): readonly NavSection[] {
  const tools: readonly NavScreen[] =
    loggenUrl === null
      ? []
      : [{ path: '/system/tools/log-generator', label: '로그 생성기', icon: 'wrench', group: GROUP_OPERATIONS, externalUrl: loggenUrl }];
  return [
    {
      id: 'dashboard',
      label: 'Dashboard',
      icon: 'layout-dashboard',
      screens: [{ path: PATHS.dashboard, label: 'Overview', icon: 'layout-dashboard' }],
    },
    {
      id: 'search',
      label: 'Search',
      icon: 'search',
      screens: [{ path: PATHS.search, label: 'Logs', icon: 'search' }],
    },
    {
      id: 'analysis',
      label: 'Analysis',
      icon: 'chart-column',
      // 조사는 장비 유형이 아니라 조사 대상(IP·존·공격명·공격·장비) 중심이다(SC2-D18). 콘텐츠 화면(DDoS 공격 이력 등)이 그 사이에 섞인다.
      screens: [
        { path: PATHS.investigate, label: '조사', icon: 'eye' },
        { path: PATHS.stats, label: '통계', icon: 'chart-column' },
      ],
    },
    {
      id: 'monitor',
      label: 'Monitor',
      icon: 'activity',
      // Monitor는 계속 지켜보는 화면이다(보안 장비·어플라이언스). 설정은 System에 있다(J10 결정).
      // 보안 관제 = 장비 유형별 하위 메뉴(Firewall·IPS·DDoS)를 대신하는 화면 하나 + 탭(SC2-D15, navigation.md §1).
      screens: [
        { path: PATHS.monitorSecurity, label: '보안 관제', icon: 'activity' },
        // 알람 목록·처리(J31, core-flow CF-D1). 관제 요원이 띄워 두는 Monitor 묶음에 있다.
        { path: PATHS.monitorAlerts, label: '알람', icon: 'bell' },
        // 설정 쪽 "장비"(System › 수신·전송)와 이름이 겹치지 않게 "상태"를 붙인다 — 여기는 지켜보는 화면이다.
        { path: PATHS.monitorDevices, label: '장비 상태', icon: 'shield' },
        { path: PATHS.monitorSystem, label: '시스템 상태', icon: 'heart-pulse' },
      ],
    },
    {
      id: 'report',
      label: 'Report',
      icon: 'file-text',
      // 보고서 보기 + 받기(머리), 예약, 이력(J40, report.md §4.9).
      screens: [
        { path: PATHS.report, label: '보고서', icon: 'file-text' },
        { path: PATHS.reportSchedules, label: '예약', icon: 'calendar' },
        { path: PATHS.reportHistory, label: '이력', icon: 'clock' },
      ],
    },
    {
      id: 'system',
      label: 'System',
      icon: 'settings',
      screens: [
        // 묶음 밖 화면을 두지 않는다 — 묶음마다 소제목 아래 한 덩어리로 보이게(사용자 피드백 2026-12-27).
        // 수신·전송: 로그가 들어와서 나가기까지의 설정. 순서는 처음 붙일 때의 순서다(장비 → 리스너 → 로그 유형 → 확인 → 전송).
        { path: PATHS.devices, label: '장비', icon: 'hard-drive', group: GROUP_PIPELINE },
        { path: PATHS.listeners, label: '리스너', icon: 'radio', group: GROUP_PIPELINE },
        { path: PATHS.logTypes, label: '로그 유형', icon: 'list-plus', group: GROUP_PIPELINE },
        { path: PATHS.ingestionStatus, label: '수신 상태', icon: 'gauge', group: GROUP_PIPELINE },
        // 로그 전송(J34, access-forwarding.md §4).
        { path: PATHS.forwarding, label: '로그 전송', icon: 'send', group: GROUP_PIPELINE },
        // 알람 설정(J41). 알람을 지켜보는 화면(Monitor › 알람)과 나눈다 — Monitor는 지켜보기, System은 설정(navigation.md §1).
        { path: PATHS.alertRules, label: '알람 룰', icon: 'bell', group: GROUP_ALERTING },
        { path: PATHS.alertChannels, label: '알림 채널', icon: 'send', group: GROUP_ALERTING },
        { path: PATHS.alertMaintenance, label: '유지보수', icon: 'wrench', group: GROUP_ALERTING },
        // 계정·감사(J34, AF-D1). 사용자·보안 정책은 최상위 관리자만 메뉴에 있다.
        { path: PATHS.accessUsers, label: '사용자', icon: 'user', group: GROUP_ACCESS, enabled: accountAdmin },
        { path: PATHS.accessSecurity, label: '보안 정책', icon: 'shield', group: GROUP_ACCESS, enabled: accountAdmin },
        { path: PATHS.accessAudit, label: '감사 기록', icon: 'file-text', group: GROUP_ACCESS },
        // 설정 백업·복원(OP2, operations.md S3). 모든 계정 해시·비밀 값이 든 파일이라 최상위 관리자만(system.yaml §6).
        { path: PATHS.systemBackup, label: '설정 백업', icon: 'database', group: GROUP_OPERATIONS, enabled: accountAdmin },
        ...tools,
      ],
    },
  ];
}

/** 바깥 도구가 없는 기본 메뉴. 경로 판별(`useHashRoute`)은 바깥 항목과 상관없어 이것으로 충분하다. */
export const NAV_SECTIONS: readonly NavSection[] = buildNavSections({ loggenUrl: null });

/**
 * 기본 화면. 첫 대메뉴다. 옛 기본(`/monitor`)은 모니터링이 부하 시험 화면이던 때의 선택이었다(J10 결정).
 */
export const DEFAULT_PATH: string = PATHS.dashboard;

/**
 * 옛 경로 → 새 경로 (J10). 북마크·공유 링크가 깨지지 않게 돌린다. 단계 2에서 옛 경로를 쓰는 곳이 없어지면 지운다.
 * `/monitor`(옛 모니터링)의 핵심은 파이프라인이라 그것이 모인 수신 상태로 보낸다. `/system/health`는 J10 PR 중에
 * 잠깐 있던 경로다(Monitor › 시스템 상태으로 옮겼다).
 */
export const LEGACY_REDIRECTS: Readonly<Record<string, string>> = {
  '/monitor': PATHS.ingestionStatus,
  '/system/health': PATHS.monitorSystem,
  '/stats': PATHS.stats,
  '/ingest': PATHS.listeners,
  '/ingest/onboarding': PATHS.logTypes,
};

/** 하나로 합친 보고서 화면(A25 `report.summary`). */
const REPORT_BOARD = 'report.summary';

/** 옛 보고서 화면(A22) → 그 화면이 보던 달력 프리셋(콘솔 content/report.ts `ReportPreset`). */
const LEGACY_REPORT_PRESETS: Readonly<Record<string, string>> = {
  'report.daily': 'yesterday',
  'report.weekly': 'last_week',
  'report.monthly': 'last_month',
};

/**
 * 옛 콘텐츠 화면 주소(J14 `#/board/<id>`) → 새 정보 구조(J16, navigation.md §2 옛 경로).
 *
 * - `monitor.<x>`(장비 유형별 Monitor 화면) → `#/monitor/security?tab=<x>`. 주소에 `view=`가 있으면(보기 있는 화면을 가리킨 드릴다운) 그 값이 탭이다.
 *   보안 관제 화면이 그 탭을 모르면 기본 탭(통합)을 연다(README §4.4) — 그래서 유형 이름 목록을 코드에 두지 않는다.
 * - `dashboard.overview` → `#/dashboard`(`view=`는 그대로).
 * - `report.daily`·`report.weekly`·`report.monthly`(A22) → `#/board/report.summary`(A25에서 한 화면으로 합쳤다). 주소에 기간(`from`·`to`·`range`)이
 *   있으면 그대로 두고, 없으면 `preset=yesterday|last_week|last_month`를 붙여 그 화면이 원래 보던 달력 기간으로 연다(J38).
 * - 개체 전체 화면(v1 `analysis.target`)은 개체 사전을 알아야 해서 여기서 하지 않는다 — 앱이 사전을 읽은 뒤 바꾼다.
 *
 * `query`는 `?` 뒤(앞의 `?` 없이). 옛 주소가 아니면 `null`.
 */
export function legacyBoardRedirect(boardId: string, query: string): string | null {
  const search = new URLSearchParams(query);
  const reportPreset = Object.hasOwn(LEGACY_REPORT_PRESETS, boardId) ? LEGACY_REPORT_PRESETS[boardId] : undefined;
  if (reportPreset !== undefined) {
    const dated = search.has('from') || search.has('to') || search.has('range');
    search.delete('preset');
    if (!dated) search.set('preset', reportPreset);
    return `${contentBoardPath(REPORT_BOARD)}?${search.toString()}`;
  }
  if (boardId === 'dashboard.overview') {
    const rest = search.toString();
    return `${PATHS.dashboard}${rest.length > 0 ? `?${rest}` : ''}`;
  }
  const match = /^monitor\.([a-z][a-z0-9_]{0,31})$/.exec(boardId);
  if (match === null) return null;
  const tab = search.get('view') ?? match[1] ?? '';
  search.delete('view');
  search.delete('tab');
  const rest = search.toString();
  return `${PATHS.monitorSecurity}?tab=${encodeURIComponent(tab)}${rest.length > 0 ? `&${rest}` : ''}`;
}

/** 옛 경로면 새 경로, 아니면 `null`. 객체 원형의 키(`/constructor` 같은 것)에 속지 않게 자기 키만 본다. */
export function legacyRedirect(path: string): string | null {
  return Object.hasOwn(LEGACY_REDIRECTS, path) ? (LEGACY_REDIRECTS[path] ?? null) : null;
}

/** 메뉴에 보일 항목. 화면이 없는 자리(`enabled: false`)를 뺀다. 바깥 항목은 남는다. */
export function visibleScreens(section: NavSection): readonly NavScreen[] {
  return section.screens.filter((screen) => screen.enabled !== false);
}

/** 해시 경로로 열리는 화면인가(바깥 항목이 아닌가). */
export function isRoutable(screen: NavScreen): boolean {
  return screen.externalUrl === undefined;
}

/** 항목이 둘 이상 보이는 대메뉴만 2단계가 있다. 하나뿐이면 대메뉴가 곧 화면이다. */
export function hasSubmenu(section: NavSection): boolean {
  return visibleScreens(section).length > 1;
}

/** 대메뉴를 누르면 갈 경로(첫 번째로 보이는 화면). 보이는 화면이 없으면 `null`. */
export function sectionPath(section: NavSection): string | null {
  return visibleScreens(section).find(isRoutable)?.path ?? null;
}

/** 좌측 메뉴에 그릴 덩어리: 묶음 밖 화면 하나, 또는 같은 묶음으로 이어진 화면들. */
export type NavBlock =
  | { readonly kind: 'screen'; readonly screen: NavScreen }
  | { readonly kind: 'group'; readonly label: string; readonly screens: readonly NavScreen[] };

/** 보이는 항목을 순서대로 덩어리로 묶는다. 같은 묶음 이름이라도 사이에 다른 항목이 끼면 따로 묶는다(순서를 지킨다). */
export function navBlocks(section: NavSection): readonly NavBlock[] {
  const blocks: NavBlock[] = [];
  for (const screen of visibleScreens(section)) {
    const last = blocks.at(-1);
    if (screen.group === undefined) {
      blocks.push({ kind: 'screen', screen });
    } else if (last?.kind === 'group' && last.label === screen.group) {
      blocks[blocks.length - 1] = { ...last, screens: [...last.screens, screen] };
    } else {
      blocks.push({ kind: 'group', label: screen.group, screens: [screen] });
    }
  }
  return blocks;
}

export interface NavLocation {
  readonly section: NavSection;
  readonly screen: NavScreen;
}

/** 경로가 가리키는 대메뉴와 화면. 모르는 경로, 숨긴 화면, 바깥 항목이면 `null`. */
export function locate(path: string, sections: readonly NavSection[] = NAV_SECTIONS): NavLocation | null {
  for (const section of sections) {
    const screen = visibleScreens(section).find((candidate) => isRoutable(candidate) && candidate.path === path);
    if (screen !== undefined) return { section, screen };
  }
  return null;
}

export function isKnownPath(path: string, sections: readonly NavSection[] = NAV_SECTIONS): boolean {
  return locate(path, sections) !== null || contentBoardId(path) !== null;
}

/**
 * 페이지 머리말의 앞 경로(`System / Ingestion`). 화면 이름은 제목이라 넣지 않는다.
 * 대메뉴 이름과 화면 이름이 같으면 겹쳐 적지 않는다.
 */
export function crumbs(location: NavLocation): readonly string[] {
  const parts: string[] = [];
  if (location.section.label !== location.screen.label) parts.push(location.section.label);
  if (location.screen.group !== undefined) parts.push(location.screen.group);
  return parts;
}
