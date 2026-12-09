/**
 * 콘텐츠 화면 경로(J14 `#/board/<id>`). 흐린 메뉴(SC-D4)를 그리는 것은 poc-console content-board.test.tsx가 본다
 * (이 패키지에는 화면 테스트 도구가 없다).
 */
import { describe, expect, it } from 'vitest';
import { contentBoardId, contentBoardPath, isKnownPath } from '../nav.ts';

describe('콘텐츠 화면 경로', () => {
  it('id 규칙에 맞는 경로만 콘텐츠 화면이다(주소는 외부 입력)', () => {
    expect(contentBoardPath('monitor.ddos')).toBe('/board/monitor.ddos');
    expect(contentBoardId('/board/monitor.ddos')).toBe('monitor.ddos');
    expect(contentBoardId('/board/Monitor.DDOS')).toBeNull();
    expect(contentBoardId('/board/../system')).toBeNull();
    expect(contentBoardId('/board/single')).toBeNull();
    expect(contentBoardId('/monitor/devices')).toBeNull();
  });

  it('화면 목록이 오기 전에도 콘텐츠 경로는 아는 경로다(새로고침해도 기본 화면으로 튀지 않는다)', () => {
    expect(isKnownPath('/board/analysis.target')).toBe(true);
    expect(isKnownPath('/board/x')).toBe(false);
  });
});
