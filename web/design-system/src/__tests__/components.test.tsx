/**
 * 화면 규칙을 테스트로 고정한다.
 *
 * 특히 두 가지: "데이터 없음"과 0을 섞지 않는다, 로그 값을 HTML로 해석하지 않는다.
 */
import { afterEach, describe, expect, it } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { ApiError } from '@web/api-client';
import type { PipelineSnapshot, SearchMeta, StatsMeta } from '@web/api-client';
import { DataTable } from '../DataTable.tsx';
import { PipelineFlow } from '../PipelineFlow.tsx';
import { ProblemView } from '../ProblemView.tsx';
import { QueryMetaBar } from '../QueryMetaBar.tsx';
import { Skeleton, StatTile } from '../primitives.tsx';
import { StackedHistogram } from '../StackedHistogram.tsx';

afterEach(cleanup);

describe('StatTile', () => {
  it('null은 "데이터 없음"이고 0은 0으로 그린다', () => {
    render(<StatTile label="수신 EPS" value={null} />);
    expect(screen.getByText('데이터 없음')).toBeTruthy();
    cleanup();
    render(<StatTile label="수신 EPS" value="0" />);
    expect(screen.getByText('0')).toBeTruthy();
  });

  it('상태는 기호와 라벨로 함께 알리고, 링크는 앱 안의 해시만 그린다', () => {
    const { container } = render(
      <StatTile label="저장 지연" value="1,200" tone="warning" toneLabel="적체" delta="평균의 3.0배" href="#/search?s=1" />,
    );
    expect(container.querySelector('.ds-tile--warning')).not.toBeNull();
    expect(screen.getByText('적체')).toBeTruthy();
    expect(screen.getByText('평균의 3.0배')).toBeTruthy();
    expect(screen.getByRole('link').getAttribute('href')).toBe('#/search?s=1');
    cleanup();
    render(<StatTile label="x" value="1" href="javascript:alert(1)" tone="critical" />);
    expect(screen.queryByRole('link')).toBeNull();
    // 라벨 없는 상태는 그리지 않는다(색만으로 알리지 않는다).
    expect(document.querySelector('.ds-tile--critical')).toBeNull();
  });
});

describe('Skeleton', () => {
  it('불러오는 중임을 보조 기술에 알리고, 줄 수만큼 자리를 그린다', () => {
    const { container } = render(<Skeleton lines={3} label="결과를 불러오는 중" />);
    expect(screen.getByRole('status').getAttribute('aria-label')).toBe('결과를 불러오는 중');
    expect(container.querySelectorAll('.ds-skeleton__line').length).toBe(3);
  });
});

describe('DataTable', () => {
  it('HTML처럼 보이는 값을 글자로 그린다 (주입되지 않는다)', () => {
    const hostile = '<img src=x onerror=alert(1)>';
    const { container } = render(
      <DataTable
        columns={[{ key: 'signature', label: 'signature' }]}
        rows={[{ key: 'r1', values: { signature: hostile } }]}
        empty={<span>없음</span>}
      />,
    );
    expect(container.querySelector('img')).toBeNull();
    expect(screen.getByText(hostile)).toBeTruthy();
  });

  it('null 칸은 데이터 없음 표시로 그린다', () => {
    const { container } = render(
      <DataTable
        columns={[{ key: 'user', label: 'user', numeric: false }]}
        rows={[{ key: 'r1', values: { user: null } }]}
        empty={<span>없음</span>}
      />,
    );
    expect(container.querySelector('.ds-nodata')).not.toBeNull();
  });

  it('숫자 컬럼은 머리줄과 칸 모두 오른쪽 정렬 클래스를 단다', () => {
    const { container } = render(
      <DataTable
        columns={[{ key: 'n', label: 'n', numeric: true }]}
        rows={[{ key: 'r1', values: { n: 3 } }, { key: 'r2', values: { n: null } }]}
        empty={<span>없음</span>}
      />,
    );
    expect(container.querySelector('th.th--numeric')).not.toBeNull();
    expect(container.querySelectorAll('td.td--numeric').length).toBe(2);
  });

  it('드릴다운 링크는 앱 안의 해시만 그린다', () => {
    render(
      <DataTable
        columns={[{ key: 'a', label: 'a' }]}
        rows={[
          { key: 'r1', values: { a: 'x' } },
          { key: 'r2', values: { a: 'javascript:alert(1)' } },
          { key: 'r3', values: { a: 'none' } },
        ]}
        rowLink={(row) =>
          row.key === 'r3' ? null : { href: String(row.values['a'] === 'x' ? '#/search?s=1' : row.values['a']), label: '검색' }
        }
        empty={<span>없음</span>}
      />,
    );
    const links = screen.getAllByRole('link', { name: '검색' });
    expect(links.map((link) => link.getAttribute('href'))).toEqual(['#/search?s=1']);
  });

  it('행이 없으면 빈 상태를 보여준다', () => {
    render(
      <DataTable columns={[{ key: 'a', label: 'a' }]} rows={[]} empty={<span>결과가 없다</span>} />,
    );
    expect(screen.getByText('결과가 없다')).toBeTruthy();
  });
});

describe('QueryMetaBar', () => {
  const base: SearchMeta = {
    engine: 'lucene',
    engine_default_used: false,
    took_ms: 42,
    scanned_rows: null,
    returned_rows: 10,
    truncated: false,
  };

  it('scanned_rows가 null이면 0이 아니라 "데이터 없음"으로 적는다', () => {
    render(<QueryMetaBar meta={base} />);
    expect(screen.getByText('엔진 Lucene')).toBeTruthy();
    expect(screen.getByText('42 ms')).toBeTruthy();
    // NO_DATA 기호가 스캔 행 자리에 있다.
    expect(screen.getAllByText('—').length).toBeGreaterThan(0);
  });

  it('통계는 롤업 사용 여부를 함께 적고, null은 "알 수 없음"이다', () => {
    const stats: StatsMeta = { ...base, from_rollup: null, rollup_interval: null };
    render(<QueryMetaBar meta={stats} showRollup />);
    expect(screen.getByText('알 수 없음')).toBeTruthy();
    cleanup();
    render(
      <QueryMetaBar
        meta={{ ...base, engine: 'clickhouse', from_rollup: true, rollup_interval: '1h' }}
        showRollup
      />,
    );
    expect(screen.getByText('롤업 1h')).toBeTruthy();
  });
});

describe('ProblemView', () => {
  it('DSL 파싱 오류의 열 위치에 캐럿을 찍는다', () => {
    const error = new ApiError(
      400,
      {
        type: 'urn:problem:data.query.dsl-parse-error',
        title: '검색 DSL을 해석할 수 없다',
        status: 400,
        detail: 'AND 뒤에 조건이 없다',
        errors: [{ reason: '조건이 와야 한다', column: 18 }],
      },
      'req-1',
    );
    const dsl = 'action = deny AND';
    const { container } = render(<ProblemView error={error} dsl={dsl} />);
    const caret = container.querySelector('.ds-problem__caret')?.textContent ?? '';
    expect(caret.split('\n')[0]).toBe(dsl);
    // 1-base 18번째 열 → 앞 17글자(UTF-16)를 보이지 않게 깔고 그 뒤 캐럿(J28 — 폭이 다른 글자도 맞게).
    expect(caret.split('\n')[1]).toBe(`${dsl.slice(0, 17)}^`);
    expect(container.querySelector('.ds-problem__caret-pad')?.textContent).toBe(dsl.slice(0, 17));
    expect(screen.getByText(/18번째 열/)).toBeTruthy();
  });

  it('ApiError가 아닌 오류도 삼키지 않고 보여준다', () => {
    render(<ProblemView error={new Error('연결 실패')} />);
    expect(screen.getByText('연결 실패')).toBeTruthy();
  });
});

describe('PipelineFlow', () => {
  function snapshot(overrides: {
    backpressure: boolean;
    journalStatus: 'ok' | 'unreachable';
  }): PipelineSnapshot {
    return {
      collected_at: '2026-12-01T00:00:00Z',
      window_seconds: 1,
      processes: [
        { process: 'ingest', status: 'ok' },
        { process: 'journal', status: overrides.journalStatus },
        { process: 'store-clickhouse', status: 'ok' },
      ],
      stages: [
        { stage: 'recv', process: 'ingest', eps: 1000 },
        { stage: 'parse', process: 'ingest', eps: 1000 },
        { stage: 'journal_append', process: 'journal', eps: 1000 },
        {
          stage: 'store_insert',
          process: 'store-clickhouse',
          eps: 600,
          queue_depth: 400_000,
          queue_capacity: 1_000_000,
          backpressure: overrides.backpressure,
        },
      ],
      consumers: [
        { stream: 'received', consumer: 'store', lag_records: 400_000, lag_seconds: 12 },
      ],
      resources: [],
    } as unknown as PipelineSnapshot;
  }

  it('수신 단계 p99는 S5 recv_p99_ms를 그리고, 없으면 모른다고 그린다(0이 아니다)', () => {
    const base = snapshot({ backpressure: false, journalStatus: 'ok' });
    const { container, rerender } = render(<PipelineFlow snapshot={{ ...base, latency: { recv_p99_ms: 0.9, parse_p99_ms: 1.8 } }} />);
    const recvLine = () => container.querySelector('.ds-flow__stage')?.textContent ?? '';
    expect(recvLine()).toMatch(/p99 0\.90 ms/);
    rerender(<PipelineFlow snapshot={base} />);
    expect(recvLine()).not.toMatch(/p99 0/);
  });

  it('역압이 걸린 단계를 눈에 띄게 표시한다', () => {
    const { container } = render(
      <PipelineFlow snapshot={snapshot({ backpressure: true, journalStatus: 'ok' })} />,
    );
    expect(container.querySelectorAll('.ds-flow__stage--blocked').length).toBe(1);
    expect(screen.getByText('역압 — 막혔다')).toBeTruthy();
  });

  it('지표를 올리는 프로세스의 수집이 깨지면 그 단계는 데이터 없음이다', () => {
    const { container } = render(
      <PipelineFlow snapshot={snapshot({ backpressure: false, journalStatus: 'unreachable' })} />,
    );
    const noData = container.querySelectorAll('.ds-flow__stage--nodata');
    expect(noData.length).toBe(1);
    expect(screen.getByText(/원천 상태: 연결 실패/)).toBeTruthy();
  });

  it('스냅샷이 없으면 모든 단계가 데이터 없음이다 (마지막 값을 그리지 않는다)', () => {
    const { container } = render(<PipelineFlow snapshot={null} />);
    expect(container.querySelectorAll('.ds-flow__stage--nodata').length).toBe(4);
    expect(screen.getAllByText('데이터 없음').length).toBe(4);
  });
});

describe('QueryMetaBar — 저장소 시간 (store_took_ms)', () => {
  const meta: SearchMeta = {
    engine: 'clickhouse',
    took_ms: 12,
    store_took_ms: null,
    scanned_rows: 10,
    returned_rows: 1,
    truncated: false,
  };

  it('모르면 "—"로, 알면 ms로 그린다 (0과 구분)', () => {
    render(<QueryMetaBar meta={meta} showStoreTime />);
    expect(screen.getByTitle('엔진이 저장소 안의 실행 시간을 주지 않았다 (0이 아니다)').textContent).toContain('—');
    cleanup();
    render(<QueryMetaBar meta={{ ...meta, store_took_ms: 0 }} showStoreTime />);
    expect(screen.getByText('0 ms')).toBeTruthy();
  });
});

describe('StackedHistogram', () => {
  const bars = [
    { startMs: 0, endMs: 60_000, total: 3, parts: new Map([['a', 2], ['b', 1]]) },
    { startMs: 60_000, endMs: 120_000, total: 0, parts: new Map<string, number>() },
    { startMs: 120_000, endMs: 180_000, total: null, parts: new Map<string, number>() },
  ];

  it('막대를 끌면 처음·끝 막대 위치를 알린다', () => {
    const picks: [number, number][] = [];
    render(
      <StackedHistogram
        bars={bars}
        series={[{ key: 'a', label: '<b>a</b>' }, { key: 'b', label: 'b' }]}
        formatTime={(ms) => String(ms)}
        onSelect={(first, last) => picks.push([first, last])}
      />,
    );
    const hits = screen.getAllByTestId('histogram-bar');
    fireEvent.mouseDown(hits[2] as Element);
    fireEvent.mouseEnter(hits[0] as Element);
    fireEvent.mouseUp(hits[0] as Element);
    expect(picks).toEqual([[2, 0]]);
    // 계열 라벨은 글자로 그린다.
    expect(screen.getByText('<b>a</b>')).toBeTruthy();
  });

  it('건수를 모르는 막대는 0과 다르게 알린다', () => {
    const { container } = render(<StackedHistogram bars={bars} series={[]} formatTime={(ms) => String(ms)} />);
    const titles = [...container.querySelectorAll('title')].map((node) => node.textContent ?? '');
    expect(titles[1]).toContain('합계 0');
    expect(titles[2]).toContain('모름');
  });
});
