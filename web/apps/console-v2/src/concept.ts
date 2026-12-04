/**
 * 디자인 콘셉트 선택(J7). 같은 데이터·같은 화면을 세 콘셉트로 바꿔 보며 비교한다.
 *
 * - 우선순위: 주소의 `?concept=` > 저장된 선택(`localStorage` `console-v2.concept`) > 기본값(glass).
 *   주소로 고르면 그 값을 저장도 한다 — 링크로 받은 콘셉트가 새로고침 뒤에도 남게.
 * - 적용: `<html data-concept>`. 콘셉트 CSS(`concepts/*.css`)가 전부 이 속성으로 범위를 건다.
 *   셋을 한꺼번에 불러 두고 속성만 바꾼다 — 바꿀 때 CSS를 다시 받지 않아 깜빡임이 없다.
 * - 주소의 값은 사용자 입력이다. 아는 값 셋 중 하나가 아니면 버린다(속성·저장소에 그대로 쓰지 않는다).
 *
 * 부작용: `<html>` 속성, `localStorage` 한 키, `history.replaceState`(주소의 `?concept=` 갱신, 해시는 그대로).
 */
import { useSyncExternalStore } from 'react';
import { preferenceStorage } from './storage.ts';

export const CONCEPTS = ['glass', 'hud', 'neo'] as const;
export type Concept = (typeof CONCEPTS)[number];

export const DEFAULT_CONCEPT: Concept = 'glass';
export const CONCEPT_STORAGE_KEY = 'console-v2.concept';
const PARAM = 'concept';

export interface ConceptInfo {
  readonly id: Concept;
  /** 전환기에 보이는 짧은 이름. */
  readonly short: string;
  readonly label: string;
}

export const CONCEPT_INFO: Readonly<Record<Concept, ConceptInfo>> = {
  glass: { id: 'glass', short: 'A', label: 'Glass 관제실' },
  hud: { id: 'hud', short: 'B', label: 'Tactical HUD' },
  neo: { id: 'neo', short: 'C', label: 'Neo 관측' },
};

/** 아는 콘셉트 이름이면 그것을, 아니면 `null`. 대소문자·앞뒤 공백은 봐준다. */
export function parseConcept(raw: string | null | undefined): Concept | null {
  if (raw == null) return null;
  const value = raw.trim().toLowerCase();
  return (CONCEPTS as readonly string[]).includes(value) ? (value as Concept) : null;
}

/** 주소(`location.search`)·저장소·기본값 순서로 첫 콘셉트를 고른다. */
export function initialConcept(search: string = globalThis.location?.search ?? ''): Concept {
  const fromUrl = parseConcept(new URLSearchParams(search).get(PARAM));
  if (fromUrl !== null) return fromUrl;
  return parseConcept(preferenceStorage()?.getItem(CONCEPT_STORAGE_KEY)) ?? DEFAULT_CONCEPT;
}

let current: Concept = DEFAULT_CONCEPT;
const listeners = new Set<() => void>();

function apply(concept: Concept): void {
  document.documentElement.dataset['concept'] = concept;
}

/** 앱 시작 때 한 번 부른다. 첫 그림 전에 속성을 찍어 기본 콘셉트가 번쩍이지 않게 한다. */
export function startConcept(search?: string): Concept {
  current = initialConcept(search);
  apply(current);
  preferenceStorage()?.setItem(CONCEPT_STORAGE_KEY, current);
  return current;
}

export function getConcept(): Concept {
  return current;
}

/** 콘셉트를 바꾸고 저장한다. 주소에 `?concept=`가 있으면 새 값으로 고쳐 둔다(링크를 복사하면 지금 콘셉트가 간다). */
export function setConcept(next: Concept): void {
  if (next === current) return;
  current = next;
  apply(next);
  preferenceStorage()?.setItem(CONCEPT_STORAGE_KEY, next);
  const location = globalThis.location;
  if (location !== undefined && typeof globalThis.history?.replaceState === 'function') {
    const params = new URLSearchParams(location.search);
    params.set(PARAM, next);
    globalThis.history.replaceState(globalThis.history.state, '', `${location.pathname}?${params.toString()}${location.hash}`);
  }
  for (const listener of listeners) listener();
}

export function subscribeConcept(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function useConcept(): Concept {
  return useSyncExternalStore(subscribeConcept, getConcept);
}
