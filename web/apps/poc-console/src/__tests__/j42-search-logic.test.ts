/**
 * J42 검색 편의의 순수 로직 — 자동완성 문맥·후보 넣기·따옴표, 맨 값 고정, 최근 검색(브라우저), 저장된 검색 ↔ 화면 상태.
 */
import { describe, expect, it } from 'vitest';
import type { SavedSearch } from '@web/api-client';
import { applyCompletion, completionContext, pinBareValue, quoteValue, rankFields } from '../search/autocomplete.ts';
import { MAX_RECENT, clearRecent, readRecent, rememberSearch, restoreState } from '../search/recent.ts';
import { savedToState, stateToSaved } from '../search/SearchHistory.tsx';
import { defaultState } from '../search/state.ts';

const RANGE = { from: '2026-12-01T00:00:00Z', to: '2026-12-01T01:00:00Z' };

describe('자동완성 문맥', () => {
  it.each([
    ['sig', 3, { kind: 'field', prefix: 'sig', start: 0 }],
    ['action = deny AND sr', 20, { kind: 'field', prefix: 'sr', start: 18 }],
    ['(us', 3, { kind: 'field', prefix: 'us', start: 1 }],
    ['action = de', 11, { kind: 'value', field: 'action', prefix: 'de', start: 9 }],
    ['action = ', 9, { kind: 'value', field: 'action', prefix: '', start: 9 }],
    ['url contains log', 16, { kind: 'value', field: 'url', prefix: 'log', start: 13 }],
    ['user : "al', 10, { kind: 'value', field: 'user', prefix: 'al', start: 7 }],
  ] as const)('%s (커서 %d)', (text, caret, expected) => {
    expect(completionContext(text, caret)).toMatchObject(expected);
  });

  it.each([
    ['', 0],
    ['action = deny ', 14],
    ['action = deny AND', 17],
    ['dst_port : [80 TO 4', 19],
  ])('후보를 띄우지 않는 자리: %s', (text, caret) => {
    expect(completionContext(text, caret)).toBeNull();
  });
});

describe('후보 넣기', () => {
  it('필드는 "이름 = "까지 넣고 커서를 값 자리로', () => {
    const context = completionContext('action = deny AND sr', 20);
    if (context === null) throw new Error('문맥이 있어야 한다');
    expect(applyCompletion('action = deny AND sr', context, { kind: 'field', name: 'src_ip' })).toEqual({
      text: 'action = deny AND src_ip = ',
      caret: 27,
    });
  });

  it('값은 필요할 때만 따옴표로 감싸고 \\·"를 이스케이프한다', () => {
    expect(quoteValue('deny')).toBe('deny');
    expect(quoteValue('10.1.2.3')).toBe('10.1.2.3');
    expect(quoteValue('wan to dmz')).toBe('"wan to dmz"');
    expect(quoteValue('2001:db8::1')).toBe('"2001:db8::1"');
    expect(quoteValue('a"b\\c')).toBe('"a\\"b\\\\c"');
    expect(quoteValue('AND')).toBe('"AND"');
    expect(quoteValue('login*')).toBe('"login*"');
  });

  it('필드 후보: 접두어가 먼저, 별칭도 본다', () => {
    const fields = [{ name: 'dst_ip' }, { name: 'src_ip' }, { name: 'signature', aliases: ['attack_name'] }, { name: 'sip_cc' }];
    expect(rankFields(fields, 'si', 5).map((f) => f.name)).toEqual(['sip_cc', 'signature']);
    expect(rankFields(fields, 'attack', 5).map((f) => f.name)).toEqual(['signature']);
    expect(rankFields(fields, 'ip', 5).map((f) => f.name)).toEqual(['dst_ip', 'sip_cc', 'src_ip']);
    expect(rankFields(fields, '', 5)).toEqual([]);
    const tiered = [
      { name: 'account_locked', tier: 'device' },
      { name: 'action', tier: 'common' },
      { name: 'action_id', tier: 'category' },
    ];
    expect(rankFields(tiered, 'ac', 5).map((f) => f.name)).toEqual(['action', 'action_id', 'account_locked']);
  });
});

describe('맨 값 고정 (bare_values 자리)', () => {
  it('맨 낱말·따옴표 글을 "필드 = 값"으로', () => {
    expect(pinBareValue('10.1.2.3 AND action = deny', { line: 1, column: 1, length: 8, value: '10.1.2.3' }, 'src_ip')).toBe(
      'src_ip = 10.1.2.3 AND action = deny',
    );
    expect(pinBareValue('action = deny AND "2001:db8::1"', { line: 1, column: 19, length: 13, value: '2001:db8::1' }, 'dst_ip')).toBe(
      'action = deny AND dst_ip = "2001:db8::1"',
    );
    expect(pinBareValue('a = 1 AND\nalice', { line: 2, column: 1, length: 5, value: 'alice' }, 'user')).toBe('a = 1 AND\nuser = alice');
  });

  it('입력이 그새 바뀌어 자리가 맞지 않으면 그대로 둔다', () => {
    expect(pinBareValue('10.1.2.4', { line: 1, column: 1, length: 8, value: '10.1.2.3' }, 'src_ip')).toBe('10.1.2.4');
  });
});

describe('최근 검색 (브라우저)', () => {
  it('맨 앞에 쌓고, 같은 상태는 하나만, 상한까지만', () => {
    clearRecent();
    const base = defaultState(RANGE, 3600);
    rememberSearch({ ...base, dsl: 'a = 1' }, 1);
    rememberSearch({ ...base, dsl: 'b = 2' }, 2);
    rememberSearch({ ...base, dsl: 'a = 1' }, 3);
    expect(readRecent().map((item) => item.label)).toEqual(['a = 1', 'b = 2']);
    for (let i = 0; i < MAX_RECENT + 5; i++) rememberSearch({ ...base, dsl: `n = ${i}` }, 10 + i);
    expect(readRecent()).toHaveLength(MAX_RECENT);
    const restored = restoreState(readRecent()[0]?.state ?? '');
    expect(restored?.dsl).toBe(`n = ${MAX_RECENT + 4}`);
    expect(restored?.relative).toBe(3600);
    clearRecent();
    expect(readRecent()).toEqual([]);
  });
});

describe('저장된 검색 ↔ 화면 상태', () => {
  it('저장 본문: 범위·칩을 묶은 DSL, 상대 기간, 화면 상태 글', () => {
    const state = {
      ...defaultState(RANGE, 7200),
      dsl: 'action = deny',
      chips: [{ id: 'c', field: 'src_ip', value: '10.1.2.3', exclude: false, enabled: true }],
    };
    const input = stateToSaved(state, '이름', false);
    expect(input).toMatchObject({ name: '이름', visibility: 'private', time: { relative_seconds: 7200 } });
    expect(input.dsl).toBe('(action = deny) AND src_ip = "10.1.2.3"');
    expect(restoreState(input.view_state ?? '')?.chips).toHaveLength(1);
  });

  it('화면 상태 글이 없으면 DSL·기간·열로 연다', () => {
    const saved: SavedSearch = {
      id: '0f8fad5b-d9cb-469f-a165-70867728950e',
      name: 'x',
      visibility: 'private',
      dsl: 'alice',
      time: { from: RANGE.from, to: RANGE.to },
      columns: ['event_time', 'user'],
      view_state: null,
      owner: { user_id: 'u', display_name: 'u' },
      mine: true,
      created_at: RANGE.from,
      updated_at: RANGE.from,
    };
    const state = savedToState(saved);
    expect(state).toMatchObject({ dsl: 'alice', relative: null, columns: ['event_time', 'user'], timeRange: { from: RANGE.from, to: RANGE.to } });
    expect(savedToState({ ...saved, view_state: '{깨진 글' }).dsl).toBe('alice');
  });
});
