/** 숫자 신선도 문구(H39) — 모르면 보이지 않고, 지연은 올림한다. */
import { describe, expect, it } from 'vitest';
import { freshnessText } from '../freshness.js';

const asOf = '2026-12-26T03:00:00Z';
const local = new Date(asOf);
const hhmm = `${String(local.getHours()).padStart(2, '0')}:${String(local.getMinutes()).padStart(2, '0')}`;

describe('freshnessText', () => {
  it('롤업이면 롤업 기준과 최대 지연(분 올림)을 보인다', () => {
    expect(freshnessText({ from_rollup: true, data_as_of: asOf }, Date.parse(asOf) + 121_000)).toBe(
      `롤업 기준 ${hhmm}(최대 3분 지연)`,
    );
  });
  it('1분이 안 되면 1분 안, 원본이면 자료 기준', () => {
    expect(freshnessText({ from_rollup: false, data_as_of: asOf }, Date.parse(asOf) + 5_000)).toBe(
      `자료 기준 ${hhmm}(1분 안 지연)`,
    );
  });
  it('모르면 null — 0 지연으로 보이지 않게', () => {
    expect(freshnessText({ from_rollup: true, data_as_of: null }, 0)).toBeNull();
    expect(freshnessText({ from_rollup: true }, 0)).toBeNull();
    expect(freshnessText({ data_as_of: 'not-a-time' }, 0)).toBeNull();
  });
});
