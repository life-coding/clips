/**
 * 좌측 메뉴(LNB, J6). 접으면 아이콘만 남는 레일이 된다.
 *
 * 규칙(모든 섹션에서 같다):
 * - **아이콘은 대메뉴에만 둔다.** 하위 화면은 글자만, 대메뉴 아이콘 아래로 내려오는 가는 세로줄에 매달아 그린다
 *   (사용자 피드백 2026-12-27: 아이콘이 줄마다 있어 메뉴가 잘 안 보였다).
 * - 2단계가 있는 대메뉴는 **펼치고 접을 수 있다.** 글자를 누르면 그 대메뉴의 첫 화면으로 가고(전과 같다), 오른쪽 ⌄ 단추는
 *   이동 없이 펼침만 바꾼다. 기본은 "지금 대메뉴만 펼침"이고, 사람이 ⌄로 바꾼 것은 기억한다.
 * - 2단계가 없는 대메뉴는 항목이 곧 화면 링크다.
 * - 대메뉴 안의 묶음(System › Ingestion, J10)은 누를 수 없는 작은 제목이다. 묶음 안팎의 화면은 **같은 깊이**에 둔다.
 * - 바깥 도구는 새 탭으로 연다.
 *
 * 접힌 레일(≡ 또는 좁은 화면)에서는 대메뉴 아이콘만 보인다. 2단계가 있는 대메뉴에 마우스를 올리거나 포커스를 두면
 * 하위 화면 목록이 오른쪽에 뜬다. 2단계가 없는 대메뉴는 이름 툴팁이 뜬다.
 *
 * 접힘·펼침 상태는 저장해서 다시 열어도 유지한다. `[` 키로도 레일을 접고 편다(입력 중에는 듣지 않는다).
 */
import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { Icon } from '@web/design-system';
import { hasSubmenu, navBlocks, sectionPath, type NavScreen, type NavSection } from './nav.ts';
import { preferenceStorage } from './storage.ts';

export const NAV_COLLAPSED_KEY = 'console.nav.collapsed';
/** 대메뉴마다 사람이 고른 펼침 상태(`{"system": true, "monitor": false}`). 고르지 않은 대메뉴는 "지금 대메뉴만 펼침"을 따른다. */
export const NAV_EXPANDED_KEY = 'console.nav.expanded';

/** 접고 펴는 단축키. 단일 키라서 입력 칸에서는 듣지 않는다. */
const TOGGLE_KEY = '[';

/** shell.css가 레일로 바꾸는 너비와 같아야 한다. */
const NARROW_QUERY = '(max-width: 1100px)';

function isEditable(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  return target.isContentEditable || ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName);
}

export interface NavCollapse {
  readonly collapsed: boolean;
  readonly toggle: () => void;
}

/** 좌측 메뉴 접힘 상태. 저장소를 쓸 수 없으면 펼친 상태로 시작하고 기억하지 않는다. */
export function useNavCollapse(): NavCollapse {
  const [collapsed, setCollapsed] = useState(() => preferenceStorage()?.getItem(NAV_COLLAPSED_KEY) === '1');

  useEffect(() => {
    preferenceStorage()?.setItem(NAV_COLLAPSED_KEY, collapsed ? '1' : '0');
  }, [collapsed]);

  const toggle = useCallback(() => setCollapsed((current) => !current), []);

  useEffect(() => {
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== TOGGLE_KEY || event.ctrlKey || event.metaKey || event.altKey) return;
      if (isEditable(event.target)) return;
      event.preventDefault();
      toggle();
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [toggle]);

  return { collapsed, toggle };
}

type ExpandChoices = Readonly<Record<string, boolean>>;

/** 저장된 값은 사람이 고칠 수 있는 바깥 입력이다. 모양이 다르면 버린다. */
function readExpandChoices(): ExpandChoices {
  try {
    const parsed: unknown = JSON.parse(preferenceStorage()?.getItem(NAV_EXPANDED_KEY) ?? '{}');
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) return {};
    const choices: Record<string, boolean> = {};
    for (const [id, open] of Object.entries(parsed)) {
      if (typeof open === 'boolean') choices[id] = open;
    }
    return choices;
  } catch {
    return {};
  }
}

export interface NavExpansion {
  readonly isOpen: (sectionId: string) => boolean;
  readonly toggle: (sectionId: string) => void;
}

/**
 * 대메뉴의 펼침 상태. 고르지 않은 대메뉴는 지금 대메뉴일 때만 펼친다.
 * 다른 대메뉴로 **들어가면** 그 대메뉴는 펼친다 — 접어 둔 채 들어가면 지금 화면이 메뉴에서 안 보이기 때문이다.
 */
export function useNavExpansion(currentSectionId: string | null): NavExpansion {
  const [choices, setChoices] = useState<ExpandChoices>(readExpandChoices);

  useEffect(() => {
    preferenceStorage()?.setItem(NAV_EXPANDED_KEY, JSON.stringify(choices));
  }, [choices]);

  // 처음 그릴 때는 저장된 선택을 그대로 따른다(접어 둔 채 새로 고치면 접힌 채다). 그 뒤 대메뉴가 **바뀔 때만** 펼친다.
  const previousSectionId = useRef(currentSectionId);
  useEffect(() => {
    if (previousSectionId.current === currentSectionId) return;
    previousSectionId.current = currentSectionId;
    if (currentSectionId === null) return;
    setChoices((current) => {
      if (current[currentSectionId] !== false) return current;
      const { [currentSectionId]: _closed, ...rest } = current;
      return rest;
    });
  }, [currentSectionId]);

  const isOpen = useCallback(
    (sectionId: string) => choices[sectionId] ?? sectionId === currentSectionId,
    [choices, currentSectionId],
  );
  const toggle = useCallback(
    (sectionId: string) =>
      setChoices((current) => ({ ...current, [sectionId]: !(current[sectionId] ?? sectionId === currentSectionId) })),
    [currentSectionId],
  );
  return { isOpen, toggle };
}

/** 좁은 화면이면 shell.css가 메뉴를 레일로 바꾼다. 그때는 ≡로 접은 것과 같이 그려야 한다. */
function useNarrowScreen(): boolean {
  const [narrow, setNarrow] = useState(
    () => typeof globalThis.matchMedia === 'function' && globalThis.matchMedia(NARROW_QUERY).matches,
  );
  useEffect(() => {
    if (typeof globalThis.matchMedia !== 'function') return;
    const media = globalThis.matchMedia(NARROW_QUERY);
    const onChange = (): void => setNarrow(media.matches);
    onChange();
    media.addEventListener('change', onChange);
    return () => media.removeEventListener('change', onChange);
  }, []);
  return narrow;
}

/** 보통 클릭만 해시 라우팅으로 넘긴다. 보조 키(새 탭 열기)는 브라우저에 맡긴다. */
export function routeClick(
  event: { metaKey: boolean; ctrlKey: boolean; shiftKey: boolean; button: number; preventDefault: () => void },
  path: string,
  onNavigate: (path: string) => void,
): void {
  if (event.metaKey || event.ctrlKey || event.shiftKey || event.button !== 0) return;
  event.preventDefault();
  onNavigate(path);
}

export interface SideNavProps {
  /** 좌측 메뉴 요소의 id. ≡ 단추가 `aria-controls`로 가리킨다. */
  readonly id: string;
  readonly sections: readonly NavSection[];
  readonly currentSection: NavSection | null;
  readonly current: string;
  readonly onNavigate: (path: string) => void;
  /** 접혔는가(아이콘 레일). 열고 닫는 단추는 네비게이션 막대에 있다. */
  readonly collapsed: boolean;
  /** 레일 아래쪽에 작게 적는 API 주소. 접히면 숨긴다. */
  readonly target: string;
}

/** 이 대메뉴 앞에 가는 구분선을 둔다: 일하는 메뉴(보기·찾기·지켜보기)와 설정(System)을 나눈다. */
const DIVIDER_BEFORE = new Set(['system']);

/**
 * 레일에서 띄운 하위 목록: 어느 대메뉴인지와 자리. 자리가 더 넓은 쪽으로 편다 — 아래가 넓으면 아이콘 위쪽에 맞춰 아래로,
 * 위가 넓으면 아이콘 아래쪽에 맞춰 위로. 그래도 넘치는 긴 목록은 `maxHeight` 안에서 스크롤한다(화면 밖으로 나가지 않는다).
 */
interface Flyout {
  readonly sectionId: string;
  readonly anchor:
    | { readonly top: number; readonly maxHeight: number }
    | { readonly bottom: number; readonly maxHeight: number };
}

/** 뜬 목록과 화면 가장자리 사이에 남기는 여백(px). */
const FLYOUT_EDGE = 8;

/** 대메뉴 줄의 자리(`top`·`bottom`, 화면 기준)와 화면 높이로 뜬 목록의 자리를 정한다. */
export function flyoutAnchor(row: { readonly top: number; readonly bottom: number }, viewportHeight: number): Flyout['anchor'] {
  const below = viewportHeight - row.top;
  const above = row.bottom;
  if (below >= above) {
    const top = Math.max(FLYOUT_EDGE, row.top);
    return { top, maxHeight: Math.max(0, viewportHeight - top - FLYOUT_EDGE) };
  }
  const bottom = Math.max(FLYOUT_EDGE, viewportHeight - row.bottom);
  return { bottom, maxHeight: Math.max(0, viewportHeight - bottom - FLYOUT_EDGE) };
}

export function SideNav({ id, sections, currentSection, current, onNavigate, collapsed, target }: SideNavProps) {
  const expansion = useNavExpansion(currentSection?.id ?? null);
  const narrow = useNarrowScreen();
  const rail = collapsed || narrow;
  const [flyout, setFlyout] = useState<Flyout | null>(null);
  const subId = useId();

  // 레일이 아니면 뜬 목록은 뜻이 없다. 화면을 옮기면 닫는다(목록에서 고른 뒤 그대로 떠 있지 않게).
  useEffect(() => setFlyout(null), [rail, current]);

  return (
    <aside className={collapsed ? 'shell__side shell__side--rail' : 'shell__side'} id={id}>
      <nav aria-label="화면 메뉴" className="shell__lnb">
        <ul className="shell__lnblist">
          {sections.map((section) => {
            const path = sectionPath(section);
            if (path === null) return null;
            const active = section.id === currentSection?.id;
            const submenu = hasSubmenu(section);
            const open = submenu && !rail && expansion.isOpen(section.id);
            const floating = submenu && rail && flyout?.sectionId === section.id;
            const listId = `${subId}-${section.id}`;
            const classes = [DIVIDER_BEFORE.has(section.id) ? 'shell__lnbdivided' : '', floating ? 'shell__lnbfloating' : '']
              .filter((name) => name !== '')
              .join(' ');
            const openFlyout =
              submenu && rail
                ? (event: { currentTarget: HTMLElement }): void =>
                    setFlyout({
                      sectionId: section.id,
                      anchor: flyoutAnchor(event.currentTarget.getBoundingClientRect(), globalThis.innerHeight),
                    })
                : undefined;
            return (
              <li
                key={section.id}
                className={classes === '' ? undefined : classes}
                onMouseEnter={openFlyout}
                onFocus={openFlyout}
                onMouseLeave={submenu && rail ? () => setFlyout(null) : undefined}
                onBlur={
                  submenu && rail
                    ? (event) => {
                        if (!event.currentTarget.contains(event.relatedTarget)) setFlyout(null);
                      }
                    : undefined
                }
              >
                <div className="shell__lnbrow">
                  <a
                    href={`#${path}`}
                    className={[
                      'shell__lnbitem',
                      active ? 'shell__lnbitem--active' : '',
                      submenu ? 'shell__lnbitem--parent' : '',
                    ]
                      .filter((name) => name !== '')
                      .join(' ')}
                    data-label={section.label}
                    // 2단계가 없는 섹션은 이 링크가 곧 화면이다. 2단계가 있으면 화면은 아래 하위 항목이 알린다.
                    aria-current={!submenu && path === current ? 'page' : undefined}
                    onClick={(event) => routeClick(event, path, onNavigate)}
                  >
                    <Icon name={section.icon} />
                    <span className="shell__lnbtext">{section.label}</span>
                  </a>
                  {submenu && !rail && (
                    <button
                      type="button"
                      className="shell__lnbtoggle"
                      aria-expanded={open}
                      aria-controls={listId}
                      aria-label={`${section.label} 하위 메뉴 ${open ? '접기' : '펼치기'}`}
                      onClick={() => expansion.toggle(section.id)}
                    >
                      <Icon name={open ? 'chevron-up' : 'chevron-down'} size="sm" />
                    </button>
                  )}
                </div>
                {(open || floating) && (
                  <div
                    className={floating ? 'shell__lnbflyout' : undefined}
                    style={floating ? flyout.anchor : undefined}
                  >
                    {floating && (
                      <span className="shell__lnbflyouttitle" aria-hidden="true">
                        {section.label}
                      </span>
                    )}
                    <ul className="shell__lnbsub" id={listId} aria-label={`${section.label} 화면`}>
                      {navBlocks(section).map((block, index, blocks) =>
                        block.kind === 'screen' ? (
                          <li
                            key={block.screen.path}
                            // 묶음 바로 뒤의 묶음 밖 화면은 조금 띄운다. 같은 깊이라 붙이면 앞 묶음에 속한 것처럼 읽힌다.
                            className={blocks[index - 1]?.kind === 'group' ? 'shell__lnbaftergroup' : undefined}
                          >
                            <ScreenLink screen={block.screen} current={current} onNavigate={onNavigate} />
                          </li>
                        ) : (
                          <li key={`group:${block.label}`} className="shell__lnbgroup">
                            <span className="shell__lnbgrouplabel" aria-hidden="true">
                              {block.label}
                            </span>
                            <ul className="shell__lnbsub shell__lnbsub--group" aria-label={block.label}>
                              {block.screens.map((screen) => (
                                <li key={screen.path}>
                                  <ScreenLink screen={screen} current={current} onNavigate={onNavigate} />
                                </li>
                              ))}
                            </ul>
                          </li>
                        ),
                      )}
                    </ul>
                  </div>
                )}
              </li>
            );
          })}
        </ul>
      </nav>
      <div className="shell__sidefoot">
        <span className="shell__target" title="api-client/config.ts의 VITE_API_BASE_URL">
          API: {target}
        </span>
      </div>
    </aside>
  );
}

/** 좌측 메뉴의 화면 링크 하나(글자만). 바깥 도구(`externalUrl`)는 해시 라우팅을 거치지 않고 새 탭으로 연다. */
function ScreenLink({
  screen,
  current,
  onNavigate,
}: {
  readonly screen: NavScreen;
  readonly current: string;
  readonly onNavigate: (path: string) => void;
}) {
  if (screen.externalUrl !== undefined) {
    // noopener: 열린 도구 창이 콘솔 창(window.opener)을 건드리지 못하게. noreferrer: 콘솔 주소·상태를 넘기지 않게.
    return (
      <a
        href={screen.externalUrl}
        target="_blank"
        rel="noopener noreferrer"
        className="shell__lnbitem shell__lnbitem--sub"
        data-label={`${screen.label} (새 탭)`}
      >
        <span className="shell__lnbtext">
          {screen.label}
          <span className="ds-sr-only"> (새 탭)</span>
        </span>
        <Icon name="external-link" size="sm" className="shell__lnbexternal" />
      </a>
    );
  }
  const dimmed = screen.dimmed === true;
  return (
    <a
      href={`#${screen.path}`}
      className={dimmed ? 'shell__lnbitem shell__lnbitem--sub shell__lnbitem--dimmed' : 'shell__lnbitem shell__lnbitem--sub'}
      data-label={screen.note === undefined ? screen.label : `${screen.label} — ${screen.note}`}
      title={screen.note}
      aria-current={screen.path === current ? 'page' : undefined}
      onClick={(event) => routeClick(event, screen.path, onNavigate)}
    >
      <span className="shell__lnbtext">
        {screen.label}
        {screen.note !== undefined && <span className="ds-sr-only"> ({screen.note})</span>}
      </span>
      {screen.badge !== undefined && screen.badge > 0 && (
        <span className="shell__lnbbadge" aria-label={`${screen.badge}건`}>
          {screen.badge > 99 ? '99+' : screen.badge}
        </span>
      )}
    </a>
  );
}
