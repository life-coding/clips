/**
 * 콘솔 메뉴.
 *
 * 단계 2에서는 capability·권한으로 걸러진다 (target-architecture.md §3.2). PoC는 네 화면
 * 고정이고 권한 검사가 없다 — **권한은 서버에서 한다** (docs/coding-rules.md §3.3).
 */
export interface NavItem {
  readonly path: string;
  readonly label: string;
  readonly description: string;
}

export const NAV_ITEMS: readonly NavItem[] = [
  { path: '/monitor', label: '모니터링', description: '파이프라인 지표를 1초 주기로 본다' },
  { path: '/search', label: '로그 검색', description: 'DSL·예제 질의로 로그를 찾는다' },
  { path: '/stats', label: '통계', description: 'Top-N·시계열·다차원 집계' },
  { path: '/ingest', label: '수신·부하', description: '리스너와 부하 생성 제어' },
];

/** 기본 화면. 부하를 걸고 바로 보는 것이 이 콘솔의 핵심 사용 방식이다 (J1 화면 4). */
export const DEFAULT_PATH = '/monitor';

export function isKnownPath(path: string): boolean {
  return NAV_ITEMS.some((item) => item.path === path);
}
