/**
 * 전역 바의 콘셉트 전환기(J7). 세 콘셉트를 같은 데이터 위에서 바로 바꿔 본다.
 *
 * 라디오 묶음(`radiogroup`)이다 — 셋 중 하나만 고르는 선택이라서. 화살표 키로 옮기면 바로 바뀐다
 * (WAI-ARIA radio 패턴: 포커스 이동 = 선택). 고른 것만 Tab 순서에 남긴다.
 */
import { useRef, type KeyboardEvent } from 'react';
import { CONCEPTS, CONCEPT_INFO, setConcept, useConcept, type Concept } from '../concept.ts';
import { LayersIcon } from './icons.tsx';

export function ConceptSwitcher() {
  const concept = useConcept();
  const buttons = useRef<Partial<Record<Concept, HTMLButtonElement | null>>>({});

  const move = (event: KeyboardEvent<HTMLDivElement>): void => {
    const delta = event.key === 'ArrowRight' || event.key === 'ArrowDown' ? 1 : event.key === 'ArrowLeft' || event.key === 'ArrowUp' ? -1 : 0;
    if (delta === 0) return;
    event.preventDefault();
    const at = CONCEPTS.indexOf(concept);
    const next = CONCEPTS[(at + delta + CONCEPTS.length) % CONCEPTS.length] ?? concept;
    setConcept(next);
    buttons.current[next]?.focus();
  };

  return (
    <div className="v2-concepts" role="radiogroup" aria-label="디자인 콘셉트" onKeyDown={move}>
      <LayersIcon />
      {CONCEPTS.map((id) => {
        const info = CONCEPT_INFO[id];
        const checked = id === concept;
        return (
          <button
            key={id}
            ref={(element) => {
              buttons.current[id] = element;
            }}
            type="button"
            role="radio"
            aria-checked={checked}
            tabIndex={checked ? 0 : -1}
            className="v2-concepts__item"
            title={`${info.short}. ${info.label}`}
            onClick={() => setConcept(id)}
          >
            <span className="v2-concepts__key" aria-hidden="true">{info.short}</span>
            <span className="v2-concepts__label">{info.label}</span>
          </button>
        );
      })}
    </div>
  );
}
