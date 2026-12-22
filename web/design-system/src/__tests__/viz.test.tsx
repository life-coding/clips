/**
 * 콘텐츠 위젯 부품(J14): 누르기(드릴다운), 접근성 이름, "데이터 없음"과 0 구분, 로그 값은 글자로만, 진행 중 막대, 비교 불가.
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { CategoryBarChart } from '../viz/CategoryBarChart.tsx';
import { GanttChart, assignLanes } from '../viz/GanttChart.tsx';
import { HeatMatrix, matrixKey } from '../viz/HeatMatrix.tsx';
import { RankTable } from '../viz/RankTable.tsx';
import { StatCompare, changeFor, compactPercent, describeChange, periodChange } from '../viz/StatCompare.tsx';
import { CardMenu } from '../viz/CardMenu.tsx';
import { TimeSeriesChart } from '../viz/TimeSeriesChart.tsx';
import { Sparkline } from '../viz/Sparkline.tsx';
import { EventStrip } from '../viz/EventStrip.tsx';
import { OTHER_COLOR, assignSeriesColors, formatValue, niceTicks } from '../viz/shared.tsx';

afterEach(cleanup);

describe('공통 규칙', () => {
  it('값 서식: null은 대시(0이 아니다), 단위별 짧은 표기', () => {
    expect(formatValue(null)).toBe('–');
    expect(formatValue(0)).toBe('0');
    expect(formatValue(1234)).toBe('1,234');
    expect(formatValue(2_500_000_000, 'bps')).toBe('2.5Gbps');
    expect(formatValue(12.5, 'eps')).toBe('12.5/s');
  });

  it('계열 색은 상위 4개를 키 순서로, 나머지는 기타 색', () => {
    const colors = assignSeriesColors(['deny', 'allow', 'drop', 'reset', 'detect']);
    expect(colors.get('allow')).toBe('var(--series-1)');
    expect(colors.get('deny')).toBe('var(--series-2)');
    expect(colors.get('detect')).toBe(OTHER_COLOR);
  });

  it('눈금은 0부터 최대값을 덮는다', () => {
    const ticks = niceTicks(87);
    expect(ticks[0]).toBe(0);
    expect(ticks.at(-1)).toBeGreaterThanOrEqual(87);
  });
});

describe('기준선 띠·지난주 선·음영·작은 추이 (J15)', () => {
  it('띠·흐린 선·벗어난 점·음영을 그리고, 그림 요약에 평소보다 많음·적음 수와 음영 수를 적는다', () => {
    const { container } = render(
      <TimeSeriesChart
        mode="line"
        bucketsMs={[0, 60_000, 120_000]}
        bucketSpanMs={60_000}
        series={[{ key: 'a', label: 'A', color: 'red', values: [1, 9, 1] }]}
        label="추이"
        bands={[{ low: [0, 0, 0], high: [2, 2, 2] }]}
        ghosts={[{ label: '지난주', values: [1, 1, 1] }]}
        marks={[{ index: 1, value: 9, tone: 'bad', direction: 'above' }]}
        shades={[{ fromMs: 60_000, toMs: 120_000, label: 'dmz' }]}
      />,
    );
    expect(container.querySelectorAll('.ds-viz__band')).toHaveLength(1);
    expect(container.querySelectorAll('.ds-viz__ghost')).toHaveLength(1);
    expect(container.querySelectorAll('.ds-viz__mark--bad')).toHaveLength(1);
    expect(container.querySelector('.ds-viz__shade text')?.textContent).toBe('dmz');
    expect(screen.getByRole('img', { name: /평소보다 많음 1개·적음 0개\. 음영 구간 1개/ })).toBeTruthy();
  });

  it('작은 추이는 값이 모두 없으면 그리지 않는다(빈 칸 — 0선이 아니다)', () => {
    const { container } = render(<Sparkline values={[null, null]} label="추이" />);
    expect(container.querySelector('svg')).toBeNull();
    render(<Sparkline values={[1, 3, null]} label="추이 2" />);
    expect(screen.getByRole('img', { name: '추이 2' })).toBeTruthy();
  });
});

describe('RankTable 행 이동 (J17)', () => {
  it('행 초점에서 ↓ ↑는 옆 행으로 초점을 옮기고 onRowStep에 그 행을 알린다. 끝에서는 멈춘다', () => {
    const onRowStep = vi.fn();
    render(
      <RankTable
        columns={[{ key: 'a', label: 'A' }]}
        rows={[{ key: 'r0', cells: [{ text: 'x' }] }, { key: 'r1', cells: [{ text: 'y' }] }]}
        label="표"
        onCellPick={() => undefined}
        onRowStep={onRowStep}
      />,
    );
    const [first, second] = screen.getAllByRole('row').slice(1);
    first?.focus();
    fireEvent.keyDown(first as HTMLElement, { key: 'ArrowDown' });
    expect(document.activeElement).toBe(second);
    expect(onRowStep).toHaveBeenLastCalledWith('r1');
    fireEvent.keyDown(second as HTMLElement, { key: 'ArrowDown' });
    expect(onRowStep).toHaveBeenCalledTimes(1);
    fireEvent.keyDown(second as HTMLElement, { key: 'ArrowUp' });
    expect(onRowStep).toHaveBeenLastCalledWith('r0');
  });
});

describe('누르기의 뜻 (J16 PickIntent)', () => {
  it('오른쪽 누르기 = 메뉴, Ctrl·가운데 = 새 탭, Shift+F10·메뉴 키 = 메뉴, - = 빼기, i = 옆 패널', () => {
    const onPick = vi.fn();
    render(<HeatMatrix xs={[{ key: 'x1', label: 'X' }]} ys={[{ key: 'y1', label: 'Y' }]} values={new Map([[matrixKey('x1', 'y1'), 3]])} xTitle="x" yTitle="y" label="행렬" onPick={onPick} />);
    const cell = screen.getByRole('button', { name: /Y → X/ });
    fireEvent.contextMenu(cell, { clientX: 10, clientY: 20 });
    expect(onPick).toHaveBeenLastCalledWith('x1', 'y1', expect.objectContaining({ intent: 'menu', x: 10, y: 20 }));
    fireEvent.click(cell, { ctrlKey: true });
    expect(onPick).toHaveBeenLastCalledWith('x1', 'y1', expect.objectContaining({ intent: 'default', newTab: true }));
    fireEvent.keyDown(cell, { key: 'F10', shiftKey: true });
    expect(onPick).toHaveBeenLastCalledWith('x1', 'y1', expect.objectContaining({ intent: 'menu' }));
    fireEvent.keyDown(cell, { key: '-' });
    expect(onPick).toHaveBeenLastCalledWith('x1', 'y1', expect.objectContaining({ intent: 'exclude' }));
    fireEvent.keyDown(cell, { key: 'i' });
    expect(onPick).toHaveBeenLastCalledWith('x1', 'y1', expect.objectContaining({ intent: 'peek' }));
  });
});

describe('TimeSeriesChart', () => {
  const buckets = [0, 60_000, 120_000];

  it('그림 요약을 접근성 이름으로 두고, 누적 막대 조각을 누르면 그 버킷·계열을 넘긴다', () => {
    const onPick = vi.fn();
    const { container } = render(
      <TimeSeriesChart
        mode="stacked"
        bucketsMs={buckets}
        bucketSpanMs={60_000}
        series={[
          { key: 'a', label: 'allow', color: 'var(--series-1)', values: [1, 2, 3] },
          { key: 'd', label: 'deny', color: 'var(--series-2)', values: [3, 0, null] },
        ]}
        label="허용 / 차단"
        onPick={onPick}
      />,
    );
    expect(screen.getByRole('img').getAttribute('aria-label')).toContain('허용 / 차단');
    const bars = container.querySelectorAll('.ds-viz__bar');
    // 0과 null은 막대를 그리지 않는다.
    expect(bars).toHaveLength(4);
    fireEvent.click(bars[1] as Element);
    expect(onPick).toHaveBeenCalledWith(0, 'd', expect.objectContaining({ intent: 'default' }));
    expect(screen.getByText('allow')).toBeTruthy();
  });

  it('선은 null에서 끊긴다(0으로 잇지 않는다)', () => {
    const { container } = render(
      <TimeSeriesChart
        mode="line"
        bucketsMs={[0, 1, 2, 3]}
        bucketSpanMs={1}
        series={[{ key: 'a', label: 'a', color: 'red', values: [1, null, 2, 3] }]}
        label="선"
      />,
    );
    const d = container.querySelector('.ds-viz__line')?.getAttribute('d') ?? '';
    expect(d.match(/M/g)).toHaveLength(2);
  });

  it('거울: 위·아래 이름을 적고 영역을 그린다', () => {
    const { container } = render(
      <TimeSeriesChart
        mode="mirror"
        bucketsMs={buckets}
        bucketSpanMs={60_000}
        series={[
          { key: 'u', label: 'TCP', color: 'var(--series-1)', values: [5, 6, 7], side: 'up' },
          { key: 'd', label: 'TCP', color: 'var(--series-1)', values: [1, 2, 3], side: 'down' },
        ]}
        label="인/아웃바운드"
        upLabel="inbound"
        downLabel="outbound"
      />,
    );
    expect(container.querySelectorAll('.ds-viz__area')).toHaveLength(2);
    expect(screen.getByText(/inbound/)).toBeTruthy();
    expect(screen.getByText(/outbound/)).toBeTruthy();
  });

  it('데이터가 없으면 "데이터 없음"', () => {
    render(<TimeSeriesChart mode="line" bucketsMs={[]} bucketSpanMs={1} series={[]} label="빈" />);
    expect(screen.getByText('데이터 없음')).toBeTruthy();
  });
});

describe('GanttChart', () => {
  const rows = [{ key: 'dmz', label: 'dmz' }];

  it('진행 중 막대는 끝을 열고 "진행 중"을 적는다. 키보드로 누를 수 있다', () => {
    const onPick = vi.fn();
    render(
      <GanttChart
        rows={rows}
        bars={[
          { key: 'a', rowKey: 'dmz', label: 'atk-1', startMs: 1000, endMs: 2000 },
          { key: 'b', rowKey: 'dmz', label: 'atk-2', startMs: 3000, endMs: null },
        ]}
        fromMs={0}
        toMs={4000}
        nowMs={4000}
        label="공격 타임라인"
        onPick={onPick}
      />,
    );
    expect(screen.getByRole('group').getAttribute('aria-label')).toContain('진행 중 1개');
    expect(screen.getByText('진행 중')).toBeTruthy();
    const open = screen.getByRole('button', { name: /atk-2.*진행 중/ });
    fireEvent.keyDown(open, { key: 'Enter' });
    expect(onPick).toHaveBeenCalledWith(expect.objectContaining({ key: 'b' }), expect.objectContaining({ intent: 'default' }));
  });

  it('같은 행에서 겹치는 막대는 줄을 나눈다', () => {
    const lanes = assignLanes(
      [{ key: 'z', label: 'z' }, { key: 'y', label: 'y' }],
      [
        { key: '1', rowKey: 'z', label: '1', startMs: 0, endMs: 10 },
        { key: '2', rowKey: 'z', label: '2', startMs: 5, endMs: null },
        { key: '3', rowKey: 'z', label: '3', startMs: 12, endMs: 15 },
        { key: '4', rowKey: 'y', label: '4', startMs: 0, endMs: 1 },
      ],
      20,
    );
    expect(lanes.laneOf.get('1')).toBe(0);
    expect(lanes.laneOf.get('2')).toBe(1);
    expect(lanes.laneOf.get('3')).toBe(0);
    expect(lanes.laneOf.get('4')).toBe(2);
    expect(lanes.rowStart).toEqual([0, 2, 3]);
  });
});

describe('CategoryBarChart', () => {
  it('범주 단추를 누르면 범주, 조각을 누르면 범주 + 계열', () => {
    const onPick = vi.fn();
    const { container } = render(
      <CategoryBarChart
        categories={[{ key: 'k1', label: 'SQL Injection', values: [3, 2] }]}
        series={[
          { key: 's1', label: 'TCP', color: 'var(--series-1)' },
          { key: 's2', label: 'UDP', color: 'var(--series-2)' },
        ]}
        label="공격 유형"
        onPick={onPick}
      />,
    );
    fireEvent.click(screen.getByRole('button', { name: /SQL Injection: 5 \(TCP 3, UDP 2\)/ }));
    expect(onPick).toHaveBeenLastCalledWith('k1', null, expect.objectContaining({ intent: 'default' }));
    fireEvent.click(container.querySelectorAll('.ds-viz__barseg')[1] as Element);
    expect(onPick).toHaveBeenLastCalledWith('k1', 's2', expect.objectContaining({ intent: 'default' }));
  });
});

describe('사건 띠 (J19)', () => {
  it('줄마다 점(이름에 줄·시각·값), 구간 막대(진행 중 표시)를 누르면 그 구간을, 기간 밖 구간은 그리지 않는다', () => {
    const onPick = vi.fn();
    const onPickSpan = vi.fn();
    render(
      <EventStrip
        lanes={[{ key: '1', label: '방화벽', values: [0, 3, null, 9] }]}
        bucketsMs={[0, 3_600_000, 7_200_000, 10_800_000]}
        bucketSpanMs={3_600_000}
        spans={[
          { key: 'a', fromMs: 3_600_000, toMs: 14_400_000, label: 'dmz', open: true },
          { key: 'b', fromMs: 99_000_000, toMs: 99_500_000, open: false },
        ]}
        spanLaneLabel="공격"
        label="사건 띠"
        onPick={onPick}
        onPickSpan={onPickSpan}
      />,
    );
    const dots = screen.getAllByRole('button', { name: /^방화벽 · / });
    expect(dots).toHaveLength(2);
    fireEvent.click(dots[1] as HTMLElement);
    expect(onPick).toHaveBeenLastCalledWith('1', 3, expect.objectContaining({ intent: 'default' }));
    const spans = screen.getAllByRole('button', { name: /^공격/ });
    expect(spans).toHaveLength(1);
    expect(spans[0]?.getAttribute('aria-label')).toContain('진행 중');
    fireEvent.click(spans[0] as HTMLElement);
    expect(onPickSpan).toHaveBeenLastCalledWith('a', expect.objectContaining({ intent: 'default' }));
  });
});

describe('HeatMatrix 짧은 머리 (J18)', () => {
  it('short가 있으면 머리에 짧은 글자(빈 글자면 비움), 낭독·말풍선은 label', () => {
    render(
      <HeatMatrix
        xs={[{ key: '0', label: '0시', short: '0' }, { key: '1', label: '1시', short: '' }]}
        ys={[{ key: 'm', label: '월' }]}
        values={new Map([[matrixKey('1', 'm'), 4]])}
        xTitle="시"
        yTitle="요일"
        label="히트맵"
      />,
    );
    const headers = screen.getAllByRole('columnheader').slice(1);
    expect(headers.map((header) => header.textContent)).toEqual(['0', '']);
    expect(headers[1]?.getAttribute('aria-label')).toBe('1시');
    expect(screen.getByRole('button', { name: '월 → 1시: 4' })).toBeTruthy();
  });
});

describe('HeatMatrix', () => {
  it('칸에 값을 적고(색만이 아니다), 빈 조합은 비우고, 칸을 누르면 x·y를 넘긴다', () => {
    const onPick = vi.fn();
    render(
      <HeatMatrix
        xs={[{ key: 'x1', label: 'dmz' }, { key: 'x2', label: 'trust' }]}
        ys={[{ key: 'y1', label: 'untrust' }]}
        values={new Map([[matrixKey('x1', 'y1'), 42]])}
        xTitle="dst_zone"
        yTitle="src_zone"
        label="존 간 흐름"
        onPick={onPick}
      />,
    );
    fireEvent.click(screen.getByRole('button', { name: 'untrust → dmz: 42' }));
    expect(onPick).toHaveBeenCalledWith('x1', 'y1', expect.objectContaining({ intent: 'default' }));
    expect(screen.getAllByRole('button')).toHaveLength(1);
  });
});

describe('RankTable', () => {
  it('로그 값은 글자로만(HTML로 해석하지 않는다), 제어문자를 치운다, 새 행 표시, 행을 누른다', () => {
    const onPick = vi.fn();
    const { container } = render(
      <RankTable
        columns={[{ key: 'sig', label: '공격명' }, { key: 'n', label: '건수', numeric: true, bar: true }]}
        rows={[
          { key: '0', cells: [{ text: '<img src=x onerror=alert(1)>' }, { text: '5', value: 5 }], fresh: true },
          { key: '1', cells: [{ text: 'svc-\u0007bell' }, { text: null }] },
        ]}
        label="상위 공격"
        onPick={onPick}
      />,
    );
    expect(container.querySelector('img')).toBeNull();
    expect(screen.getByText('<img src=x onerror=alert(1)>')).toBeTruthy();
    expect(container.textContent).not.toContain('\u0007');
    expect(screen.getByText('새')).toBeTruthy();
    expect(screen.getByText('–')).toBeTruthy();
    const rows = container.querySelectorAll('tbody tr');
    fireEvent.keyDown(rows[1] as Element, { key: 'Enter' });
    expect(onPick).toHaveBeenCalledWith('1');
  });

  it('행이 없으면 빈 상태', () => {
    render(<RankTable columns={[{ key: 'a', label: 'a' }]} rows={[]} label="빈 표" />);
    expect(screen.getByText('행이 없다')).toBeTruthy();
  });
});

describe('StatCompare (SC-R2)', () => {
  it('이전 값이 0이거나 없으면 비교 불가 — 0으로 나누지 않는다', () => {
    expect(periodChange(10, 0)).toBeNull();
    expect(periodChange(10, null)).toBeNull();
    expect(describeChange(periodChange(120, 100), 'count')).toBe('이전 기간 대비 ▲ +20 (+20.0%)');
    expect(describeChange(periodChange(80, 100), 'count')).toBe('이전 기간 대비 ▼ −20 (−20.0%)');
    expect(describeChange(null, 'count')).toBe('이전 기간 대비: 비교 불가');
    // 비율은 %p, 이전 값이 0이어도 차이를 낸다.
    expect(describeChange(changeFor(12.5, 0, 'percent'), 'percent')).toBe('이전 기간 대비 ▲ +12.5%p');
  });

  it('잘린 장비 수는 N+', () => {
    render(<StatCompare caption="대" value={1000} atLeast />);
    expect(screen.getByText('1,000+')).toBeTruthy();
  });

  it('0이 아니면 경고(라벨 함께), 값 없음은 "데이터 없음"', () => {
    render(<StatCompare caption="건 · 지난 24h" value={3} previous={0} warnWhenNonzero />);
    expect(screen.getByText('주의')).toBeTruthy();
    expect(screen.getByText('이전 기간 대비: 비교 불가')).toBeTruthy();
    cleanup();
    render(<StatCompare caption="건 · 지난 24h" value={null} warnWhenNonzero />);
    expect(screen.getByText('데이터 없음')).toBeTruthy();
    expect(screen.queryByText('주의')).toBeNull();
  });

  it('J35 스플렁크형: 큰 값 옆 증감 칩(색 = 좋고 나쁨) + 비교 기준 한 단어, 단위·기간·자세한 증감은 ⓘ 안', () => {
    const { container } = render(
      <StatCompare
        caption="건 · 지난 24h"
        value={150}
        delta={{ text: '지난주 같은 시각 대비 ▲ +50 (+50.0%)', tone: 'bad', spoken: '지난주 같은 시각보다 많음 — 나쁨', arrow: '▲', amount: '50.0%', basis: '지난주 대비' }}
        spark={[1, 2, 3]}
      />,
    );
    const chip = container.querySelector('.ds-stat__chip--bad');
    expect(chip?.textContent).toContain('▲ 50.0%');
    expect(screen.getByText('지난주 대비')).toBeTruthy();
    // 보조 글씨는 ⓘ 설명(role=tooltip) 안에만 있다.
    const tip = screen.getByRole('tooltip', { hidden: true });
    expect(tip.textContent).toContain('건 · 지난 24h');
    expect(tip.textContent).toContain('지난주 같은 시각 대비 ▲ +50 (+50.0%)');
    expect(container.querySelector('.ds-spark--fluid')).toBeTruthy();
  });

  it('좋고 나쁨이 없는 이전 기간 비교는 무채색 칩, 100% 넘는 비율은 정수', () => {
    const { container } = render(<StatCompare caption="건" value={120} previous={100} />);
    expect(container.querySelector('.ds-stat__chip--neutral')?.textContent).toContain('▲ 20.0%');
    expect(compactPercent(1234.5)).toBe('1,235%');
    expect(compactPercent(-12.34)).toBe('12.3%');
  });
});

describe('CardMenu', () => {
  it('⋯를 누르면 항목이 열리고, 고르면 닫히며 동작한다. Esc로도 닫힌다', () => {
    const onSelect = vi.fn();
    render(<CardMenu label="상위 공격 메뉴" items={[{ key: 'table', label: '표로 보기', onSelect }]} />);
    const button = screen.getByRole('button', { name: '상위 공격 메뉴' });
    fireEvent.click(button);
    expect(button.getAttribute('aria-expanded')).toBe('true');
    fireEvent.click(screen.getByRole('menuitem', { name: '표로 보기' }));
    expect(onSelect).toHaveBeenCalled();
    expect(screen.queryByRole('menu')).toBeNull();
    fireEvent.click(button);
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(screen.queryByRole('menu')).toBeNull();
  });
});
