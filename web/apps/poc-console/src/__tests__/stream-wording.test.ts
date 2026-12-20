/**
 * 실시간 연결 상태의 **말은 한 곳에서만** 정한다(2026-12-17 사용자 지적: "지표 스트림: live"는 개발자 말).
 *
 * 전에는 같은 상태를 세 화면이 각각 다르게 썼다 — 원시 enum(`live`), "수신 중 (1초 주기)", "끊김".
 * 이 시험은 그 어긋남이 다시 생기는 것을 막는다.
 */
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { STREAM_STATE_DETAILS, STREAM_STATE_LABELS, STREAM_STATE_TONES } from '@web/api-client';

const STATES = ['connecting', 'live', 'stalled', 'disconnected'] as const;

function sources(dir: string): readonly string[] {
  return readdirSync(dir).flatMap((name) => {
    const path = join(dir, name);
    if (statSync(path).isDirectory()) return name === '__tests__' ? [] : sources(path);
    return /\.tsx?$/u.test(name) ? [path] : [];
  });
}

describe('실시간 연결 상태 문구', () => {
  it('모든 상태에 말·설명·색이 있다', () => {
    for (const state of STATES) {
      expect(STREAM_STATE_LABELS[state]).toBeTruthy();
      expect(STREAM_STATE_DETAILS[state]).toBeTruthy();
      expect(STREAM_STATE_TONES[state]).toBeTruthy();
    }
  });

  it('화면이 원시 상태값을 글로 찍지 않는다', () => {
    const offenders = sources(join(import.meta.dirname, '..'))
      // 글 안에 `${...state}`를 끼워 넣으면 "지표 스트림: live"처럼 원시 값이 그대로 나온다.
      .filter((path) => /label=\{`[^`]*\$\{[^}]*[sS]tate[^}]*\}/u.test(readFileSync(path, 'utf8')))
      .map((path) => path.split('/src/')[1]);
    expect(offenders).toEqual([]);
  });

  it('실시간 연결 상태를 쓰는 화면은 공통 표를 거친다', () => {
    // `StreamState`를 다루면서 말을 손으로 쓴 곳이 있으면 잡는다.
    // 주의: 장비별 수신 상태(`RECEIVE_STATE_LABELS`의 "끊김")는 **다른 개념**이라 여기 걸리지 않아야 한다.
    const offenders = sources(join(import.meta.dirname, '..'))
      .filter((path) => {
        const text = readFileSync(path, 'utf8');
        const usesStream = /StreamState|stream\.state|streamState/u.test(text);
        const handWritten = /'수신 중 \(1초 주기\)'/u.test(text) || /state === 'live' \? '/u.test(text);
        return usesStream && handWritten;
      })
      .map((path) => path.split('/src/')[1]);
    expect(offenders).toEqual([]);
  });
});
