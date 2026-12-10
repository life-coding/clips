/**
 * 콘텐츠 화면들이 함께 쓰는 것(J16): 화면 목록(메뉴·경로 바꾸기), 개체 사전(옆 패널·조사), 개체 전체 화면의 인자 이름.
 *
 * - 화면 목록은 화면을 옮길 때마다 다시 읽는다(장비를 처음 등록하면 흐린 메뉴·숨은 탭이 켜져야 한다, SC-D4·SC2-D16).
 * - 개체 사전(`GET /api/v1/content/entities`)은 팩 버전이 바뀔 때만 다시 읽는다. S11-IA 이전 server(`404`)면 구역 analysis의
 *   "필수 인자 하나" 화면에서 짐작한다(`guessEntities`). 그것도 못 하면 빈 사전 — 옆 패널·조사 없이 화면은 돈다.
 */
import { createContext, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { getContentBoard, listContentBoards, listContentEntities, type ContentBoardSummary, type ContentEntity } from '@web/api-client';
import { guessEntities, singleParam } from './routes.ts';

export interface ContentEnv {
  readonly boards: readonly ContentBoardSummary[];
  readonly entities: readonly ContentEntity[];
  /** 화면 id → 제목(드릴다운 대상 이름). */
  readonly boardTitles: ReadonlyMap<string, string>;
  /** 개체 전체 화면 id → 그 화면의 인자 이름(조사 주소의 `v`를 넣을 자리). */
  readonly pageParams: ReadonlyMap<string, string>;
  /** 화면 목록 요청이 한 번이라도 끝났다(성공이든 실패든) — "아직 모름"과 "없음"을 가른다. */
  readonly listed: boolean;
  /** 개체 사전을 다 읽었다(또는 짐작을 마쳤다·목록이 실패했다). */
  readonly entitiesReady: boolean;
}

export const EMPTY_ENV: ContentEnv = { boards: [], entities: [], boardTitles: new Map(), pageParams: new Map(), listed: false, entitiesReady: false };

export const ContentEnvContext = createContext<ContentEnv>(EMPTY_ENV);

export function useContentEnv(): ContentEnv {
  return useContext(ContentEnvContext);
}

/** 앱 수준에서 한 번 쓴다. `path`가 바뀔 때마다 화면 목록을 다시 읽는다. */
export function useContentEnvLoader(path: string): ContentEnv {
  const [boards, setBoards] = useState<readonly ContentBoardSummary[]>([]);
  const [packVersion, setPackVersion] = useState<string | null>(null);
  const [entities, setEntities] = useState<readonly ContentEntity[]>([]);
  const [pageParams, setPageParams] = useState<ReadonlyMap<string, string>>(new Map());
  const [listed, setListed] = useState(false);
  const [entitiesReady, setEntitiesReady] = useState(false);
  const packSeen = useRef(false);

  useEffect(() => {
    const controller = new AbortController();
    listContentBoards(undefined, { signal: controller.signal }).then(
      (response) => {
        packSeen.current = true;
        setBoards(response.items);
        setPackVersion(response.pack_version);
        setListed(true);
      },
      () => {
        // 목록 실패는 메뉴만 줄인다. 화면 자체의 오류는 화면이 보인다. 앞서 받은 목록은 그대로 둔다.
        if (!controller.signal.aborted) {
          setListed(true);
          // 팩을 한 번도 못 읽었으면 사전도 없다(조사 화면이 "없음"을 그리게).
          if (!packSeen.current) setEntitiesReady(true);
        }
      },
    );
    return () => controller.abort();
  }, [path]);

  useEffect(() => {
    if (packVersion === null) return undefined;
    const controller = new AbortController();
    const signal = controller.signal;
    void (async () => {
      let list: readonly ContentEntity[];
      try {
        list = (await listContentEntities({ signal })).items;
      } catch {
        if (signal.aborted) return;
        // S11-IA 이전 server: 구역 analysis 화면 정의에서 짐작한다.
        const analysis = boards.filter((board) => board.menu?.section === 'analysis');
        const defs = await Promise.all(analysis.map((board) => getContentBoard(board.id, { signal }).catch(() => null)));
        list = guessEntities(defs.filter((def) => def !== null));
      }
      if (signal.aborted) return;
      setEntities(list);
      setEntitiesReady(true);
      // 개체 전체 화면의 인자 이름(조사 주소 `v` ↔ `p.<인자>`). 수가 작다(사전 최대 16).
      const pages = [...new Set(list.map((entity) => entity.page))];
      const params = await Promise.all(
        pages.map((page) =>
          getContentBoard(page, { signal }).then(
            (board) => [page, singleParam(board)] as const,
            () => [page, null] as const,
          ),
        ),
      );
      if (signal.aborted) return;
      setPageParams(new Map(params.filter((entry): entry is readonly [string, string] => entry[1] !== null)));
    })();
    return () => controller.abort();
    // 팩 버전이 바뀔 때만 다시 읽는다(화면 목록은 화면 이동마다 오지만 사전은 팩과 함께 바뀐다).
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [packVersion]);

  return useMemo(
    () => ({ boards, entities, boardTitles: new Map(boards.map((board) => [board.id, board.title])), pageParams, listed, entitiesReady }),
    [boards, entities, pageParams, listed, entitiesReady],
  );
}
