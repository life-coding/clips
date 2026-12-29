/**
 * System › 장비(J11): 장비 대장 API(device-registry.yaml, S5)에 붙은 등록·수정·삭제·토큰·미등록 출발지, 그리고 그 모델.
 * 상태 있는 가짜 API를 fetch 자리에 꽂는다 — 네트워크에 붙지 않는다(AGENTS.md §6). 규칙 자체(409·422)는 목 서버의 적합성 테스트가 본다.
 */
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Device, DeviceSpec, UnregisteredSource } from '@web/api-client';
import { DEVICES, DEVICE_STATUS, DEVICE_TYPES, LISTENERS, UNREGISTERED, device } from './fixtures.ts';
import { DevicesPage } from '../pages/DevicesPage.tsx';
import {
  describeMatch,
  draftFromDevice,
  draftFromUnregistered,
  draftProblems,
  emptyDraft,
  keyConflictLines,
  specFromDraft,
  wantsUnregistered,
} from '../devices/model.ts';

/** 발급 응답의 원문 자리(가짜). 명세 모양(43자)만 맞춘다 — 비밀처럼 보이는 글자를 저장소에 두지 않는다. */
const ISSUED = 'x'.repeat(43);

interface FakeApi {
  readonly calls: { readonly method: string; readonly path: string; readonly body: unknown }[];
  devices: Device[];
  sources: UnregisteredSource[];
  /** 다음 POST /devices에 줄 오류(한 번). */
  nextCreateProblem: { status: number; body: unknown } | null;
}

/** 장비 대장 경로만 아는 가짜 server. 등록하면 그 출발지 IP를 미등록에서 뺀다(server가 하는 일). */
function installFakeApi(): FakeApi {
  const api: FakeApi = {
    calls: [],
    devices: DEVICES.map((entry) => ({ ...entry })),
    sources: UNREGISTERED.sources.map((entry) => ({ ...entry })),
    nextCreateProblem: null,
  };
  const json = (status: number, body: unknown, type = 'application/json') =>
    new Response(body === undefined ? null : JSON.stringify(body), { status, headers: { 'Content-Type': type, 'X-Request-Id': 'test-1' } });
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: string | URL | Request, init?: RequestInit) => {
      const url = new URL(typeof input === 'string' ? input : input.toString(), 'http://test');
      const method = init?.method ?? 'GET';
      const body = init?.body === undefined ? undefined : JSON.parse(String(init.body));
      api.calls.push({ method, path: `${url.pathname}${url.search}`, body });
      const path = url.pathname;
      if (method === 'GET' && path === '/api/v1/devices') {
        const all = url.searchParams.get('include_deleted') === 'true' ? api.devices : api.devices.filter((entry) => entry.deleted_at === null);
        return json(200, { devices: all, page: { next_cursor: null, has_more: false }, revision: 5 });
      }
      if (method === 'POST' && path === '/api/v1/devices') {
        if (api.nextCreateProblem !== null) {
          const problem = api.nextCreateProblem;
          api.nextCreateProblem = null;
          return json(problem.status, problem.body, 'application/problem+json');
        }
        const spec = body as DeviceSpec;
        const created = device({ id: 100 + api.devices.length, name: spec.name, device_type_code: spec.device_type_code, match: spec.match ?? {}, timezone: spec.timezone ?? null });
        api.devices.push(created);
        api.sources = api.sources.filter((source) => !(spec.match?.source_ips ?? []).includes(source.source_ip));
        return json(201, created);
      }
      const tokenMatch = /^\/api\/v1\/devices\/(\d+)\/tokens$/.exec(path);
      if (method === 'POST' && tokenMatch !== null) {
        const target = api.devices.find((entry) => entry.id === Number(tokenMatch[1]));
        if (target === undefined) return json(404, { type: 'urn:problem:common.not-found', title: '없다', status: 404 }, 'application/problem+json');
        const token = { id: `tok-${target.tokens.length + 1}`, label: (body as { label?: string }).label ?? null, created_at: '2026-12-07T00:00:00Z', last_used_at: null };
        target.tokens = [...target.tokens, token];
        return json(201, { ...token, device_id: target.id, token: ISSUED, revision: 6 });
      }
      const deviceMatch = /^\/api\/v1\/devices\/(\d+)$/.exec(path);
      if (method === 'DELETE' && deviceMatch !== null) {
        const target = api.devices.find((entry) => entry.id === Number(deviceMatch[1]));
        if (target !== undefined) Object.assign(target, { deleted_at: '2026-12-07T00:00:00Z', tokens: [] });
        return new Response(null, { status: 204 });
      }
      if (method === 'PUT' && deviceMatch !== null) {
        const target = api.devices.find((entry) => entry.id === Number(deviceMatch[1]));
        const spec = body as DeviceSpec;
        if (target !== undefined) Object.assign(target, { name: spec.name, match: spec.match ?? {}, timezone: spec.timezone ?? null });
        return json(200, target);
      }
      if (method === 'GET' && path === '/api/v1/devices/unregistered') return json(200, { ...UNREGISTERED, sources: api.sources, counters: { ...UNREGISTERED.counters, total: api.sources.length } });
      if (method === 'GET' && path === '/api/v1/devices/status') return json(200, DEVICE_STATUS);
      if (method === 'GET' && path === '/api/v1/device-types') return json(200, { device_types: DEVICE_TYPES });
      if (method === 'GET' && path === '/api/v1/ops/listeners') return json(200, LISTENERS);
      if (method === 'GET' && path === '/api/v1/ingest/log-types') return json(404, { type: 'urn:problem:common.not-found', title: '없다', status: 404 }, 'application/problem+json');
      throw new Error(`테스트가 모르는 요청이다: ${method} ${path}`);
    }),
  );
  return api;
}

beforeEach(() => {
  globalThis.location.hash = '#/system/devices';
});

afterEach(() => {
  vi.unstubAllGlobals();
});

/** 행 동작의 `⋯` 더보기를 열고 항목을 고른다(docs/ui/list-screen.md §7). */
async function pickRowMenu(menuLabel: string, item: string | RegExp): Promise<void> {
  await act(async () => {
    screen.getByRole('button', { name: menuLabel }).click();
  });
  await act(async () => {
    screen.getByRole('menuitem', { name: item }).click();
  });
}

describe('System › 장비 모델 (J11)', () => {
  const active = DEVICES.filter((entry) => entry.deleted_at === null);

  it('식별 방법에 필요한 키·허용 출발지, 키 중복(대소문자 무시), 모양을 미리 막는다', () => {
    const blank = { ...emptyDraft(1), name: 'new-fw' };
    // 출발지 IP 없이도 등록할 수 있다(HTTP 토큰만 쓰는 장비) — server도 막지 않는다.
    expect(draftProblems(blank, active)).toEqual([]);
    expect(draftProblems({ ...blank, sourceIpsText: '10.10.0.1' }, active).join(' ')).toMatch(/이미 hq-fw-01의 출발지/);
    // 삭제된 장비의 키·이름은 풀렸다.
    expect(draftProblems({ ...blank, name: 'old-ips' }, DEVICES)).toEqual([]);
    const byHost = { ...blank, identMode: 'hostname_first' as const };
    expect(draftProblems(byHost, active).join(' ')).toMatch(/호스트 이름이 있어야/);
    expect(draftProblems({ ...byHost, hostnamesText: 'relay-02' }, active).join(' ')).toMatch(/허용 출발지가 있어야/);
    expect(draftProblems({ ...byHost, hostnamesText: 'BRANCH-FW-07', allowedSourcesText: '10.0.0.0/8' }, active).join(' ')).toMatch(/이미 branch-fw-07의 것/);
    expect(draftProblems({ ...byHost, hostnamesText: 'relay-02', allowedSourcesText: '10.0.0.0/33' }, active).join(' ')).toMatch(/IP·CIDR가 아니다/);
    expect(draftProblems({ ...byHost, hostnamesText: 'relay-한글', allowedSourcesText: '10.0.0.0/8' }, active).join(' ')).toMatch(/공백 없는 ASCII/);
    expect(draftProblems({ ...blank, sourceIpsText: '999.1.1.1' }, active).join(' ')).toMatch(/IP 주소가 아니다/);
    expect(draftProblems({ ...blank, name: 'hq-fw-01' }, active).join(' ')).toMatch(/같은 이름/);
    expect(draftProblems({ ...blank, timezone: 'Mars/Base' }, active).join(' ')).toMatch(/IANA/);
    expect(draftProblems({ ...blank, siteText: '-1' }, active).join(' ')).toMatch(/site/);
    const many = Array.from({ length: 33 }, (_, at) => `10.99.0.${at}`).join(',');
    expect(draftProblems({ ...blank, sourceIpsText: many }, active).join(' ')).toMatch(/32개까지/);
    // 수정이면 자기 키·이름과는 겹쳐도 된다.
    const hq = active[0]!;
    expect(draftProblems(draftFromDevice(hq), active, hq.id)).toEqual([]);
  });

  it('요청 본문: 식별 방법이 쓰지 않는 키는 보내지 않고, 빈 로그 유형·시간대는 null(유형 기본·어플라이언스)이다', () => {
    const draft = {
      ...emptyDraft(5),
      name: ' relay ',
      siteText: '2',
      sourceIpsText: '10.1.1.1, 10.1.1.1 10.1.1.2',
      hostnamesText: 'relay-01',
      allowedSourcesText: '10.1.0.0/16',
    };
    expect(specFromDraft(draft)).toEqual({
      name: 'relay',
      device_type_code: 5,
      site_id: 2,
      ident_mode: 'ip',
      match: { source_ips: ['10.1.1.1', '10.1.1.2'] },
      log_type_id: null,
      timezone: null,
      enabled: true,
    });
    expect(specFromDraft({ ...draft, identMode: 'hostname_first', timezone: 'Asia/Seoul', logTypeId: 'aips-leef2-v1' })).toMatchObject({
      match: { source_ips: ['10.1.1.1', '10.1.1.2'], hostnames: ['relay-01'], allowed_sources: ['10.1.0.0/16'] },
      log_type_id: 'aips-leef2-v1',
      timezone: 'Asia/Seoul',
    });
    expect('listener_id' in specFromDraft(draft)).toBe(false);
  });

  it('미등록 출발지에서 채우는 값: 출발지 IP, 호스트 이름은 칸에만(식별 방법은 IP 그대로), 허용 출발지는 그 출발지', () => {
    const source = UNREGISTERED.sources[0]!;
    const draft = draftFromUnregistered({ ...source, hostname: 'relay-01' }, 1);
    expect(draft).toMatchObject({ sourceIpsText: '10.10.0.31', hostnamesText: 'relay-01', identMode: 'ip', allowedSourcesText: '10.10.0.31', deviceTypeCode: 1 });
    expect(draftFromUnregistered({ ...source, guessed_device_type_code: 5 }, 1).deviceTypeCode).toBe(5);
  });

  it('키 중복 409를 사람이 읽는 줄로(가진 장비 이름), 식별 키 한 줄 요약은 쓰는 키만', () => {
    const spec: DeviceSpec = { name: 'x', device_type_code: 1, match: { source_ips: ['10.9.9.9', '10.10.0.1'] } };
    expect(keyConflictLines([{ pointer: '/match/source_ips/1', reason: '1' }, { pointer: '/match/hostnames/0', reason: '77' }], spec, DEVICES)).toEqual([
      '10.10.0.1는 이미 hq-fw-01의 것이다.',
      '/match/hostnames/0는 이미 장비 77의 것이다.',
    ]);
    expect(describeMatch(DEVICES[1]!)).toBe('호스트 branch-fw-07');
    expect(describeMatch({ ident_mode: 'ip', match: { source_ips: ['10.0.0.1'], hostnames: ['h'] } })).toBe('10.0.0.1');
  });

  it('?unregistered=1 만 미등록 우선으로 읽는다', () => {
    expect(wantsUnregistered('#/system/devices?unregistered=1')).toBe(true);
    expect(wantsUnregistered('#/system/devices?unregistered=yes')).toBe(false);
    expect(wantsUnregistered('#/system/devices')).toBe(false);
  });
});

describe('System › 장비 화면 (J11)', () => {
  it('미등록 출발지 → "이 장비 등록" → 등록하면 목록에 들어가고 미등록에서 빠진다(리스너 칸 없음)', async () => {
    const api = installFakeApi();
    render(<DevicesPage />);
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    // FX8: 끊김과 받은 적 없음은 따로 센다(Monitor Devices·Dashboard·알람과 같은 정의).
    const summary = screen.getByRole('region', { name: '장비 요약' });
    expect(within(summary).queryByText('끊김·받은 적 없음')).toBeNull();
    expect(within(summary).getByText('끊김')).toBeTruthy();
    expect(within(summary).getByText('받은 적 없음')).toBeTruthy();
    // 호스트 이름은 장비가 보낸 적대적 입력이다 — 글자로만 그린다.
    expect(screen.getByText('<img src=x onerror=alert(1)>')).toBeTruthy();
    expect(document.querySelector('img')).toBeNull();
    await act(async () => {
      screen.getByRole('button', { name: '10.10.0.31 장비 등록' }).click();
    });
    const flyout = screen.getByRole('complementary', { name: '장비 등록' });
    expect((within(flyout).getByLabelText('출발지 IP') as HTMLTextAreaElement).value).toBe('10.10.0.31');
    expect(within(flyout).queryByLabelText('리스너')).toBeNull();
    expect((within(flyout).getByRole('button', { name: '로그 전송 설정 적용' }) as HTMLButtonElement).disabled).toBe(true);
    // 장비 유형 기본 로그 유형을 보인다. 사용자 로그 유형 목록을 못 읽어도(H11 전) 등록할 수 있다.
    await waitFor(() => expect(within(flyout).getByRole('option', { name: '장비 유형 기본 (xtg-syslog-csv-v1)' })).toBeTruthy());
    expect(within(flyout).getByText(/사용자 로그 유형 목록을 읽지 못했다/)).toBeTruthy();
    // 호스트 이름 식별을 고르면 호스트 이름·허용 출발지 칸이 나타난다.
    fireEvent.change(within(flyout).getByLabelText('식별 방법'), { target: { value: 'hostname_first' } });
    expect(within(flyout).getByLabelText('syslog 호스트 이름')).toBeTruthy();
    expect((within(flyout).getByLabelText('허용 출발지(IP·CIDR)') as HTMLTextAreaElement).value).toBe('10.10.0.31');
    fireEvent.change(within(flyout).getByLabelText('식별 방법'), { target: { value: 'ip' } });

    await act(async () => {
      within(flyout).getByRole('button', { name: '등록' }).click();
    });
    expect(within(flyout).getByRole('alert').textContent).toMatch(/이름은/);
    expect(api.calls.some((call) => call.method === 'POST' && call.path.startsWith('/api/v1/devices'))).toBe(false);

    fireEvent.change(within(flyout).getByLabelText('이름'), { target: { value: 'hq-fw-02' } });
    fireEvent.change(within(flyout).getByLabelText('시간대'), { target: { value: 'Asia/Seoul' } });
    await act(async () => {
      within(flyout).getByRole('button', { name: '등록' }).click();
    });
    // 등록하면 폼이 닫히고 같은 패널이 새 장비의 상세가 된다(J36).
    await waitFor(() => expect(screen.queryByRole('complementary', { name: '장비 등록' })).toBeNull());
    expect(await screen.findByRole('complementary', { name: '장비 상세: hq-fw-02' })).toBeTruthy();
    const post = api.calls.find((call) => call.method === 'POST' && call.path === '/api/v1/devices');
    expect(post?.body).toEqual({
      name: 'hq-fw-02',
      device_type_code: 1,
      site_id: 0,
      ident_mode: 'ip',
      match: { source_ips: ['10.10.0.31'] },
      log_type_id: null,
      timezone: 'Asia/Seoul',
      enabled: true,
    });
    await waitFor(() => expect(within(screen.getByRole('table', { name: '등록 장비' })).getByText('hq-fw-02')).toBeTruthy());
    expect(screen.queryByRole('button', { name: '10.10.0.31 장비 등록' })).toBeNull();
    expect(screen.getByText('미등록 출발지가 없다')).toBeTruthy();
  });

  it('요약 타일: 숫자 아래 한 줄이 "누가"를 말하고, 상태 타일을 누르면 표를 그 상태로 거른다(다시 누르면 푼다)', async () => {
    globalThis.localStorage?.removeItem?.('clips.table.devices.v2');
    installFakeApi();
    render(<DevicesPage />);
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    const summary = within(screen.getByRole('region', { name: '장비 요약' }));
    // 수신 중: "받는 대수 / 등록 대수" + 지금 들어오는 양.
    const receiving = summary.getByRole('button', { name: /수신 중/ });
    expect(receiving.textContent).toContain('1 /');
    expect(receiving.textContent).toContain('지금 1,841 eps');
    // 끊김·받은 적 없음: 어느 장비인지.
    const stale = summary.getByRole('button', { name: /끊김/ });
    expect(stale.textContent).toContain('dc-ddos-01');
    expect(summary.getByRole('button', { name: /받은 적 없음/ }).textContent).toContain('branch-fw-07');
    // 미등록 출발지는 색 없는 타일이고 단추가 아니다.
    expect(document.querySelector('.ds-tile--accent-none')?.tagName).toBe('DIV');
    expect(document.querySelector('.ds-tile--accent-none .ds-tile__dot')).toBeNull();

    // 표는 다시 그려지므로 볼 때마다 새로 찾는다.
    const tableText = (): string => screen.queryByRole('table', { name: '등록 장비' })?.textContent ?? '';
    expect(tableText()).toContain('hq-fw-01');
    const never = summary.getByRole('button', { name: /받은 적 없음/ });
    await act(async () => never.click());
    expect(never.getAttribute('aria-pressed')).toBe('true');
    expect(tableText()).toContain('branch-fw-07');
    expect(tableText()).not.toContain('hq-fw-01');
    // 건수 옆 알약으로도 풀 수 있다.
    await act(async () => screen.getByRole('button', { name: /받은 적 없음만/ }).click());
    expect(never.getAttribute('aria-pressed')).toBe('false');
    expect(tableText()).toContain('hq-fw-01');
    // 거른 결과가 없으면 "등록한 장비가 없다"가 아니라 조건에 맞는 장비가 없다고 말한다(이 목에는 끊긴 장비가 장비 목록에 없다).
    await act(async () => stale.click());
    expect(screen.getByText('조건에 맞는 장비가 없다')).toBeTruthy();
    expect(screen.queryByText('등록한 장비가 없다')).toBeNull();
  });

  it('표는 기본으로 여섯 열만 보인다(가로 스크롤 없이). 나머지는 열 머리 메뉴의 열 보이기에서 켠다', async () => {
    globalThis.localStorage?.removeItem?.('clips.table.devices.v2');
    installFakeApi();
    render(<DevicesPage />);
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    const heads = within(screen.getByRole('table', { name: '등록 장비' }))
      .getAllByRole('columnheader')
      .map((head) => head.textContent?.replace(/[▲▼⋮]/g, '').trim())
      .filter((text) => text !== '' && text !== undefined);
    expect(heads).toEqual(['상태', '이름', '장비 유형', '식별 키', '마지막 수신', '진단']);
  });

  it('열 머리 메뉴: 이 열로 거르기(값 고르기) → 표 위 알약으로 풀기, 이 열로 묶기 → 묶음 머리를 접고 편다', async () => {
    globalThis.localStorage?.removeItem?.('clips.table.devices.v2');
    installFakeApi();
    render(<DevicesPage />);
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    const tableText = (): string => screen.getByRole('table', { name: '등록 장비' }).textContent ?? '';
    // 상태 열로 거른다: 값 종류가 적어 체크박스로 고른다.
    await act(async () => screen.getByRole('button', { name: '상태 열 메뉴' }).click());
    const menu = within(screen.getByRole('dialog', { name: '상태 열 메뉴' }));
    await act(async () => menu.getByLabelText('받은 적 없음').click());
    expect(tableText()).toContain('branch-fw-07');
    expect(tableText()).not.toContain('hq-fw-01');
    // 거르는 열의 머리 단추는 "거르는 중"을 알리고, 표 위 알약이 무엇으로 거르는지 적는다.
    expect(screen.getByRole('button', { name: '상태 열 메뉴' }).getAttribute('title')).toBe('열 메뉴 (거르는 중)');
    const chips = within(screen.getByRole('group', { name: '적용한 거르기와 묶기' }));
    await act(async () => chips.getByRole('button', { name: /상태: 받은 적 없음/ }).click());
    expect(tableText()).toContain('hq-fw-01');

    // 장비 유형으로 묶는다: 묶음 머리(값 · 건수)가 생기고 접으면 그 묶음의 행이 사라진다.
    await act(async () => screen.getByRole('button', { name: '장비 유형 열 메뉴' }).click());
    await act(async () => within(screen.getByRole('dialog', { name: '장비 유형 열 메뉴' })).getByRole('button', { name: '이 열로 묶기' }).click());
    // 맨 앞에 묶음 칸이 생긴다: 머리의 단추로 모두 접고 편다. 행의 다른 열은 머리와 같은 자리에 남는다.
    const table = screen.getByRole('table', { name: '등록 장비' });
    const rowCount = (): number => table.querySelectorAll('tbody tr[data-row-key]').length;
    const all = rowCount();
    await act(async () => screen.getByRole('button', { name: '묶음 모두 접기' }).click());
    expect(rowCount()).toBe(0);
    await act(async () => screen.getByRole('button', { name: '묶음 모두 펴기' }).click());
    expect(rowCount()).toBe(all);
    const firstRow = table.querySelector('tbody tr[data-row-key]');
    expect(firstRow?.children[0]?.className).toContain('ds-table__groupcol');
    expect(firstRow?.children.length).toBe(table.querySelectorAll('thead th').length);
    const groups = screen.getAllByRole('button', { expanded: true }).filter((button) => button.className.includes('ds-table__grouptoggle'));
    expect(groups.length).toBeGreaterThan(0);
    const first = groups[0] as HTMLElement;
    const before = screen.getByRole('table', { name: '등록 장비' }).querySelectorAll('tbody tr[data-row-key]').length;
    await act(async () => first.click());
    expect(first.getAttribute('aria-expanded')).toBe('false');
    expect(screen.getByRole('table', { name: '등록 장비' }).querySelectorAll('tbody tr[data-row-key]').length).toBeLessThan(before);
    await act(async () => within(screen.getByRole('group', { name: '적용한 거르기와 묶기' })).getByRole('button', { name: /묶음: 장비 유형/ }).click());
    expect(screen.getByRole('table', { name: '등록 장비' }).querySelector('.ds-table__group')).toBeNull();
  });

  it('server의 키 중복 409를 가진 장비 이름으로 보인다', async () => {
    const api = installFakeApi();
    api.nextCreateProblem = {
      status: 409,
      body: {
        type: 'urn:problem:device.registry.key-conflict',
        title: '다른 장비가 가진 식별 키다',
        status: 409,
        errors: [{ pointer: '/match/source_ips/0', reason: '4' }],
      },
    };
    render(<DevicesPage />);
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    await act(async () => {
      screen.getAllByRole('button', { name: '장비 등록' })[0]!.click();
    });
    const flyout = screen.getByRole('complementary', { name: '장비 등록' });
    fireEvent.change(within(flyout).getByLabelText('이름'), { target: { value: 'dup' } });
    fireEvent.change(within(flyout).getByLabelText('출발지 IP'), { target: { value: '10.77.0.1' } });
    await act(async () => {
      within(flyout).getByRole('button', { name: '등록' }).click();
    });
    expect(await within(flyout).findByText('10.77.0.1는 이미 branch-fw-07의 것이다.')).toBeTruthy();
    // 플라이아웃은 열려 있다 — 고쳐서 다시 보낸다.
    expect(screen.getByRole('complementary', { name: '장비 등록' })).toBeTruthy();
  });

  it('HTTP 토큰 원문은 발급 직후 한 번만 보이고, 닫았다 다시 열면 없다', async () => {
    installFakeApi();
    render(<DevicesPage />);
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    await pickRowMenu('hq-fw-01 동작', /HTTP 토큰/u);
    let flyout = screen.getByRole('complementary', { name: 'HTTP 수집 토큰' });
    expect(within(flyout).getByText('활성 토큰이 없다')).toBeTruthy();
    fireEvent.change(within(flyout).getByLabelText('새 토큰 이름(선택)'), { target: { value: '2026-12' } });
    await act(async () => {
      within(flyout).getByRole('button', { name: '토큰 발급' }).click();
    });
    const raw = (await within(flyout).findByLabelText('발급한 토큰 원문')) as HTMLInputElement;
    expect(raw.value).toBe(ISSUED);
    expect(within(flyout).getByText('새 토큰 — 지금만 볼 수 있다')).toBeTruthy();
    await waitFor(() => expect(within(flyout).getByText('tok-1')).toBeTruthy());

    await act(async () => {
      within(flyout).getAllByRole('button', { name: '닫기' }).at(-1)!.click();
    });
    expect(document.body.textContent).not.toContain(ISSUED);
    await pickRowMenu('hq-fw-01 동작', /HTTP 토큰/u);
    flyout = screen.getByRole('complementary', { name: 'HTTP 수집 토큰' });
    expect(within(flyout).queryByLabelText('발급한 토큰 원문')).toBeNull();
    expect(within(flyout).getByText('tok-1')).toBeTruthy();
    expect(document.body.textContent).not.toContain(ISSUED);
  });

  it('삭제는 확인 뒤 "삭제됨"으로 남는다(삭제된 장비 포함을 켜면 보인다)', async () => {
    const api = installFakeApi();
    render(<DevicesPage />);
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    expect(screen.queryByText('old-ips')).toBeNull();
    await pickRowMenu('hq-fw-01 동작', '삭제');
    const flyout = screen.getByRole('complementary', { name: '장비 삭제' });
    expect(within(flyout).getByText(/저장된 로그와 검색 결과의 장비 이름은 그대로다/)).toBeTruthy();
    await act(async () => {
      within(flyout).getByRole('button', { name: '삭제' }).click();
    });
    await waitFor(() => expect(screen.queryByText('hq-fw-01')).toBeNull());
    expect(api.calls.some((call) => call.method === 'DELETE' && call.path === '/api/v1/devices/1')).toBe(true);

    await act(async () => {
      fireEvent.click(screen.getByLabelText('삭제된 장비 포함'));
    });
    await waitFor(() => expect(screen.getByText('hq-fw-01')).toBeTruthy());
    expect(screen.getAllByText('삭제됨')).toHaveLength(2);
    // 삭제된 장비에는 동작이 없다 — 상태 열이 "삭제됨"을 말한다.
    expect(screen.queryByRole('button', { name: 'hq-fw-01 동작' })).toBeNull();
  });
});
