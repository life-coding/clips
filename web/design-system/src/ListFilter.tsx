/**
 * 목록 거르개. 표 바로 위 한 줄이다.
 *
 * **행이 적으면 그리지 않는다**(`threshold`, 기본 10). 리스너처럼 두세 개짜리 목록에서는
 * 검색 상자가 자리만 차지하고 쓸 일이 없다. 같은 임계를 모니터링도 쓴다
 * (docs/spec/monitoring.md MO-D8 — "장비 수가 10대를 넘을 때만 정상 장비를 접는다").
 *
 * 규칙:
 * - **칸별 입력 여러 개가 아니라 상자 하나**다. 어떤 칸을 보는지는 안내 글로 알린다.
 * - **타이핑하면 바로 걸러진다.** [검색] 단추를 두지 않는다 — 이미 받아 온 목록을 거르는 것이지
 *   서버에 다시 묻는 것이 아니다. 서버에 물어야 할 만큼 큰 목록이 생기면 그때 커서 페이징을 쓴다.
 * - 거른 뒤에는 **몇 개 중 몇 개인지** 보인다. 안 보이면 "왜 비었지"를 알 수 없다.
 */
import { useId, type ReactNode } from 'react';

export interface ListFilterProps {
  readonly value: string;
  readonly onChange: (next: string) => void;
  /** 거르기 전 전체 행 수. 이 값이 `threshold` 이하면 아무것도 그리지 않는다. */
  readonly total: number;
  /** 거른 뒤 남은 행 수. */
  readonly shown: number;
  /** 어떤 칸을 보는지 한 줄(예: "이름 · ID · 포트"). 상자 안 안내 글이 된다. */
  readonly fields: string;
  /** 이보다 많을 때만 그린다. 기본 10. */
  readonly threshold?: number;
  /** 상자 오른쪽에 둘 추가 거르개(장비 유형 고르개 등). */
  readonly children?: ReactNode;
}

export function ListFilter({ value, onChange, total, shown, fields, threshold = 10, children }: ListFilterProps) {
  const id = useId();
  if (total <= threshold && value === '') return null;
  return (
    <div className="ds-listfilter">
      <label className="ds-listfilter__label" htmlFor={id}>
        거르기
      </label>
      <input
        id={id}
        type="search"
        className="ds-input ds-listfilter__input"
        value={value}
        placeholder={`${fields}에서 찾기`}
        onChange={(event) => onChange(event.target.value)}
      />
      {children}
      <span className="ds-listfilter__count">
        {value === '' ? `${total.toLocaleString('ko-KR')}개` : `${total.toLocaleString('ko-KR')}개 중 ${shown.toLocaleString('ko-KR')}개`}
      </span>
      {value !== '' && (
        <button type="button" className="ds-button ds-button--empty" onClick={() => onChange('')}>
          지우기
        </button>
      )}
    </div>
  );
}

/** 행 하나가 거르기 글에 걸리는지. 빈칸으로 나눈 낱말이 **모두** 들어 있어야 한다(AND). 대소문자는 무시한다. */
export function matchesFilter(haystack: readonly (string | number | null | undefined)[], query: string): boolean {
  const words = query.trim().toLowerCase().split(/\s+/u).filter((word) => word !== '');
  if (words.length === 0) return true;
  const text = haystack
    .filter((value): value is string | number => value !== null && value !== undefined)
    .map((value) => String(value).toLowerCase())
    .join(' ');
  return words.every((word) => text.includes(word));
}
