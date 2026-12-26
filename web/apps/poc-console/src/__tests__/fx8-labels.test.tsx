/**
 * FX8 표기: 장비는 번호 대신 대장 이름(R3-11), 한 열의 건수는 같은 꼴(R3-22), 보드의 알람 행은 옆 패널(R3-24),
 * 내보내기 대상·보고서 만든 사람(FX4 남은 일).
 * fetch는 대역이다(AGENTS.md §6).
 */
import { render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { makeLabeler, tableRows } from '../content/shape.ts';
import { DeviceNamesContext, forgetDeviceNames, loadDeviceNames } from '../content/device-names.ts';
import { FieldValue } from '../search/FieldValue.tsx';
import { drillAction } from '../content/drilldown.ts';
import { AlertPeek } from '../content/AlertPeek.tsx';
import { EXPORT_TARGETS } from '../search/ExportButton.tsx';
import { triggerText } from '../report/model.ts';
import { auditActions, auditCategoryOf } from '../access/model.ts';

afterEach(() => {
  vi.unstubAllGlobals();
  forgetDeviceNames();
});

describe('R3-11 장비 이름', () => {
  it('보드 이름표: device_id 칸은 대장 이름, 모르는 장비·다른 칸은 값 그대로', () => {
    const labeler = makeLabeler(new Map(), new Map(), new Map([['3', 'dc-ddos-01']]));
    expect(labeler.label('device_id', 3)).toBe('dc-ddos-01');
    expect(labeler.label('device_id', '3')).toBe('dc-ddos-01');
    expect(labeler.label('device_id', 9)).toBe('9');
    expect(labeler.label('dst_port', 3)).toBe('3');
  });

  it('장비 이름은 장비 상태 API에서 한 번 읽어 나눠 쓴다(실패하면 빈 사전)', async () => {
    const fetchMock = vi.fn(async () =>
      new Response(
        JSON.stringify({
          collected_at: '2026-12-26T00:00:00Z',
          stale_after_seconds: 300,
          devices: [{ device_id: 1, name: 'hq-fw-01', device_type_code: 1, state: 'receiving', eps: 1, last_received_at: null, last_received_date: null }],
          page: { has_more: false, next_cursor: null },
        }),
        { status: 200, headers: { 'content-type': 'application/json' } },
      ),
    );
    vi.stubGlobal('fetch', fetchMock);
    const names = await loadDeviceNames(0);
    expect(names.get('1')).toBe('hq-fw-01');
    await loadDeviceNames(1000);
    expect(fetchMock).toHaveBeenCalledTimes(1);

    forgetDeviceNames();
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{}', { status: 503 })));
    expect((await loadDeviceNames(0)).size).toBe(0);
  });

  it('검색 결과 칸: device_id는 이름으로, 번호는 툴팁에', async () => {
    render(
      <DeviceNamesContext.Provider value={new Map([['1', 'hq-fw-01']])}>
        <FieldValue name="device_id" field={undefined} value={1} dictionaries={new Map()} />
      </DeviceNamesContext.Provider>,
    );
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    expect(screen.getByText('hq-fw-01').getAttribute('title')).toBe('hq-fw-01 (장비 ID 1)');
  });
});

describe('R3-22 한 열의 건수는 같은 꼴', () => {
  it('큰 값이 하나라도 있으면 열 전체를 K·M로, 아니면 모두 자릿수 그대로', () => {
    const columns = [{ column: 'max_rate', label: '최고 속도(장비 단위)', unit: 'count' as const }];
    const mixed = tableRows(columns, [{ max_rate: 119_000 }, { max_rate: 90_928 }], makeLabeler(new Map()), null);
    expect(mixed.map((row) => row.cells[0]?.text)).toEqual(['119K', '90.9K']);
    const small = tableRows(columns, [{ max_rate: 69_189 }, { max_rate: 1_200 }], makeLabeler(new Map()), null);
    expect(small.map((row) => row.cells[0]?.text)).toEqual(['69,189', '1,200']);
  });
});

describe('R3-24 보드의 알람 행은 화면을 떠나지 않고 옆 패널', () => {
  const drilldown = { default: 'open', actions: [{ kind: 'open', label: '알람' }], target: { screen: 'alerts' }, pass: [], filter: null, time: 'board' } as never;
  const context = { board: { params: [] }, state: { range: { kind: 'relative', text: '1h' }, device: null, params: {} }, range: { fromMs: 0, toMs: 1 }, conditions: { device: null, params: new Map() } } as never;

  it('알람 행 → 옆 패널(알람 화면 주소는 새 탭용), 숫자·막대 → 알람 목록', () => {
    expect(drillAction(drilldown, { id: 'A-1', rule_title: '장비 로그 끊김' }, context)).toMatchObject({ kind: 'alert', id: 'A-1', href: '#/monitor/alerts?alert=A-1' });
    expect(drillAction(drilldown, { severity: 'high', count: 3 }, context)).toEqual({ kind: 'href', href: '#/monitor/alerts' });
  });

  it('옆 패널은 요약과 "알람 화면에서 열기"를 보이고, 알람 이름은 글자로만', () => {
    render(
      <AlertPeek
        id="A-7"
        row={{ id: 'A-7', rule_title: '<img src=x onerror=alert(1)>', severity: 'high', scope_name: 'dc-ddos-01', handling_state: 'new', condition_state: 'active', count: 3 }}
        onClose={() => {}}
      />,
    );
    expect(screen.getByText('dc-ddos-01')).toBeTruthy();
    expect(document.querySelector('img')).toBeNull();
    expect(screen.getByRole('link', { name: /알람 화면에서 열기/ }).getAttribute('href')).toBe('#/monitor/alerts?alert=A-7');
  });
});

describe('FX4 남은 일(web)', () => {
  it('내보내기 대상은 server가 실행하는 검색 결과만 — 격리분·미분류는 고를 수 없다(422로 거절된다)', () => {
    expect(EXPORT_TARGETS.map((target) => target.value)).toEqual(['search']);
  });

  it('보고서 이력의 만든 사람은 계정 이름, 이름이 없으면 ID', () => {
    const run = (trigger: Record<string, unknown>) => ({ trigger: { kind: 'manual', schedule_id: null, user_id: 'u-101', ...trigger } }) as never;
    expect(triggerText(run({ user_name: '김관제' }), new Map())).toBe('김관제');
    expect(triggerText(run({ user_name: null }), new Map())).toBe('u-101');
    expect(triggerText(run({ kind: 'retry', user_name: '김관제' }), new Map())).toBe('다시 시도 · 김관제');
  });
});

describe('감사 분류에 로그인·내보내기(FX4·FX8 10번)', () => {
  it('로그인 성공·실패와 원본 내보내기 요청이 자기 분류로 묶인다', () => {
    expect(auditCategoryOf('platform:session:login')?.label).toBe('로그인');
    expect(auditCategoryOf('logs:event:export')?.label).toBe('내보내기');
    expect(auditActions(new Set(['login', 'export']))).toEqual(['platform:session:*', 'logs:event:export']);
  });
});
