/**
 * 검색 링크 가로채기(J8 검색 탭). App이 문서 click(캡처)에서 부른다.
 */
import { hashQuery } from './state.ts';
import { MAX_TABS, addBackgroundTab } from './tabs.ts';

/**
 * 다른 화면의 검색 드릴다운 링크(`#/search?s=...`)를 Ctrl/Cmd+누르면 화면을 옮기지 않고 **검색 탭을 뒤에** 연다(J8 탭).
 * 보통 누르기는 그대로 검색 화면으로 가고, 검색 화면이 그 링크를 새 탭으로 연다. 검색 화면 안에서는 가로채지 않는다.
 *
 * @returns 알림 글. 가로채지 않았으면 `null`.
 */
export function interceptSearchLink(event: MouseEvent, currentPath: string): string | null {
  if (!(event.ctrlKey || event.metaKey) || event.button !== 0 || currentPath === '/search') return null;
  const anchor = event.target instanceof Element ? event.target.closest('a[href]') : null;
  const href = anchor?.getAttribute('href') ?? '';
  if (!href.startsWith('#/search?')) return null;
  event.preventDefault();
  const result = addBackgroundTab(hashQuery(href));
  if (result === 'full') return `검색 탭은 ${MAX_TABS}개까지다. 검색 화면에서 안 쓰는 탭을 닫는다.`;
  if (result === 'invalid') return '링크의 검색 상태를 읽지 못했다.';
  return '검색 탭을 뒤에 열었다. 로그 검색에서 본다.';
}
