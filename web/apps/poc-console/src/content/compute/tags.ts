/**
 * 행 꼬리표(J19, spec/content/README.md §4.32, BH1·BH3) — 순수 계산.
 *
 * `rules`를 차례로 보고 `when`(모두 참, §4.9 비교 + 수 비교)이 맞는 **첫 규칙의 `value`**가 `name` 칸 값. 맞는 규칙이 없으면 `null`.
 * 순서: ① 원천(·점수·계산한 칸) → ② 꼬리표 → ③ `row_filter`(꼬리표 칸을 볼 수 있다) → ④ 그리기.
 */
import type { VizTags } from '@web/api-client';
import type { ResultRow } from '../model.ts';
import { matchesAll } from './rows.ts';

export type TagTone = NonNullable<VizTags['rules'][number]['tone']>;

/** 행마다 꼬리표 칸을 더한다(원래 행은 바꾸지 않는다). */
export function applyTags(rows: readonly ResultRow[], tags: VizTags): ResultRow[] {
  return rows.map((row) => {
    const rule = tags.rules.find((candidate) => matchesAll(row, candidate.when));
    return { ...row, [tags.name]: rule === undefined ? null : rule.value };
  });
}

/** 꼬리표 값 → 칩 글자·색(같은 값이 여러 규칙에 있으면 첫 규칙의 것 — V32가 라벨 일치를 본다). */
export function tagLabels(tags: VizTags): Map<string, { readonly label: string; readonly tone: TagTone }> {
  const out = new Map<string, { label: string; tone: TagTone }>();
  for (const rule of tags.rules) if (!out.has(rule.value)) out.set(rule.value, { label: rule.label, tone: rule.tone ?? 'neutral' });
  return out;
}
