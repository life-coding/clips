/**
 * Monitor › System의 "운영 정보" 카드(OP2 T12, operations.md §4.8 OP-R17): 판·프로파일·Journal 모드·시스템 시간대·최근 백업·마지막 업그레이드.
 *
 * - 값은 server가 설치·업그레이드 명령이 쓴 파일에서 읽는다(`GET /api/v1/system/info`). 모르면(개발 실행) "알 수 없음".
 * - **시스템 시간대**(J40 요청): 보고서 기간·예약 시각을 세는 시간대다. 브라우저 시간대와 다르면 둘 다 적는다 — 화면의 시각은 브라우저 시간대다.
 * - 서버 시각과 브라우저 시각이 1분 넘게 다르면 알린다(검색 기간이 어긋난다).
 * - 업그레이드는 명령으로만 한다(OP-Q5) — 여기는 결과만 보인다. 백업 화면은 최상위 관리자만 연다(링크도 그때만).
 */
import { useCallback, useEffect } from 'react';
import { UPGRADE_OUTCOME_LABELS, UPGRADE_OUTCOME_TONES, getSystemInfo, type SystemInfo } from '@web/api-client';
import { Card, HelpTip, MetricList, ProblemView, StatusBadge, type MetricItem } from '@web/design-system';
import { PATHS } from '@web/shell';
import { useRequest } from '../hooks/useRequest.ts';
import { instantText } from '../report/model.ts';

/** 다시 읽는 간격. 판·백업 시각은 자주 바뀌지 않는다. */
const REFRESH_MS = 60_000;
/** 서버·브라우저 시계 차이 경고선. 검색 기간을 분 단위로 고르므로 1분이면 결과가 달라질 수 있다. */
const CLOCK_SKEW_WARN_MS = 60_000;

const JOURNAL_LABELS: Readonly<Record<NonNullable<SystemInfo['journal_mode']>, string>> = {
  performance: '성능(메모리 + 디스크)',
  durable: '안정(디스크)',
};

/** 브라우저의 지금 UTC 차이(`+09:00`). */
export function browserOffset(now: Date = new Date()): string {
  const minutes = -now.getTimezoneOffset();
  const sign = minutes < 0 ? '-' : '+';
  const abs = Math.abs(minutes);
  return `${sign}${String(Math.floor(abs / 60)).padStart(2, '0')}:${String(abs % 60).padStart(2, '0')}`;
}

/** 시간대 칸: `Asia/Seoul (UTC+09:00)`, 브라우저와 다르면 뒤에 브라우저 값. */
export function timeZoneText(info: Pick<SystemInfo, 'time_zone'>, browser: string = browserOffset()): string {
  const system = `${info.time_zone.id} (UTC${info.time_zone.utc_offset})`;
  return browser === info.time_zone.utc_offset ? system : `${system} — 이 브라우저는 UTC${browser}`;
}

/**
 * Journal 모드별 유실 가능 범위(J46, 최종 점검 ST-K3·ST-K7). 숫자는 C8 측정·계산(docs/poc/journal-mode-compare.md, tasks/C8.md 결과),
 * 모드 바꾸기는 operations.md §4.4·C10(`MigrateMode`). 유실은 Journal에 들어온 뒤 기준이다 — 정상 종료·강제 종료(kill -9)는 두 모드 모두 0.
 * `line`은 늘 보이는 한 줄, `detail`은 ⓘ.
 */
export const JOURNAL_LOSS: Readonly<Record<NonNullable<SystemInfo['journal_mode']>, { readonly line: string; readonly detail: string }>> = {
  performance: {
    line: '정상 종료·프로세스 재시작은 유실 0. 전원 장애·OS 비정상 종료 때는 아직 디스크에 쓰지 않은 몫을 잃을 수 있다',
    detail:
      '성능 모드는 받은 로그를 메모리(tmpfs)에 먼저 쓰고 저장이 끝난 몫부터 디스크에서 지운다. 전원이 나가면 메모리에만 있던 몫(평소 수 초~수십 초분, 저장이 밀리면 더 — 상한은 tmpfs 70%)을 잃는다. 소비자 위치는 디스크에 남아 다시 읽을 때 중복은 생기지 않는다.',
  },
  durable: {
    line: '전원 장애 때도 마지막 확정(약 0.2초분) 뒤만 잃을 수 있다. 대신 쓰기가 느려진다',
    detail:
      '안정 모드는 0.2초마다 디스크에 확정(fsync)한다. 전원 장애 때 잃을 수 있는 것은 마지막 확정 뒤의 몫뿐이다(2만 EPS면 약 4천 건). 디스크 확정을 기다리므로 쓰기가 느려지고, 많이 받을 때는 수신이 밀릴 수 있다.',
  },
};

/** 모드 바꾸기 안내(ⓘ 끝). */
export const JOURNAL_SET_MODE =
  '바꾸기: sudo clips-ctl journal set-mode <performance|durable> — 수신을 잠깐 멈추고, 다음 수신 시작 때 Journal을 새 위치로 자동으로 옮긴다(유실·중복 0).';

/** 운영 정보 줄. 화면과 시험이 같이 쓴다. */
export function systemInfoItems(info: SystemInfo, nowMs: number = Date.now(), browser: string = browserOffset()): readonly MetricItem[] {
  const skew = Math.abs(Date.parse(info.server_time) - nowMs);
  const upgrade = info.last_upgrade;
  const items: MetricItem[] = [
    { label: '판', value: info.version ?? null, hint: '/opt/clips/current가 가리키는 판' },
    { label: '프로파일', value: info.profile ?? null, hint: '장비 크기(S·M·L) — 설치 때 정함' },
    {
      label: 'Journal 모드',
      value: info.journal_mode === null ? null : JOURNAL_LABELS[info.journal_mode],
    },
    {
      label: '시스템 시간대',
      value: timeZoneText(info, browser),
      hint: '보고서 기간·예약 시각·달력 단위(어제·지난주·지난달)를 이 시간대로 센다',
      ...(browser === info.time_zone.utc_offset ? {} : { tone: 'warning' as const, toneLabel: '브라우저와 다름' }),
    },
    {
      label: '서버 시각',
      value: instantText(info.server_time),
      ...(Number.isFinite(skew) && skew > CLOCK_SKEW_WARN_MS ? { tone: 'warning' as const, toneLabel: `${Math.round(skew / 1000)}초 어긋남`, hint: '서버와 이 PC의 시계가 다르다 — 시간 동기(chrony)를 본다' } : {}),
    },
    {
      label: '최근 설정 백업',
      value: info.last_backup === null ? '없음' : instantText(info.last_backup.created_at),
      hint: info.last_backup === null ? '장비 교체에 대비해 System › Backup에서 만들어 둔다' : info.last_backup.id,
      ...(info.last_backup === null ? { tone: 'warning' as const, toneLabel: '백업 없음' } : {}),
    },
  ];
  items.push(
    upgrade === null
      ? { label: '마지막 업그레이드', value: '없음' }
      : {
          label: '마지막 업그레이드',
          value: `${upgrade.from_version} → ${upgrade.to_version} · ${UPGRADE_OUTCOME_LABELS[upgrade.outcome]} · ${instantText(upgrade.finished_at) ?? ''}`,
          ...(upgrade.reason === null || upgrade.reason === undefined ? {} : { hint: upgrade.reason }),
          ...(upgrade.outcome === 'succeeded' ? {} : { tone: UPGRADE_OUTCOME_TONES[upgrade.outcome] === 'critical' ? ('critical' as const) : ('warning' as const), toneLabel: UPGRADE_OUTCOME_LABELS[upgrade.outcome] }),
        },
  );
  return items;
}

export function SystemInfoCard({ canBackup }: { readonly canBackup: boolean }) {
  const info = useRequest(useCallback((signal: AbortSignal) => getSystemInfo({ signal }), []));
  const { run } = info;
  useEffect(() => {
    void run();
    const timer = setInterval(() => {
      if (globalThis.document?.hidden !== true) void run();
    }, REFRESH_MS);
    return () => clearInterval(timer);
  }, [run]);
  const upgrade = info.data?.last_upgrade ?? null;
  return (
    <Card
      span={12}
      title="운영 정보"
      hint="판·프로파일·Journal 모드는 설치·업그레이드 명령이 정한다(화면에서 바꾸지 않는다). 업그레이드는 sudo clips-upgrade <번들>, 되돌림은 --rollback."
      actions={upgrade === null ? undefined : <StatusBadge tone={UPGRADE_OUTCOME_TONES[upgrade.outcome]} label={UPGRADE_OUTCOME_LABELS[upgrade.outcome]} />}
    >
      {info.error !== null && <ProblemView error={info.error} />}
      {info.data !== null && (
        <div className="mon-sysinfo">
          <MetricList items={systemInfoItems(info.data)} />
          {info.data.journal_mode !== null && <JournalLossNote mode={info.data.journal_mode} />}
        </div>
      )}
      {canBackup && (
        <a className="mon-summary-link__more" href={`#${PATHS.systemBackup}`}>
          설정 백업·복원
        </a>
      )}
    </Card>
  );
}

/** Journal 모드 옆 유실 가능 범위 한 줄 + ⓘ(긴 설명·모드 바꾸기). */
export function JournalLossNote({ mode }: { readonly mode: NonNullable<SystemInfo['journal_mode']> }) {
  const loss = JOURNAL_LOSS[mode];
  return (
    <p className="mon-journal-loss">
      <span>
        Journal {JOURNAL_LABELS[mode]}: {loss.line}
      </span>
      <HelpTip label="Journal 모드 유실 범위">
        <span>{loss.detail}</span> <span>{JOURNAL_SET_MODE}</span>
      </HelpTip>
    </p>
  );
}
