/**
 * 목록 도구 줄. **모든 목록 화면이 이것 하나만 쓴다** — 자리가 고정이라 화면을 옮겨도 같은 곳을 본다.
 *
 * ```
 *  고르기 전   │ 수신 리스너 ⓘ  3개                    [🔍] [⟳] [+ 리스너 추가]
 *  1개 고름    │ 3개 중 1개 선택 [수정][중지][삭제][취소]  [🔍] [⟳] [+ 리스너 추가]
 *  2개+ 고름   │ 3개 중 2개 선택      [중지][삭제][취소]  [🔍] [⟳] [+ 리스너 추가]
 *  검색 폄     │ [____ 이름·ID에서 찾기 ____ ✕] 3개 중 1개 [🔍] [⟳] [+ 리스너 추가]
 *                ←──── 상황에 따라 바뀌는 자리 ────→   ←─ 늘 같은 자리 ─→
 * ```
 *
 * 규칙(사용자 결정 2026-12-17):
 *
 * | # | 규칙 | 왜 |
 * |---|---|---|
 * | 1 | **오른쪽 묶음(검색·새로 고침·주 동작)은 무슨 일이 있어도 자리가 안 바뀐다** | 여기저기 흩어지면 사용자가 예측할 수 없다 |
 * | 2 | **고르기를 해도 주 동작(추가)은 그대로 보인다** | 고른 채로도 새로 만들 수 있어야 한다 |
 * | 3 | **검색은 늘 아이콘으로 있다.** 누르면 입력이 펴진다 | 행이 적을 때 자리를 안 먹고, 있다는 것은 늘 보인다(복잡함은 줄이고 기능은 남긴다) |
 * | 4 | **하나만 고르면 수정이 일괄 동작에 함께 나온다** | 여럿일 때 수정은 뜻이 없다 |
 *
 * 고른 것이 있을 때만 왼쪽에 일괄 동작이 나온다(`BatchBar`). 도구 줄 전체를 덮지 않는다.
 */
import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { Icon } from './icons.tsx';

export interface ListToolbarProps {
  /** 거르기 상태. 주면 검색 아이콘이 생긴다. 없으면 검색을 안 쓰는 목록이다. */
  readonly search?: {
    readonly value: string;
    readonly onChange: (next: string) => void;
    /** 어떤 칸을 보는지(예: "이름 · ID · 포트"). 입력 안 안내 글이 된다. */
    readonly fields: string;
    /** 거르기 전 전체 행 수. */
    readonly total: number;
    /** 거른 뒤 남은 행 수. */
    readonly shown: number;
  };
  /** 고른 것이 있을 때 왼쪽에 둘 일괄 동작(`BatchBar`). 없으면 비운다. */
  readonly batch?: ReactNode;
  /** 아이콘 동작(새로 고침 등). **5개를 넘기지 않는다**(Carbon 지침). */
  readonly actions?: ReactNode;
  /** 주 동작(추가). 늘 오른쪽 끝이다. */
  readonly primary?: ReactNode;
}

export function ListToolbar({ search, batch, actions, primary }: ListToolbarProps) {
  const [open, setOpen] = useState(false);
  const id = useId();
  const input = useRef<HTMLInputElement | null>(null);
  const filtering = search !== undefined && search.value !== '';

  useEffect(() => {
    if (open) input.current?.focus();
  }, [open]);

  const close = (): void => {
    setOpen(false);
    search?.onChange('');
  };

  return (
    <span className="ds-listtoolbar">
      <span className="ds-listtoolbar__lead">
        {open && search !== undefined ? (
          <span className="ds-searchfield">
            <Icon name="search" size="sm" />
            <input
              ref={input}
              id={id}
              type="search"
              className="ds-searchfield__input"
              value={search.value}
              placeholder={`${search.fields}에서 찾기`}
              aria-label={`${search.fields}에서 찾기`}
              onChange={(event) => search.onChange(event.target.value)}
              onKeyDown={(event) => {
                if (event.key !== 'Escape') return;
                // 메뉴·모달이 이 Esc를 또 받지 않게 멈춘다.
                event.preventDefault();
                event.stopPropagation();
                close();
              }}
            />
            {/* ✕는 하나다. 글이 있으면 지우고, 비어 있으면 검색을 닫는다 — 바깥에 또 두지 않는다. */}
            <button
              type="button"
              className="ds-searchfield__clear"
              aria-label={filtering ? '검색어 지우기' : '검색 닫기'}
              onClick={() => {
                if (filtering) {
                  search.onChange('');
                  input.current?.focus();
                } else {
                  close();
                }
              }}
            >
              ✕
            </button>
          </span>
        ) : (
          batch
        )}
      </span>
      <span className="ds-listtoolbar__fixed">
        {search !== undefined && !open && (
          <button
            type="button"
            className={filtering ? 'ds-iconbutton ds-iconbutton--on' : 'ds-iconbutton'}
            aria-label={filtering ? `검색 (걸러짐)` : '검색'}
            title={filtering ? `걸러짐 — ${search.shown.toLocaleString('ko-KR')}개만 보임` : '찾기'}
            aria-pressed={filtering}
            onClick={() => setOpen(true)}
          >
            <Icon name="search" size="sm" />
          </button>
        )}
        {actions}
        {primary}
      </span>
    </span>
  );
}
