/**
 * 텔레메트리 줄과 추이선(J7): 끊기면 값을 지우고, 경고만 색을 입히고, null에서 선을 끊는다.
 */
import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { emptyHistory } from '@web/api-client';
import { sparkSegments } from '../shell/Sparkline.tsx';
import { TelemetryStrip, telemetryItems } from '../shell/TelemetryStrip.tsx';
import type { Live } from '../shell/useLive.ts';
import { BLOCKED_SNAPSHOT, SNAPSHOT } from '../../../poc-console/src/__tests__/fixtures.ts';

function live(overrides: Partial<Live>): Live {
  return { snapshot: null, state: 'live', history: emptyHistory(), signals: [], pending: false, ...overrides };
}

describe('sparkSegments', () => {
  it('null에서 선을 끊어 조각을 나눈다', () => {
    expect(sparkSegments([1, 2, null, 3, 4], 40, 10)).toHaveLength(2);
  });

  it('값이 없으면 조각이 없고, 모두 같은 값이면 아래쪽 수평선이다', () => {
    expect(sparkSegments([null, null], 40, 10)).toEqual([]);
    const [flat] = sparkSegments([5, 5, 5], 40, 10);
    expect(flat).toBe('0.0,7.0 20.0,7.0 40.0,7.0');
  });
});

describe('TelemetryStrip', () => {
  it('실시간이면 스트림이 good이고 수신 값을 보인다', () => {
    const items = telemetryItems(live({ snapshot: SNAPSHOT }));
    expect(items.find((item) => item.key === 'stream')?.tone).toBe('good');
    expect(items.find((item) => item.key === 'recv')?.value).not.toMatch(/^—/);
  });

  it('끊기면 스트림이 critical이고 값은 "데이터 없음"으로 바뀐다(마지막 값을 남기지 않는다)', () => {
    const items = telemetryItems(live({ snapshot: null, state: 'disconnected' }));
    expect(items.find((item) => item.key === 'stream')).toMatchObject({ tone: 'critical', value: '끊김' });
    const recv = telemetryItems(live({ snapshot: SNAPSHOT })).find((item) => item.key === 'recv')?.value;
    expect(items.find((item) => item.key === 'recv')?.value).not.toBe(recv);
  });

  it('첫 판단 전에는 이상 신호가 "확인 중"이다(0건 = 정상으로 보이지 않게)', () => {
    render(<TelemetryStrip live={live({ state: 'connecting', pending: true })} />);
    const region = screen.getByRole('region', { name: '파이프라인 요약' });
    expect(region.textContent).toMatch(/확인 중/);
  });

  it('이상 신호가 있으면 그 칸만 상태 색(data-tone)을 갖는다', () => {
    const signals = [{ key: 'a', tone: 'critical' as const, title: '역압', detail: '' }];
    const { container } = render(<TelemetryStrip live={live({ snapshot: BLOCKED_SNAPSHOT, signals })} />);
    const toned = [...container.querySelectorAll('[data-tone]')].filter((el) => el.getAttribute('data-tone') !== 'neutral');
    expect(toned.map((el) => el.getAttribute('data-tone'))).toContain('critical');
  });
});
