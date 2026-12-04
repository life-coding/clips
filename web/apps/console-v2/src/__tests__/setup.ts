/**
 * 테스트 환경 준비. v1(poc-console)의 setup.ts와 같다 — v1 화면을 그대로 그리므로 같은 대역이 필요하다.
 *
 * 단위 테스트는 **네트워크와 외부 서비스에 의존하지 않는다** (AGENTS.md §6). 그래서
 * `fetch`와 `EventSource`를 테스트가 직접 채워 넣는다. jsdom에는 `EventSource`가 없다.
 */
import { afterEach, beforeEach, vi } from 'vitest';
import { cleanup } from '@testing-library/react';

/** Node 25의 메서드 없는 `localStorage` 대신 쓰는 메모리 저장소(v1 shell.test와 같은 방법). 테스트마다 새로 꽂는다. */
function memoryStorage(): Storage {
  const data = new Map<string, string>();
  return {
    get length() {
      return data.size;
    },
    clear: () => data.clear(),
    getItem: (key) => data.get(key) ?? null,
    key: (index) => [...data.keys()][index] ?? null,
    removeItem: (key) => void data.delete(key),
    setItem: (key, value) => void data.set(key, String(value)),
  };
}

beforeEach(() => {
  vi.stubGlobal('localStorage', memoryStorage());
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  // 화면 간 공유 컨텍스트(console-context.ts)가 테스트 사이로 새지 않게 비운다.
  globalThis.sessionStorage?.clear();
  delete document.documentElement.dataset['wall'];
  // v2: 콘셉트 표시·저장값이 다음 테스트로 새지 않게.
  delete document.documentElement.dataset['concept'];
  vi.unstubAllGlobals();
  globalThis.history.replaceState(null, '', '/');
});

/**
 * jsdom에 없는 matchMedia. uPlot이 모듈 로드 시점에 부르고, 테마 감지도 이것을 쓴다.
 * 테스트에서는 항상 라이트 모드로 둔다.
 */
if (typeof globalThis.matchMedia !== 'function') {
  Object.defineProperty(globalThis, 'matchMedia', {
    writable: true,
    value: (query: string): MediaQueryList =>
      ({
        matches: false,
        media: query,
        onchange: null,
        addEventListener: () => {},
        removeEventListener: () => {},
        addListener: () => {},
        removeListener: () => {},
        dispatchEvent: () => false,
      }) as unknown as MediaQueryList,
  });
}

/** jsdom에 없는 ResizeObserver. 차트가 컨테이너 폭을 재는 데 쓴다. */
class NoopResizeObserver implements ResizeObserver {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}

if (!('ResizeObserver' in globalThis)) {
  Object.defineProperty(globalThis, 'ResizeObserver', {
    writable: true,
    value: NoopResizeObserver,
  });
}

/** jsdom에 없는 EventSource. 테스트가 수동으로 이벤트를 밀어 넣는다. */
export class FakeEventSource {
  static instances: FakeEventSource[] = [];

  readonly url: string;
  readonly listeners = new Map<string, (event: MessageEvent) => void>();
  onerror: ((event: unknown) => void) | null = null;
  closed = false;

  constructor(url: string) {
    this.url = url;
    FakeEventSource.instances.push(this);
  }

  addEventListener(type: string, listener: (event: MessageEvent) => void): void {
    this.listeners.set(type, listener);
  }

  removeEventListener(type: string): void {
    this.listeners.delete(type);
  }

  emit(type: string, data: unknown): void {
    this.listeners.get(type)?.({ data: JSON.stringify(data) } as MessageEvent);
  }

  close(): void {
    this.closed = true;
  }

  static reset(): void {
    FakeEventSource.instances = [];
  }

  static latest(): FakeEventSource | undefined {
    return FakeEventSource.instances.at(-1);
  }
}

Object.defineProperty(globalThis, 'EventSource', {
  writable: true,
  value: FakeEventSource,
});

if (globalThis.crypto?.randomUUID === undefined) {
  Object.defineProperty(globalThis.crypto ?? {}, 'randomUUID', {
    writable: true,
    value: () => '00000000-0000-4000-8000-000000000000',
  });
}
