/**
 * 전역 바의 알림 벨(J6). 배지에 건수를, 누르면 목록을 드롭다운으로 보인다.
 *
 * shell은 알림이 어디서 오는지 모른다. 앱이 `items`를 넘긴다(PoC 콘솔은 모니터링의 이상 신호를 넘긴다 —
 * 새 API를 만들지 않는다). 목록 순서도 앱이 정한다(이상한 것이 위로, J4).
 *
 * 접근성: 버튼 이름에 건수를 넣는다(배지 숫자는 장식). 드롭다운은 메뉴가 아니라 펼침 영역(disclosure)이다 —
 * 안의 항목이 동작이 아니라 읽을거리라서. Esc로 닫고 포커스를 벨로 돌린다. 바깥을 누르면 닫는다.
 * 부작용: 열린 동안만 문서의 mousedown을 구독한다.
 */
import { useEffect, useId, useRef, useState } from 'react';
import { Icon } from '@web/design-system';

export type NoticeTone = 'critical' | 'serious' | 'warning';

export interface Notice {
  readonly key: string;
  readonly tone: NoticeTone;
  readonly title: string;
  readonly detail?: string;
}

export interface NotificationBellProps {
  readonly items: readonly Notice[];
  /** 아직 판단할 데이터가 없다(첫 스냅샷 전). 0건과 구분한다 — "모른다"는 "정상"이 아니다. */
  readonly pending?: boolean;
  /** 목록 아래 "모두 보기" 링크. 같은 앱 안의 해시(`#`로 시작)만 받는다. */
  readonly moreHref?: string;
  readonly moreLabel?: string;
  /** 목록 머리의 출처 설명(예: "모니터링 이상 신호"). */
  readonly source?: string;
}

const TONE_LABELS: Record<NoticeTone, string> = {
  critical: '장애',
  serious: '심각',
  warning: '주의',
};

/** 배지에 쓰는 숫자. 세 자리 이상은 줄인다 — 벨 폭이 바뀌어 전역 바가 흔들리지 않게. */
const BADGE_MAX = 99;

function worstTone(items: readonly Notice[]): NoticeTone | null {
  if (items.some((item) => item.tone === 'critical')) return 'critical';
  if (items.some((item) => item.tone === 'serious')) return 'serious';
  return items.length > 0 ? 'warning' : null;
}

export function NotificationBell({ items, pending = false, moreHref, moreLabel, source }: NotificationBellProps) {
  const [open, setOpen] = useState(false);
  const panelId = useId();
  const root = useRef<HTMLDivElement | null>(null);
  const button = useRef<HTMLButtonElement | null>(null);
  const count = pending ? 0 : items.length;
  const tone = pending ? null : worstTone(items);
  const link = moreHref !== undefined && moreHref.startsWith('#') ? moreHref : undefined;

  useEffect(() => {
    if (!open) return undefined;
    const onPointer = (event: MouseEvent): void => {
      if (root.current !== null && event.target instanceof Node && !root.current.contains(event.target)) {
        setOpen(false);
      }
    };
    document.addEventListener('mousedown', onPointer);
    return () => document.removeEventListener('mousedown', onPointer);
  }, [open]);

  const name = pending ? '알림: 확인 중' : count === 0 ? '알림 없음' : `알림 ${count}건`;

  return (
    <div
      className="shell__bell"
      ref={root}
      onKeyDown={(event) => {
        if (event.key === 'Escape' && open) {
          event.stopPropagation();
          setOpen(false);
          button.current?.focus();
        }
      }}
    >
      <button
        ref={button}
        type="button"
        className="shell__iconbutton"
        aria-label={name}
        aria-expanded={open}
        aria-controls={panelId}
        title={name}
        onClick={() => setOpen((current) => !current)}
      >
        <Icon name="bell" />
        {count > 0 && tone !== null && (
          <span className={`shell__bellcount shell__bellcount--${tone}`} aria-hidden="true">
            {count > BADGE_MAX ? `${BADGE_MAX}+` : count}
          </span>
        )}
      </button>
      <div id={panelId} className="shell__bellpanel" role="region" aria-label="알림 목록" hidden={!open}>
        <div className="shell__bellhead">
          <span>{source ?? '알림'}</span>
          <span className="shell__bellmeta">{pending ? '확인 중' : `${count}건`}</span>
        </div>
        {pending ? (
          <p className="shell__bellempty">아직 지표를 받지 못했다.</p>
        ) : items.length === 0 ? (
          <p className="shell__bellempty">이상 신호가 없다.</p>
        ) : (
          <ul className="shell__belllist">
            {items.map((item) => (
              <li key={item.key} className="shell__bellitem">
                <span className={`ds-badge ds-badge--${item.tone}`}>
                  <span className="ds-badge__dot" aria-hidden="true" />
                  {TONE_LABELS[item.tone]}
                </span>
                <span className="shell__belltext">
                  <span className="shell__belltitle">{item.title}</span>
                  {item.detail !== undefined && <span className="shell__belldetail">{item.detail}</span>}
                </span>
              </li>
            ))}
          </ul>
        )}
        {link !== undefined && (
          <a className="shell__bellmore" href={link} onClick={() => setOpen(false)}>
            {moreLabel ?? '모두 보기'}
            <Icon name="arrow-right" size="sm" />
          </a>
        )}
      </div>
    </div>
  );
}
