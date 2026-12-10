/**
 * 관제 화면 탭 순환(J23, security-content-v2 SC2-D12 "작게": 셸 도구 하나 + 탭 순환 간격만).
 *
 * - 켜는 사람이 켠다(기본 꺼짐). 화면(보드)마다 켬·간격을 이 브라우저에 기억한다 — 벽 화면을 다시 켜도 이어 돈다.
 * - 사람이 만지면(누르기·키·휠·터치) 그때부터 {@link PAUSE_MS} 동안 멈춘다. 옆 패널·메뉴가 열려 있으면 돌지 않는다 — 보던 것을 빼앗지 않는다.
 * - 탭은 보이는 탭(`shown`) 순서대로 돌고 끝에서 처음으로. 주소는 바꿔 쓴다(replace) — 순환이 뒤로 가기 기록을 채우지 않는다.
 */
import { useCallback, useEffect, useRef, useState } from 'react';

/** 고를 수 있는 간격(초). */
export const ROTATE_CHOICES = [30, 60, 120, 300] as const;
export type RotateSeconds = (typeof ROTATE_CHOICES)[number];
/** 만진 뒤 멈추는 시간. */
export const PAUSE_MS = 60_000;

export interface RotateSetting {
  readonly on: boolean;
  readonly seconds: RotateSeconds;
}

const OFF: RotateSetting = { on: false, seconds: 60 };
const KEY_PREFIX = 'console.rotate:';

/** 저장소를 쓸 수 없을 때의 자리(같은 페이지 안에서만). */
const memory = new Map<string, string>();

function storage(): Storage | null {
  try {
    const candidate = globalThis.localStorage;
    // Node 25는 메서드 없는 localStorage 전역을 둔다(search/tabs.ts와 같은 처리). 쓸 수 있는 것만 쓴다.
    return candidate !== undefined && typeof candidate.getItem === 'function' ? candidate : null;
  } catch {
    return null;
  }
}

/** 기억한 설정. 없거나 깨졌으면 꺼짐(외부 입력은 믿지 않는다). */
export function readRotateSetting(boardId: string): RotateSetting {
  let raw: string | null = memory.get(boardId) ?? null;
  try {
    raw = storage()?.getItem(KEY_PREFIX + boardId) ?? raw;
  } catch {
    // 읽을 수 없으면 메모리 값.
  }
  if (raw === null) return OFF;
  try {
    const parsed = JSON.parse(raw) as { on?: unknown; seconds?: unknown };
    const seconds = ROTATE_CHOICES.find((choice) => choice === parsed.seconds) ?? OFF.seconds;
    return { on: parsed.on === true, seconds };
  } catch {
    return OFF;
  }
}

/** 시험용: 메모리 자리를 비운다. */
export function forgetRotateSettings(): void {
  memory.clear();
}

/** 화면마다 순환 설정(이 브라우저에 기억). */
export function useRotateSetting(boardId: string): readonly [RotateSetting, (next: RotateSetting) => void] {
  const [setting, setSetting] = useState<RotateSetting>(() => readRotateSetting(boardId));
  useEffect(() => setSetting(readRotateSetting(boardId)), [boardId]);
  const update = useCallback(
    (next: RotateSetting) => {
      setSetting(next);
      const text = JSON.stringify(next);
      memory.set(boardId, text);
      try {
        storage()?.setItem(KEY_PREFIX + boardId, text);
      } catch {
        // 기억하지 못해도 지금 화면에서는 돈다.
      }
    },
    [boardId],
  );
  return [setting, update] as const;
}

/** 다음 탭(끝이면 처음). 탭이 하나 이하거나 지금 탭을 모르면 처음 탭. */
export function nextViewId(shown: readonly string[], current: string | null): string | null {
  if (shown.length < 2) return null;
  const at = current === null ? -1 : shown.indexOf(current);
  return shown[(at + 1) % shown.length] ?? null;
}

export interface RotationInput {
  readonly setting: RotateSetting;
  readonly shown: readonly string[];
  readonly current: string | null;
  /** 옆 패널·메뉴·도움말이 열려 있다. */
  readonly busy: boolean;
  readonly onRotate: (viewId: string) => void;
}

/**
 * 순환을 돌린다. 돌려주는 것: 만져서 멈춘 동안이면 다시 도는 시각(ms), 아니면 `null`(화면이 "멈춤"을 적는다).
 */
export function useTabRotation({ setting, shown, current, busy, onRotate }: RotationInput): number | null {
  const lastSwitch = useRef(Date.now());
  const lastTouch = useRef<number | null>(null);
  const [pausedUntil, setPausedUntil] = useState<number | null>(null);
  const latest = useRef({ shown, current, busy, onRotate });
  useEffect(() => {
    latest.current = { shown, current, busy, onRotate };
  });
  // 탭이 바뀌면(사람이든 순환이든) 거기서 다시 센다.
  useEffect(() => {
    lastSwitch.current = Date.now();
  }, [current]);

  useEffect(() => {
    if (!setting.on) {
      setPausedUntil(null);
      return undefined;
    }
    lastSwitch.current = Date.now();
    const touch = (): void => {
      const now = Date.now();
      lastTouch.current = now;
      setPausedUntil(now + PAUSE_MS);
    };
    const events = ['pointerdown', 'keydown', 'wheel', 'touchstart'] as const;
    for (const name of events) globalThis.addEventListener(name, touch, { passive: true, capture: true });
    const timer = globalThis.setInterval(() => {
      const now = Date.now();
      const { shown: tabs, current: at, busy: occupied, onRotate: rotate } = latest.current;
      if (lastTouch.current !== null && now - lastTouch.current < PAUSE_MS) return;
      if (lastTouch.current !== null) {
        lastTouch.current = null;
        setPausedUntil(null);
        // 멈춤이 끝난 때부터 한 간격을 다시 센다(풀리자마자 넘기지 않는다).
        lastSwitch.current = now;
        return;
      }
      if (occupied || now - lastSwitch.current < setting.seconds * 1000) return;
      const next = nextViewId(tabs, at);
      if (next === null || next === at) return;
      lastSwitch.current = now;
      rotate(next);
    }, 1000);
    return () => {
      globalThis.clearInterval(timer);
      for (const name of events) globalThis.removeEventListener(name, touch, { capture: true });
    };
  }, [setting.on, setting.seconds]);

  return pausedUntil;
}
