import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import type { Catalog, Scenario } from '../api.ts';
import { CountersCard } from '../screens/CountersCard.tsx';

type CounterModule = NonNullable<Catalog['counter_modules']>[number];

const modules: CounterModule[] = [
  { key: 'Attack_Start', device_type: 'DDOS', module_id: 3170, attack: true },
  { key: 'Attack_End', device_type: 'DDOS', module_id: 3171, attack: true },
  { key: 'bridgePort', device_type: 'DDOS', module_id: 3014, attack: false },
  { key: 'stat_interface', device_type: 'NGFW', module_id: 2503, attack: false },
];

const base: Scenario = {
  format_version: 1, name: 's',
  targets: [{ name: 'a', protocol: 'udp', host: '127.0.0.1', port: 5514 }],
  mix: [{ template: 'builtin:traffic_allow', weight: 1 }],
  rate: { mode: 'constant', eps: 10 },
};

function renderCard(s: Scenario) {
  const update = vi.fn<(p: Partial<Scenario>) => void>();
  render(<CountersCard s={s} update={update} modules={modules} targetNames={['a']} />);
  return update;
}

describe('카운터 카드 (B6)', () => {
  it('켜면 빈 counters(전부 기본값), 끄면 null', () => {
    const update = renderCard(base);
    fireEvent.click(screen.getByLabelText('카운터 켜기'));
    expect(update).toHaveBeenCalledWith({ counters: {} });
  });

  it('모듈 하나를 끄면 나머지 목록을, 공격 모듈을 끄면 공격 넣기를 막는다', () => {
    const update = renderCard({ ...base, counters: {} });
    fireEvent.click(screen.getByRole('checkbox', { name: 'stat_interface' }));
    expect(update).toHaveBeenLastCalledWith({ counters: { modules: ['Attack_Start', 'Attack_End', 'bridgePort'] } });
  });

  it('공격 넣기는 기본 일정(15분마다 2~6분, 8배)으로 켜진다', () => {
    const update = renderCard({ ...base, counters: {} });
    fireEvent.click(screen.getByLabelText('공격 넣기'));
    expect(update).toHaveBeenLastCalledWith({ counters: { attacks: { every_seconds: 900, min_seconds: 120, max_seconds: 360, factor: 8 } } });
  });

  it('공격 모듈이 없으면 공격 넣기를 쓸 수 없다', () => {
    renderCard({ ...base, counters: { modules: ['bridgePort'] } });
    expect((screen.getByLabelText('공격 넣기') as HTMLInputElement).disabled).toBe(true);
  });
});
