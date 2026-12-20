import { describe, expect, it } from 'vitest';
import {
  NO_DATA,
  brokenProcesses,
  formatBytes,
  formatBytesPerSec,
  formatFlag,
  formatRatio,
  isCollecting,
  isKnown,
} from '../metrics.js';
import type { PipelineSnapshot } from '../ops-metrics.js';

describe('metrics (null과 0을 섞지 않는다)', () => {
  it('null은 "데이터 없음"이고 0은 0이다', () => {
    expect(formatBytes(null)).toBe(NO_DATA);
    expect(formatBytes(0)).toBe('0 B');
    expect(formatRatio(null)).toBe(NO_DATA);
    expect(formatRatio(0)).toBe('0.0%');
    expect(formatFlag(null)).toBe(NO_DATA);
    expect(formatFlag(false)).toBe('아니오');
    expect(isKnown(0)).toBe(true);
    expect(isKnown(null)).toBe(false);
  });

  it('바이트 단위를 올린다', () => {
    expect(formatBytes(1024)).toBe('1.0 KiB');
    expect(formatBytesPerSec(1536)).toBe('1.5 KiB/s');
  });

  it('수집 상태가 ok가 아닌 프로세스를 골라낸다', () => {
    const snapshot = {
      collected_at: '2026-12-01T00:00:00Z',
      window_seconds: 1,
      processes: [
        { process: 'ingest', status: 'ok' },
        { process: 'store-lucene', status: 'not_configured' },
        { process: 'journal', status: 'unreachable' },
      ],
      stages: [],
      consumers: [],
      resources: [],
    } as unknown as PipelineSnapshot;
    expect(brokenProcesses(snapshot).map((p) => p.process)).toEqual([
      'store-lucene',
      'journal',
    ]);
    expect(isCollecting('ok')).toBe(true);
    expect(isCollecting('stale')).toBe(false);
  });
});
