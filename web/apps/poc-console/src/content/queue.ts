/**
 * 화면 하나의 질의 줄(J14, SC-N4 · spec/content/README.md §4.7): 동시에 보내는 질의는 8개 이하, 같은 질의는 한 번만.
 *
 * - 넘치는 질의는 줄을 서서(FIFO) 앞 질의가 끝나면 나간다.
 * - **같은 키**(같은 요청 본문)가 이미 나가 있거나 줄에 있으면 새로 보내지 않고 그 결과를 나눠 받는다 — 같은 위젯을 두 자리에 놓았거나
 *   새로고침이 겹칠 때.
 * - 취소: 받는 쪽이 모두 떠나면(abort) 아직 줄에 있는 질의는 꺼내 버리고, 이미 나간 질의는 `AbortSignal`로 끊는다.
 *
 * 스레드 안전성: 브라우저 한 스레드에서만 쓴다. 화면을 떠날 때 `clear()`로 줄을 비운다.
 */

/** SC-N4: 한 화면이 동시에 보내는 질의 상한. */
export const MAX_CONCURRENT_QUERIES = 8;

interface Entry {
  readonly key: string;
  readonly task: (signal: AbortSignal) => Promise<unknown>;
  readonly controller: AbortController;
  readonly promise: Promise<unknown>;
  resolve: (value: unknown) => void;
  reject: (reason: unknown) => void;
  /** 이 결과를 기다리는 쪽 수. 0이 되면 취소한다. */
  waiters: number;
  started: boolean;
}

export class QueryQueue {
  private readonly limit: number;
  private readonly pending: Entry[] = [];
  private readonly byKey = new Map<string, Entry>();
  private running = 0;

  constructor(limit: number = MAX_CONCURRENT_QUERIES) {
    this.limit = Math.max(1, limit);
  }

  /** 지금 나가 있는 질의 수(테스트·화면 표시용). */
  get active(): number {
    return this.running;
  }

  /** 줄에서 기다리는 질의 수. */
  get queued(): number {
    return this.pending.length;
  }

  /**
   * 질의를 줄에 넣는다.
   *
   * @param key 같은 질의를 알아보는 키(요청 본문의 JSON 등).
   * @param task 실제 요청. 받은 신호로 끊을 수 있어야 한다.
   * @param signal 받는 쪽의 취소 신호. 취소되면 이 받는 쪽은 `AbortError`로 끝나고, 받는 쪽이 모두 떠난 질의는 버린다.
   */
  run<T>(key: string, task: (signal: AbortSignal) => Promise<T>, signal?: AbortSignal): Promise<T> {
    let entry = this.byKey.get(key);
    if (entry === undefined) {
      let resolve: (value: unknown) => void = () => undefined;
      let reject: (reason: unknown) => void = () => undefined;
      const promise = new Promise<unknown>((ok, fail) => {
        resolve = ok;
        reject = fail;
      });
      // 아무도 기다리지 않게 된 뒤 거절되어도 "처리 안 된 거절"로 남지 않게 한다. 받는 쪽은 아래 race로 따로 받는다.
      promise.catch(() => undefined);
      entry = { key, task, controller: new AbortController(), promise, resolve, reject, waiters: 0, started: false };
      this.byKey.set(key, entry);
      this.pending.push(entry);
    }
    const shared = entry;
    shared.waiters += 1;
    this.pump();

    if (signal === undefined) return shared.promise as Promise<T>;
    if (signal.aborted) {
      this.leave(shared);
      return Promise.reject(abortError());
    }
    return new Promise<T>((resolve, reject) => {
      const onAbort = (): void => {
        this.leave(shared);
        reject(abortError());
      };
      signal.addEventListener('abort', onAbort, { once: true });
      shared.promise.then(
        (value) => {
          signal.removeEventListener('abort', onAbort);
          resolve(value as T);
        },
        (reason: unknown) => {
          signal.removeEventListener('abort', onAbort);
          reject(reason);
        },
      );
    });
  }

  /** 줄을 비우고 나간 질의를 모두 끊는다(화면을 떠날 때). */
  clear(): void {
    for (const entry of this.byKey.values()) {
      entry.controller.abort();
      entry.reject(abortError());
    }
    this.pending.length = 0;
    this.byKey.clear();
  }

  private leave(entry: Entry): void {
    entry.waiters -= 1;
    if (entry.waiters > 0) return;
    // 받는 쪽이 없다: 줄에 있으면 빼고, 나갔으면 끊는다.
    this.byKey.delete(entry.key);
    const at = this.pending.indexOf(entry);
    if (at >= 0) this.pending.splice(at, 1);
    entry.controller.abort();
    entry.reject(abortError());
  }

  private pump(): void {
    while (this.running < this.limit && this.pending.length > 0) {
      const entry = this.pending.shift();
      if (entry === undefined) break;
      entry.started = true;
      this.running += 1;
      entry.task(entry.controller.signal).then(
        (value) => this.finish(entry, () => entry.resolve(value)),
        (reason: unknown) => this.finish(entry, () => entry.reject(reason)),
      );
    }
  }

  private finish(entry: Entry, settle: () => void): void {
    this.running -= 1;
    if (this.byKey.get(entry.key) === entry) this.byKey.delete(entry.key);
    settle();
    this.pump();
  }
}

export function abortError(): Error {
  const error = new Error('질의를 취소했다');
  error.name = 'AbortError';
  return error;
}

export function isAbortError(error: unknown): boolean {
  return error instanceof Error && error.name === 'AbortError';
}
