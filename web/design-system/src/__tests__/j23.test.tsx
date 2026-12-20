/**
 * J23: 시계열 십자선 맞추기(같은 공급자 아래 다른 그림의 같은 시각에 옅은 선)·끌어서 구간 고르기(onRange, 같은 칸 놓기 = 누르기).
 */
import { act, cleanup, fireEvent, render } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { CrosshairProvider, bucketOf } from '../viz/crosshair.tsx';
import { TimeSeriesChart } from '../viz/TimeSeriesChart.tsx';

afterEach(cleanup);

const MIN = 60_000;

function chart(label: string, bucketsMs: number[], span: number, extra: Partial<Parameters<typeof TimeSeriesChart>[0]> = {}) {
  return (
    <TimeSeriesChart
      mode="line"
      bucketsMs={bucketsMs}
      bucketSpanMs={span}
      series={[{ key: 'a', label: 'A', color: 'red', values: bucketsMs.map((_, at) => at + 1) }]}
      label={label}
      {...extra}
    />
  );
}

describe('십자선 맞추기', () => {
  it('시각이 든 버킷(이분 탐색), 없으면 -1', () => {
    expect(bucketOf([0, MIN, 2 * MIN], MIN, MIN + 5)).toBe(1);
    expect(bucketOf([0, MIN, 2 * MIN], MIN, 3 * MIN)).toBe(-1);
    expect(bucketOf([], MIN, 0)).toBe(-1);
  });

  it('한 그림에 올리면 다른 그림(버킷 폭이 달라도)이 같은 시각 버킷에 메아리 선, 떠나면 지운다. 공급자 밖이면 없다', () => {
    const { container } = render(
      <CrosshairProvider>
        <div data-testid="a">{chart('위', [0, MIN, 2 * MIN, 3 * MIN], MIN)}</div>
        <div data-testid="b">{chart('아래', [0, 2 * MIN], 2 * MIN)}</div>
      </CrosshairProvider>,
    );
    const [top, bottom] = [...container.querySelectorAll('[data-testid="a"], [data-testid="b"]')] as HTMLElement[];
    const hits = top!.querySelectorAll('.ds-viz__hit');
    fireEvent.mouseMove(hits[3] as Element);
    // 위 그림은 자기 십자선, 아래 그림은 3분이 든 두 번째 버킷(2~4분)에 메아리.
    expect(top!.querySelector('[data-testid="crosshair-echo"]')).toBeNull();
    const echo = bottom!.querySelector('[data-testid="crosshair-echo"]');
    expect(echo).not.toBeNull();
    const bottomHits = bottom!.querySelectorAll('.ds-viz__hit');
    const second = Number((bottomHits[1] as Element).getAttribute('x')) + Number((bottomHits[1] as Element).getAttribute('width')) / 2;
    expect(Number(echo!.getAttribute('x1'))).toBeCloseTo(second);
    fireEvent.mouseLeave(top!.querySelector('svg') as Element);
    expect(bottom!.querySelector('[data-testid="crosshair-echo"]')).toBeNull();
    cleanup();
    const alone = render(<>{chart('혼자', [0, MIN], MIN)}{chart('혼자2', [0, MIN], MIN)}</>);
    fireEvent.mouseMove(alone.container.querySelectorAll('.ds-viz__hit')[1] as Element);
    expect(alone.container.querySelector('[data-testid="crosshair-echo"]')).toBeNull();
  });
});

describe('끌어서 고르기', () => {
  it('누른 칸에서 다른 칸까지 끌면 onRange(작은, 큰) — 누르기는 부르지 않는다. 같은 칸에서 놓으면 누르기만', () => {
    const onRange = vi.fn();
    const onPick = vi.fn();
    const { container } = render(chart('끌기', [0, MIN, 2 * MIN, 3 * MIN], MIN, { onRange, onPick }));
    const hits = container.querySelectorAll('.ds-viz__hit');
    fireEvent.mouseDown(hits[3] as Element, { button: 0 });
    fireEvent.mouseMove(hits[1] as Element);
    expect(container.querySelector('[data-testid="chart-brush"]')).not.toBeNull();
    act(() => {
      fireEvent.mouseUp(hits[1] as Element);
    });
    fireEvent.click(hits[1] as Element);
    expect(onRange).toHaveBeenCalledWith(1, 3);
    expect(onPick).not.toHaveBeenCalled();
    expect(container.querySelector('[data-testid="chart-brush"]')).toBeNull();
    fireEvent.mouseDown(hits[2] as Element, { button: 0 });
    act(() => {
      fireEvent.mouseUp(hits[2] as Element);
    });
    fireEvent.click(hits[2] as Element);
    expect(onRange).toHaveBeenCalledTimes(1);
    expect(onPick).toHaveBeenCalledTimes(1);
    // Ctrl 누르기는 끌기를 시작하지 않는다(새 탭 뜻).
    fireEvent.mouseDown(hits[0] as Element, { button: 0, ctrlKey: true });
    fireEvent.mouseMove(hits[2] as Element);
    expect(container.querySelector('[data-testid="chart-brush"]')).toBeNull();
  });
});
