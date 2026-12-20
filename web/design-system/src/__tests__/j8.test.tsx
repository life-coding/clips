/**
 * J8 조각(팝오버·플라이아웃·기간 고르기·필터 알약·히스토그램 축)의 동작 규칙.
 * 네트워크에 붙지 않는다.
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { Flyout, Tabs } from '../Flyout.tsx';
import { PopoverButton } from '../Popover.tsx';
import { FilterPill } from '../QueryBar.tsx';
import { StackedHistogram, tickIndexes } from '../StackedHistogram.tsx';
import { TimeRangePicker, formatSpan } from '../TimeRangePicker.tsx';
import type { TimeRange } from '@web/api-client';

afterEach(cleanup);

describe('Popover', () => {
  it('Esc로 닫고 포커스를 연 버튼으로 돌리며, Esc가 뒤의 처리까지 번지지 않는다', () => {
    const behind = vi.fn();
    globalThis.addEventListener('keydown', behind);
    render(
      <PopoverButton label="열" panelLabel="열 고르기">
        {() => <button type="button">안쪽</button>}
      </PopoverButton>,
    );
    const button = screen.getByRole('button', { name: /열/ });
    act(() => button.click());
    expect(screen.getByRole('dialog', { name: '열 고르기' })).toBeTruthy();
    fireEvent.keyDown(screen.getByRole('button', { name: '안쪽' }), { key: 'Escape' });
    expect(screen.queryByRole('dialog', { name: '열 고르기' })).toBeNull();
    expect(document.activeElement).toBe(button);
    expect(behind).not.toHaveBeenCalled();
    globalThis.removeEventListener('keydown', behind);
  });

  it('바깥을 누르면 닫는다', () => {
    render(
      <>
        <PopoverButton label="정렬" panelLabel="정렬">
          {() => <span>안</span>}
        </PopoverButton>
        <p>바깥</p>
      </>,
    );
    act(() => screen.getByRole('button', { name: /정렬/ }).click());
    fireEvent.mouseDown(screen.getByText('바깥'));
    expect(screen.queryByRole('dialog')).toBeNull();
  });
});

describe('Flyout', () => {
  it('이름 붙은 옆 패널이고 Esc·닫기로 닫힌다', () => {
    const onClose = vi.fn();
    render(
      <Flyout title="문서" label="로그 상세" onClose={onClose}>
        <p>본문</p>
      </Flyout>,
    );
    expect(screen.getByRole('complementary', { name: '로그 상세' })).toBeTruthy();
    fireEvent.keyDown(document.body, { key: 'Escape' });
    act(() => screen.getByRole('button', { name: '닫기' }).click());
    expect(onClose).toHaveBeenCalledTimes(2);
  });

  it('탭은 aria-selected로 알리고 화살표로 옮긴다', () => {
    function Harness() {
      const [tab, setTab] = useState<'a' | 'b'>('a');
      return (
        <Tabs
          label="보기"
          selected={tab}
          onSelect={setTab}
          tabs={[
            { id: 'a', label: '표' },
            { id: 'b', label: 'JSON' },
          ]}
        />
      );
    }
    render(<Harness />);
    fireEvent.keyDown(screen.getByRole('tab', { name: '표' }), { key: 'ArrowRight' });
    expect(screen.getByRole('tab', { name: 'JSON' }).getAttribute('aria-selected')).toBe('true');
  });
});

describe('TimeRangePicker', () => {
  const value: TimeRange = { from: '2026-12-05T00:00:00.000Z', to: '2026-12-05T01:00:00.000Z', field: 'event_time' };

  it('길이를 사람이 읽는 말로 보이고, 자주 쓰는 기간은 지금 기준 절대 시각으로 푼다', () => {
    const onChange = vi.fn();
    render(<TimeRangePicker value={value} onChange={onChange} />);
    expect(screen.getByText('1시간')).toBeTruthy();
    act(() => screen.getByRole('button', { name: '기간 고르기' }).click());
    act(() => screen.getByRole('button', { name: '최근 15분' }).click());
    const next = onChange.mock.calls[0]?.[0] as TimeRange;
    expect(Date.parse(next.to) - Date.parse(next.from)).toBe(900_000);
    // 고르면 닫힌다.
    expect(screen.queryByRole('dialog', { name: '기간' })).toBeNull();
  });

  it('시작이 끝보다 늦으면 알린다', () => {
    render(<TimeRangePicker value={{ ...value, from: value.to, to: value.from }} onChange={() => {}} />);
    expect(screen.getByRole('alert').textContent).toContain('서버가 거절한다');
  });

  it('formatSpan', () => {
    expect(formatSpan(90 * 60_000)).toBe('90분');
    expect(formatSpan(4 * 3_600_000)).toBe('4시간');
    expect(formatSpan(7 * 86_400_000)).toBe('7일');
    expect(formatSpan(0)).toBe('—');
  });
});

describe('FilterPill', () => {
  it('제외·꺼짐 상태를 이름에 싣고, 누르면 동작 메뉴를 연다', () => {
    const flip = vi.fn();
    render(
      <FilterPill
        label="action: deny"
        negated
        disabled
        onRemove={() => {}}
        actions={[{ key: 'flip', label: '포함으로 뒤집기', onSelect: flip }]}
      />,
    );
    act(() => screen.getByRole('button', { name: 'NOT action: deny (꺼짐) 메뉴' }).click());
    act(() => screen.getByRole('button', { name: '포함으로 뒤집기' }).click());
    expect(flip).toHaveBeenCalledTimes(1);
    expect(screen.getByRole('button', { name: 'NOT action: deny 삭제' })).toBeTruthy();
  });
});

describe('StackedHistogram 축', () => {
  it('처음·끝을 포함해 눈금을 고르게 고른다', () => {
    expect(tickIndexes(3)).toEqual([0, 1, 2]);
    expect(tickIndexes(61)).toEqual([0, 12, 24, 36, 48, 60]);
  });

  it('formatTick을 주면 시각 눈금을 그린다', () => {
    const bars = Array.from({ length: 10 }, (_, at) => ({
      startMs: at * 60_000,
      endMs: (at + 1) * 60_000,
      total: at,
      parts: new Map<string, number>(),
    }));
    const { container } = render(
      <StackedHistogram bars={bars} series={[]} formatTime={String} formatTick={(ms) => `t${ms / 60_000}`} formatCount={String} />,
    );
    expect(container.querySelectorAll('.ds-histogram__tick').length).toBe(6);
    expect(container.querySelector('.ds-histogram__ymax')?.textContent).toBe('9');
  });
});
