/**
 * 표의 **열 상태**(순서 · 보임/숨김 · 정렬)를 들고, 도구 줄에 둘 `⚙ 열 설정` 단추를 돌려준다.
 *
 * **모든 표가 이것을 쓴다**(사용자 결정 2026-12-17: "모든 Grid 테이블은 컬럼 이동·소트·표시/숨김이 기본").
 * 화면마다 따로 만들면 같은 기능이 화면마다 다르게 동작한다.
 *
 * 상태는 `localStorage`에 화면별 열쇠로 남긴다 — 사람마다 보고 싶은 열이 다르고, 매번 다시 고르게 하면 안 된다.
 * (단계 2에서 사용자 설정이 생기면 거기로 옮긴다. `SS-Q5`와 같은 자리다.)
 *
 * 왜 훅과 단추를 함께 돌려주나: 열 설정 단추는 **도구 줄**(`ListToolbar`)에 있어야 하고 상태는 **표**가 써야 한다.
 * 둘을 한 곳에서 만들어 내려 주면 화면이 둘을 잇는 코드를 쓰지 않는다.
 */
import { useCallback, useEffect, useId, useMemo, useRef, useState, type ReactNode } from 'react';
import { Icon } from './icons.tsx';
import type { TableColumn, TableSort } from './DataTable.tsx';

interface Stored {
  readonly order?: readonly string[];
  readonly hidden?: readonly string[];
  readonly sort?: TableSort | null;
}

function read(key: string): Stored {
  try {
    const raw = window.localStorage.getItem(`clips.table.${key}`);
    return raw === null ? {} : (JSON.parse(raw) as Stored);
  } catch {
    // 저장값이 깨졌어도 화면은 떠야 한다. 기본값으로 간다.
    return {};
  }
}

export interface TableColumnsResult {
  /** 보이는 열만, 정한 순서로. `DataTable`의 `columns`에 그대로 준다. */
  readonly columns: readonly TableColumn[];
  readonly sort: TableSort | null;
  readonly onSortChange: (next: TableSort | null) => void;
  /** 열을 `before` 열 **앞**으로 옮긴다. `before`가 `null`이면 맨 뒤로. */
  readonly onReorder: (key: string, before: string | null) => void;
  /** 도구 줄에 둘 `⚙` 단추(열 보임/숨김·순서). */
  readonly settings: ReactNode;
}

export function useTableColumns(storageKey: string, all: readonly TableColumn[]): TableColumnsResult {
  const saved = useRef<Stored | null>(null);
  saved.current ??= read(storageKey);

  const [order, setOrder] = useState<readonly string[]>(() => {
    const keys = all.map((column) => column.key);
    const kept = (saved.current?.order ?? []).filter((key) => keys.includes(key));
    // 새 판에서 열이 늘면 저장값에 없다 — 뒤에 붙인다(사라지지 않게).
    return [...kept, ...keys.filter((key) => !kept.includes(key))];
  });
  // 저장값이 없으면(처음 보는 표) 열이 정한 기본 숨김을 따른다. 사람이 한 번이라도 바꿨으면 그 선택이 이긴다.
  const [hidden, setHidden] = useState<ReadonlySet<string>>(
    () => new Set(saved.current?.hidden ?? all.filter((column) => column.defaultHidden === true).map((column) => column.key)),
  );
  const [sort, setSort] = useState<TableSort | null>(saved.current?.sort ?? null);

  useEffect(() => {
    try {
      window.localStorage.setItem(`clips.table.${storageKey}`, JSON.stringify({ order, hidden: [...hidden], sort }));
    } catch {
      // 사생활 모드 등으로 저장이 막혀도 화면은 그대로 돈다.
    }
  }, [storageKey, order, hidden, sort]);

  const byKey = useMemo(() => new Map(all.map((column) => [column.key, column])), [all]);
  const columns = useMemo(
    () => order.map((key) => byKey.get(key)).filter((column): column is TableColumn => column !== undefined && !hidden.has(column.key)),
    [order, byKey, hidden],
  );

  const onReorder = useCallback((key: string, before: string | null) => {
    setOrder((current) => {
      const rest = current.filter((entry) => entry !== key);
      const at = before === null ? rest.length : rest.indexOf(before);
      if (at < 0) return current;
      return [...rest.slice(0, at), key, ...rest.slice(at)];
    });
  }, []);

  const move = useCallback((key: string, delta: -1 | 1) => {
    setOrder((current) => {
      const at = current.indexOf(key);
      const to = at + delta;
      if (at < 0 || to < 0 || to >= current.length) return current;
      const next = [...current];
      next[at] = current[to] as string;
      next[to] = key;
      return next;
    });
  }, []);

  const settings = (
    <ColumnSettings
      all={order.map((key) => byKey.get(key)).filter((column): column is TableColumn => column !== undefined)}
      hidden={hidden}
      onToggle={(key) =>
        setHidden((current) => {
          const next = new Set(current);
          if (next.has(key)) next.delete(key);
          else next.add(key);
          return next;
        })
      }
      onMove={move}
      onReset={() => {
        setOrder(all.map((column) => column.key));
        setHidden(new Set());
      }}
    />
  );

  return { columns, sort, onSortChange: setSort, onReorder, settings };
}

function ColumnSettings({
  all,
  hidden,
  onToggle,
  onMove,
  onReset,
}: {
  readonly all: readonly TableColumn[];
  readonly hidden: ReadonlySet<string>;
  readonly onToggle: (key: string) => void;
  readonly onMove: (key: string, delta: -1 | 1) => void;
  readonly onReset: () => void;
}) {
  const [open, setOpen] = useState(false);
  const id = useId();
  const holder = useRef<HTMLSpanElement | null>(null);
  const button = useRef<HTMLButtonElement | null>(null);

  useEffect(() => {
    if (!open) return undefined;
    const onDown = (event: MouseEvent): void => {
      if (event.target instanceof Node && holder.current?.contains(event.target) !== true) setOpen(false);
    };
    const onKey = (event: KeyboardEvent): void => {
      if (event.key !== 'Escape') return;
      event.preventDefault();
      setOpen(false);
      button.current?.focus();
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);

  const shown = all.filter((column) => !hidden.has(column.key)).length;
  return (
    <span className="ds-colsettings" ref={holder}>
      <button
        ref={button}
        type="button"
        className={hidden.size > 0 ? 'ds-iconbutton ds-iconbutton--on' : 'ds-iconbutton'}
        aria-label="열 설정"
        title={hidden.size > 0 ? `열 설정 (${all.length}개 중 ${shown}개 보임)` : '열 설정 (보임·순서)'}
        aria-haspopup="dialog"
        aria-expanded={open}
        aria-controls={id}
        onClick={() => setOpen((current) => !current)}
      >
        <Icon name="settings" size="sm" />
      </button>
      {open && (
        <span className="ds-colsettings__panel" id={id} role="dialog" aria-label="열 설정">
          <span className="ds-colsettings__head">
            열 보임과 순서
            <button type="button" className="ds-button ds-button--empty" onClick={onReset}>
              되돌리기
            </button>
          </span>
          <ul className="ds-colsettings__list">
            {all.map((column, index) => (
              <li key={column.key} className="ds-colsettings__item">
                <label className="ds-colsettings__label">
                  <input
                    type="checkbox"
                    checked={!hidden.has(column.key)}
                    // 마지막 한 열까지 끄면 표가 빈다. 하나는 남긴다.
                    disabled={!hidden.has(column.key) && shown <= 1}
                    onChange={() => onToggle(column.key)}
                  />
                  {column.label}
                </label>
                {/* 끌어 옮기기를 못 쓰는 사람(키보드·보조기술)을 위한 같은 기능 */}
                <button
                  type="button"
                  className="ds-iconbutton ds-iconbutton--sm"
                  aria-label={`${column.label} 앞으로`}
                  disabled={index === 0}
                  onClick={() => onMove(column.key, -1)}
                >
                  ↑
                </button>
                <button
                  type="button"
                  className="ds-iconbutton ds-iconbutton--sm"
                  aria-label={`${column.label} 뒤로`}
                  disabled={index === all.length - 1}
                  onClick={() => onMove(column.key, 1)}
                >
                  ↓
                </button>
              </li>
            ))}
          </ul>
        </span>
      )}
    </span>
  );
}
