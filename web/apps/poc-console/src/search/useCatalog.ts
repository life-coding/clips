/**
 * 검색 화면이 한 번 받아 두는 것: 코드값 사전과 전체 필드 목록.
 *
 * 사전은 작고 드물게 바뀐다(data-query.yaml getDictionary "한 번 받아 두고 라벨을 바꾼다").
 * 화면이 열릴 때 목록 하나와 사전마다 한 번 받는다. 실패는 삼키지 않고 `error`로 올린다 —
 * 사전이 없으면 화면은 코드를 그대로 보여주고 동작은 계속한다.
 */
import { useEffect, useState } from 'react';
import {
  getDictionary,
  listAllLogFields,
  listDictionaries,
  type Dictionary,
  type FieldDescriptor,
} from '@web/api-client';
import type { DictionaryMap } from './catalog.ts';

export interface Catalog {
  readonly dictionaries: DictionaryMap;
  /** 범위로 좁히지 않은 전체 필드. 상세 패널의 계층 판별과 라벨 사전 찾기에 쓴다. */
  readonly fields: readonly FieldDescriptor[];
  readonly fieldsByName: ReadonlyMap<string, FieldDescriptor>;
  readonly loading: boolean;
  /** 사전·필드 목록 중 실패한 것. 화면이 그대로 보여준다. */
  readonly errors: readonly unknown[];
}

const EMPTY: Catalog = {
  dictionaries: new Map(),
  fields: [],
  fieldsByName: new Map(),
  loading: true,
  errors: [],
};

export function useCatalog(): Catalog {
  const [catalog, setCatalog] = useState<Catalog>(EMPTY);

  useEffect(() => {
    const controller = new AbortController();
    const options = { signal: controller.signal };

    const loadDictionaries = async (): Promise<{ map: Map<string, Dictionary>; errors: unknown[] }> => {
      const list = await listDictionaries(options);
      const settled = await Promise.allSettled(
        list.dictionaries.map((summary) => getDictionary(summary.name, options)),
      );
      const map = new Map<string, Dictionary>();
      const errors: unknown[] = [];
      for (const result of settled) {
        if (result.status === 'fulfilled') map.set(result.value.name, result.value);
        else errors.push(result.reason);
      }
      return { map, errors };
    };

    void Promise.allSettled([loadDictionaries(), listAllLogFields({}, options)]).then(
      ([dictionaries, fields]) => {
        // 떠난 화면의 응답은 버린다. 중단은 오류가 아니다.
        if (controller.signal.aborted) return;
        const errors: unknown[] = [];
        let map: DictionaryMap = new Map();
        if (dictionaries.status === 'fulfilled') {
          map = dictionaries.value.map;
          errors.push(...dictionaries.value.errors);
        } else {
          errors.push(dictionaries.reason);
        }
        const list = fields.status === 'fulfilled' ? fields.value.fields : [];
        if (fields.status === 'rejected') errors.push(fields.reason);
        setCatalog({
          dictionaries: map,
          fields: list,
          fieldsByName: new Map(list.map((field) => [field.name, field])),
          loading: false,
          errors,
        });
      },
    );
    return () => controller.abort();
  }, []);

  return catalog;
}
