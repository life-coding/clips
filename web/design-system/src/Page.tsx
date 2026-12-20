/**
 * 페이지 틀(J8 레이아웃 규칙 1). 모든 화면이 같은 세 층을 쓴다:
 *
 * 1. 페이지 머리말 — shell이 그린다(제목 + 화면 동작 `PageTools`).
 * 2. 도구 줄 — 이 컴포넌트의 `toolbar`. 질의·기간·필터, 또는 화면의 맥락(스트림 상태·instance 고르기)을 둔다.
 *    왼쪽은 "무엇을 보는가"(조건·맥락), 오른쪽 끝은 그 조건의 동작(실행·새로 고침)이다.
 * 3. 본문 — 12열 그리드(`ds-g12`)가 들어가는 자리. 여백 16px, 패널 사이 12px로 고정한다.
 *
 * 화면 끝까지 붙는 앱형 화면(검색)은 이 틀 대신 같은 치수의 자기 배치를 쓴다(search.css).
 */
import type { ReactNode } from 'react';

export interface PageProps {
  /** 도구 줄. 없으면 그리지 않는다(본문이 머리말 바로 아래에서 시작한다). */
  readonly toolbar?: ReactNode;
  /** 도구 줄 아래, 본문 위의 상태 줄(오류·취소 알림). 본문 그리드의 정렬을 흐트러뜨리지 않게 따로 둔다. */
  readonly status?: ReactNode;
  readonly children: ReactNode;
}

export function Page({ toolbar, status, children }: PageProps) {
  return (
    <div className="page-bleed ds-page">
      {toolbar !== undefined && <div className="ds-page__toolbar">{toolbar}</div>}
      <div className="ds-page__content">
        {status !== undefined && status !== null && status !== false && <div className="ds-page__status">{status}</div>}
        {children}
      </div>
    </div>
  );
}

/** 도구 줄 안의 자리. `grow`는 남는 폭을 차지한다(질의 입력 등). `end`는 오른쪽 끝으로 민다. */
export function ToolbarSlot({
  children,
  grow = false,
  end = false,
}: {
  readonly children: ReactNode;
  readonly grow?: boolean;
  readonly end?: boolean;
}) {
  const classes = ['ds-page__slot'];
  if (grow) classes.push('ds-page__slot--grow');
  if (end) classes.push('ds-page__slot--end');
  return <div className={classes.join(' ')}>{children}</div>;
}
