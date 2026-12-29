/**
 * 화면 규칙을 테스트로 고정한다.
 *
 * 특히 두 가지: "데이터 없음"과 0을 섞지 않는다, 로그 값을 HTML로 해석하지 않는다.
 */
import { useEffect, useMemo } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { ApiError } from '@web/api-client';
import type { PipelineSnapshot, SearchMeta, StatsMeta } from '@web/api-client';
import { DataTable } from '../DataTable.tsx';
import { useTableColumns } from '../useTableColumns.tsx';
import { PipelineFlow } from '../PipelineFlow.tsx';
import { ProblemView } from '../ProblemView.tsx';
import { QueryMetaBar } from '../QueryMetaBar.tsx';
import { Skeleton, StatTile } from '../primitives.tsx';
import { StackedHistogram } from '../StackedHistogram.tsx';
import { StatCompare } from '../viz/StatCompare.tsx';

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

describe('StatTile — 상태 요약 타일 (2026-12-27)', () => {
  it('accent는 라벨 앞 점과 색 표시를 붙이고, none은 색 없이 글자 모양만 맞춘다', () => {
    const { container } = render(<StatTile kpi accent="good" label="수신 중" value="2" />);
    expect(container.querySelector('.ds-tile--accent-good .ds-tile__dot')).not.toBeNull();
    cleanup();
    const plain = render(<StatTile kpi accent="none" label="미등록 출발지" value="3" />);
    expect(plain.container.querySelector('.ds-tile--accent-none')).not.toBeNull();
    expect(plain.container.querySelector('.ds-tile__dot')).toBeNull();
  });

  it('onActivate가 있으면 타일이 단추다: 누르면 부르고, pressed를 알리고, 설명은 툴팁이 된다(단추 안에 다른 단추를 두지 않는다)', () => {
    const onActivate = vi.fn();
    render(<StatTile kpi accent="warning" label="끊김" value="1" delta="dc-ddos-01 · 2시간 전부터" hint="끊긴 장비로 거른다" pressed onActivate={onActivate} />);
    const tile = screen.getByRole('button', { name: /끊김/ });
    expect(tile.getAttribute('aria-pressed')).toBe('true');
    expect(tile.getAttribute('title')).toBe('끊긴 장비로 거른다');
    expect(within(tile).queryByRole('button')).toBeNull();
    expect(within(tile).getByText('dc-ddos-01 · 2시간 전부터')).toBeTruthy();
    fireEvent.click(tile);
    expect(onActivate).toHaveBeenCalledTimes(1);
  });

  it('trend는 타일 바탕에 면 그래프를 깔고, 마우스를 올리면 그 자리의 시각·값을 머리 오른쪽에 보인다', () => {
    const trend = { values: [10, 20, 40, 30], startMs: Date.UTC(2026, 11, 27, 0, 0), stepMs: 60_000, unit: '건/분', period: '최근 1시간' };
    const { container } = render(<StatTile kpi accent="good" label="수신 중" value="2 / 4대" trend={trend} />);
    const tile = container.querySelector('.ds-tile--trend') as HTMLElement;
    expect(tile.querySelector('svg.ds-tile__trend')).not.toBeNull();
    expect(tile.querySelector('.ds-tile__period')?.textContent).toBe('최근 1시간');
    // 타일 너비 200에서 가로 150 자리 = 넷 중 마지막 구간.
    tile.getBoundingClientRect = () => ({ left: 0, top: 0, width: 200, height: 90, right: 200, bottom: 90, x: 0, y: 0, toJSON: () => ({}) });
    fireEvent.mouseMove(tile, { clientX: 150 });
    expect(tile.querySelector('.ds-tile__period')?.textContent).toMatch(/^\d{2}:\d{2} · 30건\/분$/);
    expect(tile.querySelector('.ds-tile__trendmark')).not.toBeNull();
    fireEvent.mouseLeave(tile);
    expect(tile.querySelector('.ds-tile__period')?.textContent).toBe('최근 1시간');
  });

  it('값을 모르거나 점이 하나뿐이면 추이를 그리지 않는다', () => {
    const trend = { values: [10, 20], startMs: 0, stepMs: 60_000, unit: '건/분', period: '최근 1시간' };
    const missing = render(<StatTile kpi label="수신 중" value={null} trend={trend} />);
    expect(missing.container.querySelector('.ds-tile__trend')).toBeNull();
    cleanup();
    const single = render(<StatTile kpi label="수신 중" value="2" trend={{ ...trend, values: [10] }} />);
    expect(single.container.querySelector('.ds-tile__trend')).toBeNull();
  });
});

describe('DataTable — 열 너비·고정 (2026-12-29)', () => {
  function Harness() {
    const cols = useTableColumns('test.grid', [
      { key: 'name', label: '이름' },
      { key: 'count', label: '건수', numeric: true },
    ]);
    return (
      <DataTable
        columns={cols.columns}
        rows={[{ key: 'a', values: { name: 'a', count: 1 } }]}
        empty={<span>없음</span>}
        sort={cols.sort}
        onSortChange={cols.onSortChange}
        control={cols.control}
      />
    );
  }

  it('너비 손잡이를 끌면 그 열의 너비가 정해지고(가장 좁은 너비 아래로는 안 간다), 두 번 누르면 내용에 맞춘 너비로 돌아간다', () => {
    globalThis.localStorage?.removeItem?.('clips.table.test.grid');
    render(<Harness />);
    const handle = screen.getByRole('separator', { name: '이름 열 너비 조절' });
    const head = screen.getByRole('columnheader', { name: /이름/ });
    Object.defineProperty(head, 'offsetWidth', { configurable: true, value: 120 });
    // jsdom에는 PointerEvent가 없어 좌표가 실리지 않는다. 같은 이름의 MouseEvent로 좌표를 싣는다.
    const pointer = (type: string, clientX: number): void => {
      act(() => {
        handle.dispatchEvent(new MouseEvent(type, { clientX, bubbles: true, cancelable: true }));
      });
    };
    pointer('pointerdown', 100);
    pointer('pointermove', 160);
    expect(head.style.width).toBe('180px');
    pointer('pointermove', -400);
    expect(head.style.width).toBe('64px');
    pointer('pointerup', -400);
    fireEvent.doubleClick(handle);
    expect(head.style.width).toBe('');
  });

  it('왼쪽에 고정하면 그 열이 맨 앞으로 오고 고정 표시가 붙는다. 열 메뉴에는 "열 설정" 톱니가 하던 일(열 보이기)이 있다', () => {
    globalThis.localStorage?.removeItem?.('clips.table.test.grid');
    render(<Harness />);
    fireEvent.click(screen.getByRole('button', { name: '건수 열 메뉴' }));
    const menu = within(screen.getByRole('dialog', { name: '건수 열 메뉴' }));
    expect(menu.getByLabelText('이름')).toBeTruthy();
    fireEvent.click(menu.getByRole('button', { name: '왼쪽에 고정' }));
    const heads = screen.getAllByRole('columnheader');
    expect(heads[0]?.textContent).toContain('건수');
    expect(heads[0]?.className).toContain('ds-table__pinned');
    // 무엇을 눌러도 메뉴는 열린 채다(고정·정렬·기본값). 켜진 것은 눌린 모양이 된다.
    expect(menu.getByRole('button', { name: '왼쪽에 고정' }).getAttribute('aria-pressed')).toBe('true');
    fireEvent.click(menu.getByRole('button', { name: '내림차순 정렬' }));
    expect(menu.getByRole('button', { name: '내림차순 정렬' }).getAttribute('aria-pressed')).toBe('true');
    fireEvent.click(menu.getByRole('button', { name: '기본값' }));
    expect(screen.queryByRole('dialog', { name: '건수 열 메뉴' })).not.toBeNull();
    // 닫는 길: 머리의 ⋮를 다시 누른다(바깥 누름·Esc도 닫는다).
    fireEvent.mouseDown(screen.getByRole('button', { name: '건수 열 메뉴' }));
    fireEvent.click(screen.getByRole('button', { name: '건수 열 메뉴' }));
    expect(screen.queryByRole('dialog', { name: '건수 열 메뉴' })).toBeNull();
  });
});

describe('열 메뉴 — 값이 많은 열의 거르기 (2026-12-29)', () => {
  function Many() {
    const cols = useTableColumns('test.many', [{ key: 'ip', label: '출발지' }]);
    // 40가지 값: 10.0.0.1은 5건, 나머지는 1건씩.
    const rows = [
      ...Array.from({ length: 5 }, (_, at) => ({ key: `top${at}`, values: { ip: '10.0.0.1' } })),
      ...Array.from({ length: 39 }, (_, at) => ({ key: `r${at}`, values: { ip: `172.16.0.${at + 1}` } })),
    ];
    return <DataTable columns={cols.columns} rows={rows} empty={<span>없음</span>} control={cols.control} label="많은 값" />;
  }

  it('목록은 길어지지 않는다: 많이 나온 값부터 몇 개만 보이고, 찾는 칸으로 좁히거나 넣은 글자로 한 번에 거른다', () => {
    globalThis.localStorage?.removeItem?.('clips.table.test.many');
    render(<Many />);
    fireEvent.click(screen.getByRole('button', { name: '출발지 열 메뉴' }));
    const menu = within(screen.getByRole('dialog', { name: '출발지 열 메뉴' }));
    // 40가지 가운데 여섯 줄만, 많이 나온 값이 먼저. 나머지는 몇 가지인지 알린다.
    const boxes = (): HTMLElement[] => menu.getAllByRole('checkbox').filter((box) => box.closest('.ds-colmenu__check--current') === null && box.closest('label')?.querySelector('.ds-colmenu__count') !== null);
    expect(boxes()).toHaveLength(6);
    expect(boxes()[0]?.closest('label')?.textContent).toContain('10.0.0.1');
    expect(menu.getByText(/외 34가지/)).toBeTruthy();
    // 찾는 칸으로 좁힌다.
    fireEvent.change(menu.getByLabelText('출발지 값 찾기'), { target: { value: '172.16.0.39' } });
    expect(boxes()).toHaveLength(1);
    fireEvent.click(boxes()[0] as HTMLElement);
    expect(screen.getByRole('table', { name: '많은 값' }).querySelectorAll('tbody tr').length).toBe(1);
    // 넣은 글자가 들어 있는 행 전부로 거른다(값을 하나하나 고르지 않아도 된다).
    fireEvent.change(menu.getByLabelText('출발지 값 찾기'), { target: { value: '172.16.0.1' } });
    fireEvent.click(menu.getByRole('button', { name: /가 들어 있는 행 모두/ }));
    // 172.16.0.1, .10~.19 = 11행
    expect(screen.getByRole('table', { name: '많은 값' }).querySelectorAll('tbody tr').length).toBe(11);
  });
});

describe('DataTable — 정렬 표시 (2026-12-27)', () => {
  it('정렬 중인 열만 방향(▲·▼)을 알린다. 정렬하지 않은 열에 늘 보이는 ⇅는 없다', () => {
    const columns = [
      { key: 'name', label: '이름' },
      { key: 'count', label: '건수', numeric: true },
    ];
    const rows = [{ key: 'a', values: { name: 'a', count: 1 } }];
    const { container, rerender } = render(<DataTable columns={columns} rows={rows} empty={<span>없음</span>} sort={null} onSortChange={() => undefined} />);
    expect(container.textContent).not.toContain('⇅');
    expect(container.querySelectorAll('th[aria-sort]').length).toBe(0);
    rerender(<DataTable columns={columns} rows={rows} empty={<span>없음</span>} sort={{ key: 'count', dir: 'desc' }} onSortChange={() => undefined} />);
    const sorted = container.querySelector('th[aria-sort="descending"]');
    expect(sorted?.textContent).toContain('건수');
    expect(sorted?.querySelector('.ds-table__sortmark')?.textContent).toBe('▼');
    expect(container.querySelectorAll('th[aria-sort]').length).toBe(1);
  });
});

describe('DataTable — 정렬용 값·서버 정렬·바뀌는 열 (2026-12-29 모든 화면 적용)', () => {
  const names = (container: HTMLElement): string[] => [...container.querySelectorAll('tbody tr')].map((row) => row.querySelector('td')?.textContent ?? '');

  it('`sortBy`가 있으면 칸의 글(1,234 · 심각)이 아니라 그 값으로 정렬한다', () => {
    const columns = [
      { key: 'name', label: '이름' },
      { key: 'events', label: '건수', numeric: true, sortBy: 'events_raw' },
    ];
    const rows = [
      { key: 'a', values: { name: 'a', events: '1,234', events_raw: 1234 } },
      { key: 'b', values: { name: 'b', events: '987', events_raw: 987 } },
      { key: 'c', values: { name: 'c', events: '10,000', events_raw: 10_000 } },
    ];
    const { container } = render(<DataTable columns={columns} rows={rows} empty={<span>없음</span>} sort={{ key: 'events', dir: 'asc' }} onSortChange={() => undefined} />);
    expect(names(container)).toEqual(['b', 'a', 'c']);
  });

  it('묶은 열로 정렬하면 묶음도 그 차례다(`sortBy` 순위 — 심각 묶음이 먼저)', () => {
    globalThis.localStorage?.removeItem?.('clips.table.test.groupsort');
    function Grouped() {
      const cols = useTableColumns('test.groupsort', [{ key: 'sev', label: '심각도', sortBy: 'rank' }], { groupable: true });
      useEffect(() => cols.control.setGroupBy('sev'), []); // eslint-disable-line react-hooks/exhaustive-deps
      const rows = [
        { key: 'a', values: { sev: '낮음', rank: 2 } },
        { key: 'b', values: { sev: '심각', rank: 5 } },
        { key: 'c', values: { sev: '중간', rank: 3 } },
      ];
      return <DataTable columns={cols.columns} rows={rows} empty={<span>없음</span>} sort={{ key: 'sev', dir: 'desc' }} onSortChange={() => undefined} control={cols.control} />;
    }
    const { container } = render(<Grouped />);
    expect([...container.querySelectorAll('.ds-table__group')].map((row) => row.textContent?.replace(/\d+$/, ''))).toEqual(['심각', '중간', '낮음']);
  });

  it('`manualSort`면 받은 차례 그대로 그리고 정렬 표시만 한다(서버가 정렬한 한 쪽을 다시 섞지 않는다)', () => {
    const columns = [{ key: 'name', label: '이름' }];
    const rows = [
      { key: 'b', values: { name: 'b' } },
      { key: 'a', values: { name: 'a' } },
    ];
    const { container } = render(<DataTable columns={columns} rows={rows} empty={<span>없음</span>} sort={{ key: 'name', dir: 'asc' }} onSortChange={() => undefined} manualSort className="extra" />);
    expect(names(container)).toEqual(['b', 'a']);
    expect(container.querySelector('th[aria-sort="ascending"]')).not.toBeNull();
    expect(container.querySelector('table')?.className).toContain('extra');
  });

  it('열이 바뀌는 표(통계 결과): 나중에 생긴 열도 보이고, 옮길 수 있고, 메뉴의 안내 한 줄이 열 보이기 아래 보인다', () => {
    globalThis.localStorage?.removeItem?.('clips.table.test.dynamic');
    function Dynamic({ keys }: { readonly keys: readonly string[] }) {
      const all = useMemo(() => keys.map((key) => ({ key, label: key })), [keys]);
      const cols = useTableColumns('test.dynamic', all);
      const control = { ...cols.control, columnsNote: '더하기는 왼쪽에서' };
      return <DataTable columns={cols.columns} rows={[{ key: 'r', values: Object.fromEntries(keys.map((key) => [key, key])) }]} empty={<span>없음</span>} control={control} />;
    }
    const { rerender } = render(<Dynamic keys={['a', 'b']} />);
    rerender(<Dynamic keys={['a', 'b', 'c']} />);
    expect(screen.getAllByRole('columnheader').map((head) => head.textContent?.replace('⋮', ''))).toEqual(['a', 'b', 'c']);
    fireEvent.click(screen.getByRole('button', { name: 'c 열 메뉴' }));
    const menu = within(screen.getByRole('dialog', { name: 'c 열 메뉴' }));
    fireEvent.click(menu.getByRole('button', { name: '앞으로 옮기기' }));
    expect(screen.getAllByRole('columnheader').map((head) => head.textContent?.replace('⋮', ''))).toEqual(['a', 'c', 'b']);
    expect(menu.getByText('더하기는 왼쪽에서')).toBeTruthy();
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

describe('DataTable 행 고르기 (J38)', () => {
  const columns = [{ key: 'name', label: '이름' }];
  const rows = ['a', 'b', 'c'].map((key) => ({ key, values: { name: `행 ${key}` } }));
  const rowOf = (text: string): HTMLElement => screen.getByText(text).closest('tr') as HTMLElement;

  it('한 번 누르면 고르고, 행 안의 체크박스·단추는 고르기가 아니다. 고른 행은 aria-current', () => {
    const onRowSelect = vi.fn();
    const { rerender } = render(
      <DataTable
        label="표"
        columns={columns}
        rows={rows}
        empty={null}
        onRowSelect={(row) => onRowSelect(row.key)}
        selection={{ selected: new Set(), onChange: () => undefined }}
        rowActions={(row) => <button type="button">{row.key} 동작</button>}
      />,
    );
    fireEvent.click(rowOf('행 b'));
    expect(onRowSelect).toHaveBeenLastCalledWith('b');
    fireEvent.click(screen.getByRole('checkbox', { name: 'a 고르기' }));
    fireEvent.click(screen.getByRole('button', { name: 'c 동작' }));
    expect(onRowSelect).toHaveBeenCalledTimes(1);
    rerender(<DataTable label="표" columns={columns} rows={rows} empty={null} selectedKey="b" onRowSelect={(row) => onRowSelect(row.key)} />);
    expect(rowOf('행 b').getAttribute('aria-current')).toBe('true');
    expect(rowOf('행 a').getAttribute('aria-current')).toBeNull();
    // 탭 자리는 하나(고른 행).
    expect(within(screen.getByRole('table', { name: '표' })).getAllByRole('row').filter((row) => row.tabIndex === 0)).toEqual([rowOf('행 b')]);
  });

  it('Enter·Space = 고르기, ↑↓ = 옮기기 — 고른 행이 있으면 고르기도 따라간다', () => {
    const onRowSelect = vi.fn();
    const { rerender } = render(<DataTable columns={columns} rows={rows} empty={null} onRowSelect={(row) => onRowSelect(row.key)} />);
    const first = rowOf('행 a');
    first.focus();
    fireEvent.keyDown(first, { key: 'ArrowDown' });
    expect(document.activeElement).toBe(rowOf('행 b'));
    // 아무것도 고르지 않았으면 포커스만 옮긴다.
    expect(onRowSelect).not.toHaveBeenCalled();
    fireEvent.keyDown(rowOf('행 b'), { key: 'Enter' });
    expect(onRowSelect).toHaveBeenLastCalledWith('b');
    rerender(<DataTable columns={columns} rows={rows} empty={null} selectedKey="b" onRowSelect={(row) => onRowSelect(row.key)} />);
    fireEvent.keyDown(rowOf('행 b'), { key: 'ArrowDown' });
    expect(onRowSelect).toHaveBeenLastCalledWith('c');
    expect(document.activeElement).toBe(rowOf('행 c'));
    fireEvent.keyDown(rowOf('행 c'), { key: 'ArrowDown' });
    // 끝에서는 그대로다.
    expect(onRowSelect).toHaveBeenCalledTimes(2);
    fireEvent.keyDown(rowOf('행 a'), { key: ' ' });
    expect(onRowSelect).toHaveBeenLastCalledWith('a');
  });

  it('onRowSelect가 없으면 행은 포커스를 받지 않는다(읽기 표)', () => {
    render(<DataTable columns={columns} rows={rows} empty={null} />);
    expect(rowOf('행 a').getAttribute('tabindex')).toBeNull();
  });
});

describe('StatCompare ⓘ (J38)', () => {
  it('help={false}면 타일에 ⓘ를 그리지 않는다(카드 머리 ⓘ 하나로 합친다)', () => {
    const { rerender } = render(<StatCompare caption="건 · 지난 24h" value={12} previous={10} />);
    expect(screen.getByRole('button', { name: '지표 자세히' })).toBeTruthy();
    rerender(<StatCompare caption="건 · 지난 24h" value={12} previous={10} help={false} />);
    expect(screen.queryByRole('button', { name: '지표 자세히' })).toBeNull();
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
