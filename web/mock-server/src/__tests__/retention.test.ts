/**
 * FX11 원본 보관 기간 목(system.yaml §7): server와 같은 규칙 — 지울 날이 있는 줄이기는 확인이 있어야 하고, 모르는 묶음·범위 밖은 422다.
 */
import { describe, expect, it } from 'vitest';
import { HttpProblem } from '../problems.ts';
import { RetentionStore } from '../retention.ts';

const NOW = Date.parse('2026-12-26T09:00:00Z');

describe('RetentionStore', () => {
  it('묶음마다 설정·실제 일수를 보이고 위협은 설정보다 적다', () => {
    const settings = new RetentionStore().settings(NOW);
    const threat = settings.logs.find((row) => row.group === 'threat');
    expect(threat?.retention_days).toBe(180);
    expect(threat?.retained_days).toBe(30);
    expect(settings.logs.find((row) => row.group === 'raw')?.oldest_day).toBeNull();
  });

  it('지울 날이 있는 줄이기는 확인 없이 409, 확인하면 바뀐다', () => {
    const store = new RetentionStore();
    expect(store.preview({ logs: { traffic: 30 } }, NOW).changes[0]?.delete_days).toBe(15);
    expect(() => store.update({ logs: { traffic: 30 } }, NOW)).toThrow(HttpProblem);
    expect(store.settings(NOW).logs.find((row) => row.group === 'traffic')?.retention_days).toBe(90);
    const after = store.update({ logs: { traffic: 30 }, confirm_delete: true }, NOW);
    expect(after.logs.find((row) => row.group === 'traffic')?.retention_days).toBe(30);
  });

  it('모르는 묶음·범위 밖은 422', () => {
    const store = new RetentionStore();
    try {
      store.preview({ logs: { nope: 30, traffic: 0 } }, NOW);
      expect.unreachable();
    } catch (cause) {
      expect(cause).toBeInstanceOf(HttpProblem);
      expect((cause as HttpProblem).status).toBe(422);
      expect((cause as HttpProblem).items?.map((item) => item.field)).toEqual(['logs.nope', 'logs.traffic']);
    }
  });
});
