/**
 * 아직 내용이 없는 대메뉴의 빈 상태 화면 (J10): Dashboard › Overview, Report › Reports.
 *
 * 사용자 결정(2026-12-06): Dashboard·Monitor는 보안 관리 장비 정보 중심이고, PoC에서 내용이 없으면 빈 상태 화면(무엇이 들어올지 한 줄)으로 둔다.
 * J8 빈 상태 문법(아이콘 · 제목 · 한 줄 · 동작)을 쓰고, 지금 볼 수 있는 화면으로 가는 링크를 동작 자리에 둔다.
 */
import { EmptyState, Icon, Page, type IconName } from '@web/design-system';
import { PATHS } from '@web/shell';

interface PlaceholderLink {
  readonly href: string;
  readonly label: string;
  readonly icon: IconName;
}

function Placeholder({
  icon,
  title,
  detail,
  links,
}: {
  readonly icon: IconName;
  readonly title: string;
  readonly detail: string;
  readonly links: readonly PlaceholderLink[];
}) {
  return (
    <Page>
      <div className="ds-card">
        <EmptyState icon={icon} title={title} detail={detail}>
          <span className="ds-row">
            {links.map((link) => (
              <a key={link.href} className="ds-button ds-button--secondary" href={link.href}>
                <Icon name={link.icon} size="sm" />
                {link.label}
              </a>
            ))}
          </span>
        </EmptyState>
      </div>
    </Page>
  );
}

export function DashboardPage() {
  return (
    <Placeholder
      icon="layout-dashboard"
      title="보안 장비 대시보드는 준비 중이다"
      detail="방화벽·IPS·DDoS 장비의 차단·탐지 추이, 상위 위협, 장비 상태 요약이 여기 들어온다."
      links={[
        { href: `#${PATHS.search}`, label: '로그 검색', icon: 'search' },
        { href: `#${PATHS.monitorDevices}`, label: '장비 수신 상태', icon: 'shield' },
        { href: `#${PATHS.ingestionStatus}`, label: '수신 파이프라인', icon: 'gauge' },
        { href: `#${PATHS.monitorSystem}`, label: '시스템 상태', icon: 'heart-pulse' },
      ]}
    />
  );
}

export function ReportPage() {
  return (
    <Placeholder
      icon="file-text"
      title="보고서는 준비 중이다"
      detail="기간별 차단·탐지 요약, 장비별 수신 현황 같은 정기·요청 보고서가 여기 들어온다."
      links={[{ href: `#${PATHS.stats}`, label: '통계로 집계하기', icon: 'chart-column' }]}
    />
  );
}
