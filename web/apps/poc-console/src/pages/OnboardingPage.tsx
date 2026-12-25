/**
 * System › Ingestion › Log types (`/system/ingestion/log-types`, J10) — 로그 유형 등록. docs/ui/log-onboarding.md, 작업 J5.
 *
 * 한 경로 안에서 목록 ↔ 작업대가 바뀐다. 어느 쪽인지는 해시 질의(`?c=`, `?t=`, `?tab=`)가 정한다 —
 * 새로고침·링크 공유가 된다. 질의 값은 사용자가 고칠 수 있으므로 model.ts의 `readView`가 검증한다.
 *
 * 권한: server가 수신 설정 관리자만 연다(D6). 화면은 403을 받으면 ProblemView로 그대로 보인다.
 */
import { useEffect, useState } from 'react';
import { OnboardingList } from '../onboarding/OnboardingList.tsx';
import { Workbench } from '../onboarding/Workbench.tsx';
import { readView, viewHref, type OnboardingView } from '../onboarding/model.ts';
import '../onboarding/onboarding.css';

function currentView(): OnboardingView {
  return readView(globalThis.location?.hash ?? '');
}

export function OnboardingPage() {
  const [view, setView] = useState<OnboardingView>(currentView);

  useEffect(() => {
    const onChange = (): void => setView(currentView());
    window.addEventListener('hashchange', onChange);
    return () => window.removeEventListener('hashchange', onChange);
  }, []);

  switch (view.kind) {
    case 'list':
      return (
        <OnboardingList
          tab={view.tab}
          onTab={(tab) => {
            globalThis.location.hash = viewHref({ kind: 'list', tab });
          }}
        />
      );
    case 'candidate':
      // key: 다른 후보로 옮기면 버퍼·편집 상태를 새로 시작한다.
      return <Workbench key={`c:${view.candidateId}`} subject={{ kind: 'candidate', candidateId: view.candidateId }} />;
    case 'logType':
      return <Workbench key={`t:${view.logTypeId}`} subject={{ kind: 'logType', logTypeId: view.logTypeId }} />;
    case 'paste':
      return <Workbench key="paste" subject={{ kind: 'paste' }} />;
    default: {
      const unreachable: never = view;
      throw new Error(`모르는 화면: ${JSON.stringify(unreachable)}`);
    }
  }
}
