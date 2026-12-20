/**
 * 일괄 동작. 행을 고르면 목록 도구 줄의 **왼쪽에** 나타난다.
 *
 * **도구 줄을 덮지 않는다**(사용자 결정 2026-12-17) — 오른쪽의 검색·새로 고침·추가는 고르는 중에도
 * 자리가 그대로여야 한다. Carbon은 도구 줄 전체를 덮지만, 그러면 고른 채로 새로 만들 수 없고
 * 같은 단추가 상황에 따라 사라져 예측이 어렵다.
 *
 * ```
 *  고르기 전 :                                    [🔍] [⟳] [+ 리스너 추가]
 *  1개 고름  : 3개 중 1개 선택 [수정][중지][삭제][취소]  [🔍] [⟳] [+ 리스너 추가]
 *  2개+ 고름 : 3개 중 2개 선택      [중지][삭제][취소]  [🔍] [⟳] [+ 리스너 추가]
 * ```
 *
 * **하나만 고르면 수정이 함께 나온다** — 여럿일 때 수정은 뜻이 없다. 부르는 쪽이 `count === 1`일 때만
 * 수정을 `actions`에 넣는다.
 *
 * **안전 규칙**(사용자 결정 2026-12-17) — 일괄 삭제는 되돌릴 수 없으므로 범위를 숨기지 않는다.
 *
 * | # | 규칙 |
 * |---|---|
 * | 1 | 고르기는 **거른 뒤 전체**에만 미친다. 머리 체크박스 = 지금 걸러진 것 전부(지금 쪽만이 아니다) |
 * | 2 | **분모를 적는다** — "2개 선택됨 (3개 중)". 몇 개 중 몇 개인지 안 보이면 전체 삭제로 오해한다 |
 * | 3 | 거르개가 걸려 있으면 그 사실을 함께 적는다 — 거른 결과에만 적용된다는 것을 알려야 한다 |
 * | 4 | 위험한 동작(`danger`)은 **맨 오른쪽**, 빨간 글자. 누르면 부르는 쪽이 한 번 더 묻는다 |
 *
 * 빠져나가기는 "취소"(전체 선택 해제)와 `Esc`다.
 */
import { useEffect, type ReactNode } from 'react';

export interface BatchAction {
  readonly key: string;
  readonly label: string;
  readonly icon?: ReactNode;
  /** 되돌리기 어려운 것. 맨 오른쪽에 빨간 글자로 둔다. */
  readonly danger?: boolean;
  readonly disabled?: boolean;
  readonly onSelect: () => void;
}

export interface BatchBarProps {
  /** 고른 행 수. 0이면 그리지 않는다(도구 줄이 그대로 보인다). */
  readonly count: number;
  /** 고를 수 있는 전체(= 거른 뒤 전체). 분모로 적는다. */
  readonly total: number;
  /** 거르개가 걸려 있나. 걸려 있으면 "거른 결과"임을 함께 적는다. */
  readonly filtered?: boolean;
  readonly actions: readonly BatchAction[];
  /** 선택 전체 해제. */
  readonly onCancel: () => void;
}

export function BatchBar({ count, total, filtered = false, actions, onCancel }: BatchBarProps) {
  useEffect(() => {
    if (count === 0) return undefined;
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape' || event.defaultPrevented) return;
      onCancel();
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [count, onCancel]);

  if (count === 0) return null;
  const ordered = [...actions].sort((a, b) => Number(a.danger ?? false) - Number(b.danger ?? false));
  return (
    <div className="ds-batchbar" role="toolbar" aria-label="고른 항목 동작">
      <span className="ds-batchbar__count">
        <span className="ds-batchbar__scope">
          {filtered ? '거른 결과 ' : ''}
          {total.toLocaleString('ko-KR')}개 중{' '}
        </span>
        {count.toLocaleString('ko-KR')}개 선택</span>
      <span className="ds-batchbar__actions">
        {ordered.map((action) => (
          <button
            key={action.key}
            type="button"
            disabled={action.disabled === true}
            className={action.danger === true ? 'ds-button ds-button--danger' : 'ds-button ds-button--secondary'}
            onClick={action.onSelect}
          >
            {action.icon}
            {action.label}
          </button>
        ))}
      </span>
      <button type="button" className="ds-button ds-button--empty" onClick={onCancel}>
        취소
      </button>
    </div>
  );
}
