/**
 * 검색 기록 팝오버(J42, SR-G2·SR-K4·SS-R6 "저장 검색"): 저장된 검색(서버, 개인·공유) + 최근 검색(브라우저).
 *
 * 다시 하는 데 **클릭 2번**: ① "검색 기록" 단추 ② 항목 — 그 상태로 바로 검색한다.
 * 저장은 같은 팝오버 위쪽의 한 줄이다(이름 + 공유 여부). 공유는 변경 권한이 있어야 한다 — 읽기 관리자는 개인 검색만(J42).
 * 단추를 숨기는 것은 편의이고 막는 것은 서버다(403, access.md AC-N5).
 *
 * 이름·DSL·만든 사람은 사용자 입력이다. 글자로만 그린다(`sanitizeCell`).
 */
import { useCallback, useEffect, useState } from 'react';
import {
  ApiError,
  createSavedSearch,
  deleteSavedSearch,
  listSavedSearches,
  type SavedSearch,
  type SavedSearchInput,
} from '@web/api-client';
import { Button, PopoverButton, ProblemView, sanitizeCell } from '@web/design-system';
import { clearRecent, readRecent, recentLabel, restoreState, type RecentSearch } from './recent.ts';
import { combineDsl } from './query.ts';
import { defaultState, resolveRelative, serializeState, type SearchState } from './state.ts';

/** 저장 이름의 기본값 길이(계약 상한 128자 안). */
const DEFAULT_NAME_LENGTH = 60;

export interface SearchHistoryProps {
  readonly state: SearchState;
  /** 공유 검색을 만들 수 있는가(권한 집합의 `change`). 모르면(세션을 아직 못 읽었다) `null` — 단추를 막지 않고 서버가 판단한다. */
  readonly canShare: boolean | null;
  /** 항목을 골랐다 — 그 상태로 검색한다. */
  readonly onOpen: (state: SearchState) => void;
  /** 최근 검색 목록이 바뀐 횟수(실행할 때마다 늘어난다). 팝오버가 열려 있으면 다시 읽는다. */
  readonly recentVersion: number;
}

/** 저장된 검색 → 화면 상태. 화면 상태 글이 있으면 그대로, 없거나 못 읽으면 DSL·기간·열로. */
export function savedToState(saved: SavedSearch, now: number = Date.now()): SearchState {
  if (saved.view_state !== null) {
    const restored = restoreState(saved.view_state);
    if (restored !== null) return restored;
  }
  const time = saved.time;
  const base =
    'relative_seconds' in time
      ? defaultState(resolveRelative(time.relative_seconds, 'event_time', now), time.relative_seconds)
      : defaultState({ from: time.from, to: time.to }, null);
  return { ...base, dsl: saved.dsl, columns: saved.columns ?? null };
}

/** 화면 상태 → 저장 본문. `dsl`에는 범위·칩까지 묶은 조건을 넣는다 — 화면 상태 글을 못 읽는 클라이언트(알람 룰 등)도 같은 뜻이게. */
export function stateToSaved(state: SearchState, name: string, shared: boolean): SavedSearchInput {
  return {
    name,
    visibility: shared ? 'shared' : 'private',
    dsl: combineDsl(state.dsl, state.scope, state.chips),
    time:
      state.relative !== null
        ? { relative_seconds: Math.max(60, state.relative) }
        : { from: state.timeRange.from, to: state.timeRange.to },
    columns: state.columns === null ? null : [...state.columns],
    view_state: serializeState(state),
  };
}

export function SearchHistory({ state, canShare, onOpen, recentVersion }: SearchHistoryProps) {
  return (
    <PopoverButton label="검색 기록" icon="clock" panelLabel="저장된 검색과 최근 검색" align="end" width={420}>
      {(close) => (
        <HistoryPanel
          state={state}
          canShare={canShare}
          recentVersion={recentVersion}
          onOpen={(next) => {
            onOpen(next);
            close();
          }}
        />
      )}
    </PopoverButton>
  );
}

function HistoryPanel({ state, canShare, onOpen, recentVersion }: SearchHistoryProps) {
  const [saved, setSaved] = useState<readonly SavedSearch[] | null>(null);
  const [loadError, setLoadError] = useState<unknown>(null);
  const [recent, setRecent] = useState<readonly RecentSearch[]>(() => readRecent());
  const [name, setName] = useState(() => recentLabel(state).slice(0, DEFAULT_NAME_LENGTH));
  const [shared, setShared] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<unknown>(null);
  const [savedNotice, setSavedNotice] = useState<string | null>(null);

  const load = useCallback((signal?: AbortSignal) => {
    listSavedSearches({ signal }).then(
      (list) => {
        setSaved(list.items);
        setLoadError(null);
      },
      (cause: unknown) => {
        if (signal?.aborted !== true) setLoadError(cause);
      },
    );
  }, []);
  useEffect(() => {
    const controller = new AbortController();
    load(controller.signal);
    return () => controller.abort();
  }, [load]);
  useEffect(() => {
    setRecent(readRecent());
  }, [recentVersion]);

  const save = (): void => {
    const trimmed = name.trim();
    if (trimmed.length === 0) return;
    setSaving(true);
    setSaveError(null);
    createSavedSearch(stateToSaved(state, trimmed.slice(0, 128), shared)).then(
      (created) => {
        setSaving(false);
        setSavedNotice(`"${created.name}"을(를) ${created.visibility === 'shared' ? '공유 검색' : '내 검색'}으로 저장했다`);
        load();
      },
      (cause: unknown) => {
        setSaving(false);
        setSaveError(cause);
      },
    );
  };

  const remove = (item: SavedSearch): void => {
    deleteSavedSearch(item.id).then(
      () => load(),
      (cause: unknown) => setSaveError(cause),
    );
  };

  const shareDisabled = canShare === false;
  const unavailable = loadError instanceof ApiError && loadError.status === 503;
  return (
    <div className="hist">
      <form
        className="hist__save"
        onSubmit={(event) => {
          event.preventDefault();
          save();
        }}
      >
        <label className="hist__name">
          <span className="hist__label">지금 검색 저장</span>
          <input
            className="ds-input"
            value={name}
            maxLength={128}
            onChange={(event) => setName(event.target.value)}
            aria-label="저장할 이름"
            placeholder="이름"
          />
        </label>
        <label
          className="hist__share"
          title={shareDisabled ? '읽기 관리자는 개인 검색만 저장한다. 공유는 일반 관리자 이상' : '이 테넌트의 모든 관리자가 본다'}
        >
          <input type="checkbox" checked={shared && !shareDisabled} disabled={shareDisabled} onChange={(event) => setShared(event.target.checked)} />
          공유
        </label>
        <Button type="submit" disabled={saving || name.trim().length === 0 || unavailable}>
          {saving ? '저장 중…' : '저장'}
        </Button>
      </form>
      {shareDisabled && <p className="hist__note">읽기 관리자는 개인 검색만 저장한다(공유는 일반 관리자 이상).</p>}
      {savedNotice !== null && (
        <p className="hist__note" role="status">
          {savedNotice}
        </p>
      )}
      {saveError !== null && <ProblemView error={saveError} />}

      <h3 className="ds-popover__title">저장된 검색</h3>
      {unavailable ? (
        <p className="hist__empty">저장된 검색을 쓸 수 없다 — 메타데이터 저장소(PostgreSQL)가 설정되지 않았다. 최근 검색은 이 브라우저에 남는다.</p>
      ) : loadError !== null ? (
        <ProblemView error={loadError} />
      ) : saved === null ? (
        <p className="hist__empty">불러오는 중…</p>
      ) : saved.length === 0 ? (
        <p className="hist__empty">아직 없다. 위에서 이름을 붙여 저장한다.</p>
      ) : (
        <ul className="hist__list">
          {saved.map((item) => (
            <li key={item.id} className="hist__item">
              <button type="button" className="hist__open" onClick={() => onOpen(savedToState(item))} title={sanitizeCell(item.dsl) ?? ''}>
                <span className="hist__title">{sanitizeCell(item.name)}</span>
                <span className="hist__meta">
                  {item.visibility === 'shared' && <span className="hist__badge">공유</span>}
                  {!item.mine && <span>{sanitizeCell(item.owner.display_name)}</span>}
                  <span>{timeLabel(item.time)}</span>
                </span>
              </button>
              {item.mine && (
                <button type="button" className="ds-iconbutton ds-iconbutton--sm" aria-label={`${item.name} 지우기`} title="지우기" onClick={() => remove(item)}>
                  ×
                </button>
              )}
            </li>
          ))}
        </ul>
      )}

      <h3 className="ds-popover__title">
        최근 검색 <span className="hist__sub">이 브라우저</span>
      </h3>
      {recent.length === 0 ? (
        <p className="hist__empty">검색을 실행하면 여기에 쌓인다.</p>
      ) : (
        <>
          <ul className="hist__list">
            {recent.map((item) => {
              const restored = restoreState(item.state);
              return (
                <li key={`${item.at}:${item.state.length}`} className="hist__item">
                  <button type="button" className="hist__open" disabled={restored === null} onClick={() => restored !== null && onOpen(restored)}>
                    <span className="hist__title hist__title--mono">{sanitizeCell(item.label)}</span>
                    <span className="hist__meta">
                      <span>{new Date(item.at).toLocaleString('ko-KR')}</span>
                    </span>
                  </button>
                </li>
              );
            })}
          </ul>
          <Button
            variant="empty"
            onClick={() => {
              clearRecent();
              setRecent([]);
            }}
          >
            최근 검색 지우기
          </Button>
        </>
      )}
    </div>
  );
}

function timeLabel(time: SavedSearch['time']): string {
  if ('relative_seconds' in time) {
    const seconds = time.relative_seconds;
    if (seconds % 86_400 === 0) return `최근 ${seconds / 86_400}일`;
    if (seconds % 3600 === 0) return `최근 ${seconds / 3600}시간`;
    return `최근 ${Math.round(seconds / 60)}분`;
  }
  return `${new Date(time.from).toLocaleString('ko-KR')} ~`;
}
