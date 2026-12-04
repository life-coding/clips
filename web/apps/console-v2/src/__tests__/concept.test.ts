/**
 * 콘셉트 선택(J7): 주소 > 저장값 > 기본값, 모르는 값은 버림, 바꾸면 html 속성·저장소·주소를 함께 고친다.
 */
import { describe, expect, it } from 'vitest';
import {
  CONCEPT_STORAGE_KEY,
  DEFAULT_CONCEPT,
  getConcept,
  initialConcept,
  parseConcept,
  setConcept,
  startConcept,
} from '../concept.ts';

describe('parseConcept', () => {
  it('아는 이름만 받고 대소문자·공백은 봐준다', () => {
    expect(parseConcept('hud')).toBe('hud');
    expect(parseConcept(' NEO ')).toBe('neo');
    expect(parseConcept('glass')).toBe('glass');
  });

  it('모르는 값·빈 값·주입 시도는 null이다', () => {
    expect(parseConcept(null)).toBeNull();
    expect(parseConcept('')).toBeNull();
    expect(parseConcept('dark')).toBeNull();
    expect(parseConcept('"] body{x}')).toBeNull();
  });
});

describe('initialConcept', () => {
  it('주소의 ?concept= 가 저장값보다 먼저다', () => {
    localStorage.setItem(CONCEPT_STORAGE_KEY, 'neo');
    expect(initialConcept('?concept=hud')).toBe('hud');
  });

  it('주소 값이 틀리면 저장값, 저장값도 없으면 기본값', () => {
    localStorage.setItem(CONCEPT_STORAGE_KEY, 'neo');
    expect(initialConcept('?concept=bogus')).toBe('neo');
    localStorage.clear();
    expect(initialConcept('')).toBe(DEFAULT_CONCEPT);
  });

  it('저장값이 망가져 있으면 기본값', () => {
    localStorage.setItem(CONCEPT_STORAGE_KEY, 'x'.repeat(5000));
    expect(initialConcept('')).toBe(DEFAULT_CONCEPT);
  });
});

describe('startConcept · setConcept', () => {
  it('시작하면 html에 찍고 저장한다(주소로 고른 값도 남는다)', () => {
    startConcept('?concept=hud');
    expect(document.documentElement.dataset['concept']).toBe('hud');
    expect(localStorage.getItem(CONCEPT_STORAGE_KEY)).toBe('hud');
  });

  it('바꾸면 속성·저장값·주소를 고치고 해시(화면 경로)는 그대로 둔다', () => {
    history.replaceState(null, '', '/?concept=glass#/search?q=1');
    startConcept(location.search);
    setConcept('neo');
    expect(getConcept()).toBe('neo');
    expect(document.documentElement.dataset['concept']).toBe('neo');
    expect(localStorage.getItem(CONCEPT_STORAGE_KEY)).toBe('neo');
    expect(location.search).toBe('?concept=neo');
    expect(location.hash).toBe('#/search?q=1');
  });
});
