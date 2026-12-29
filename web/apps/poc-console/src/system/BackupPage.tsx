/**
 * System › 설정 백업(`/system/backup`, OP2 T12·OP-R13~R16, operations.md §2 S3). 목록 + 오른쪽 상세(J36 틀 — 행을 누르면 화면을 떠나지 않고 옆 패널).
 *
 * - 목록: 장비에 둔 설정 백업(최근 N개). 만든 것·올린 것(다른 장비의 파일 — 암호로 열기 전에는 "확인 안 됨").
 * - 만들기: 백업 암호 두 번(12자 이상). 암호는 저장하지 않는다 — 잃으면 그 파일을 열 수 없다. 화면 상태에만 잠깐 두고 보낸 뒤 지운다.
 * - 상세: 받기(파일), 범위별 건수, **복원**(암호 → 미리 보기: 범위별 백업 건수 ↔ 지금 건수, 판 호환 → 확인 → 실행 — 범위를 통째로 바꾸고
 *   모든 세션을 끊는다 → 다시 로그인), 지우기.
 * - 최상위 관리자만(system.yaml §6 — 백업에 모든 계정 해시·비밀 값이 들어 있다). 다른 계정은 메뉴에 없고, 주소로 열면 "권한 없음".
 */
import { useCallback, useEffect, useMemo, useRef, useState, type ChangeEvent } from 'react';
import {
  ApiError,
  BACKUP_PASSWORD_MAX,
  BACKUP_PASSWORD_MIN,
  BACKUP_UPLOAD_MAX_BYTES,
  apiUrl,
  backupFileUrl,
  backupSectionLabel,
  createBackup,
  deleteBackup,
  formatBytes,
  listBackups,
  restoreBackup,
  sectionRows,
  uploadBackup,
  type Backup,
  type RestoreReport,
} from '@web/api-client';
import { Button, Card, DataTable, EmptyState, Flyout, Page, ProblemView, StatusBadge, useTableColumns, type TableColumn, type TableRow } from '@web/design-system';
import { useRequest } from '../hooks/useRequest.ts';
import { DetailList, FieldError, ListPanelHost } from '../pages/ListPanel.tsx';
import { useAuth } from '../access/AuthGate.tsx';
import { Denied, isForbidden } from '../access/Denied.tsx';
import { has } from '../access/model.ts';
import { instantText } from '../report/model.ts';
import './backup.css';

const COLUMNS: readonly TableColumn[] = [
  { key: 'created', label: '만든 때' },
  { key: 'origin', label: '출처' },
  { key: 'version', label: '원본 판' },
  { key: 'device', label: '만든 장비' },
  { key: 'size', label: '크기', numeric: true },
  {
    key: 'verified',
    label: '확인',
    render: (value) => <StatusBadge tone={value === '확인됨' ? 'good' : 'neutral'} label={String(value)} />,
  },
  { key: 'rows', label: '설정 건수', numeric: true },
];

const ORIGIN_LABELS: Readonly<Record<Backup['origin'], string>> = { created: '이 장비에서 만듦', uploaded: '올린 파일' };

/** 백업 암호 두 칸의 오류. 비어 있으면 보낼 수 있다. 화면 편의 — server가 다시 본다(422). */
export function passwordErrors(password: string, confirm: string): readonly string[] {
  const errors: string[] = [];
  if (password.length < BACKUP_PASSWORD_MIN) errors.push(`백업 암호는 ${BACKUP_PASSWORD_MIN}자 이상이다.`);
  if (password.length > BACKUP_PASSWORD_MAX) errors.push(`백업 암호는 ${BACKUP_PASSWORD_MAX}자 이하다.`);
  if (password !== confirm) errors.push('두 칸의 암호가 다르다.');
  return errors;
}

/** 목록 한 줄. */
export function backupRow(backup: Backup): TableRow {
  const rows = backup.sections.reduce((sum, section) => sum + sectionRows(section), 0);
  return {
    key: backup.id,
    values: {
      created: instantText(backup.created_at) ?? backup.created_at,
      origin: ORIGIN_LABELS[backup.origin],
      version: backup.product_version,
      device: backup.device_name,
      size: formatBytes(backup.size_bytes),
      verified: backup.verified ? '확인됨' : '확인 안 됨',
      rows: backup.sections.length === 0 ? '—' : rows.toLocaleString('ko-KR'),
    },
  };
}

/** 미리 보기의 범위 한 줄: 백업 건수 ↔ 지금 건수. */
export function restoreSectionText(section: RestoreReport['sections'][number]): { readonly backup: number; readonly current: number | null } {
  const backup = section.tables.reduce((sum, table) => sum + table.backup_rows, 0);
  const known = section.tables.every((table) => table.current_rows >= 0);
  const current = known ? section.tables.reduce((sum, table) => sum + table.current_rows, 0) : null;
  return { backup, current };
}

export function BackupPage() {
  const auth = useAuth();
  const allowed = auth === null || has(auth.session, 'account');
  const [selected, setSelected] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const [restored, setRestored] = useState<RestoreReport | null>(null);
  const cols = useTableColumns('system-backups', COLUMNS);
  const backups = useRequest(useCallback((signal: AbortSignal) => listBackups({ signal }), []));
  const upload = useRequest(useCallback((signal: AbortSignal, file: File) => uploadBackup(file, { signal }), []));
  const fileInput = useRef<HTMLInputElement>(null);
  const [uploadError, setUploadError] = useState<string | null>(null);
  const { run: load } = backups;

  useEffect(() => {
    if (allowed) void load();
  }, [allowed, load]);

  const list = useMemo(() => backups.data?.items ?? [], [backups.data]);
  // 올리기가 끝나면 목록을 다시 읽고 그 백업을 연다. 훅은 아래의 이른 반환보다 앞에 둔다(훅 규칙).
  useEffectOnUpload(upload.data, (uploaded) => {
    void load();
    setCreating(false);
    setSelected(uploaded.id);
  });
  if (!allowed || isForbidden(backups.error)) {
    return <Denied what="설정 백업·복원" need="최상위 관리자" kind={auth?.session.user.kind ?? null} />;
  }
  if (restored !== null) {
    return (
      <Page>
        <section className="bk-done" role="status">
          <h2>설정을 복원했다</h2>
          <p>
            {restored.device_name}에서 {instantText(restored.created_at)}에 만든 백업(판 {restored.product_version})으로 장비·리스너·로그 유형·알람·전송·계정·저장된 검색·보고서 예약을
            통째로 바꿨다. <strong>모든 세션이 끊겼다</strong> — 백업의 계정으로 다시 로그인한다.
          </p>
          {(restored.secrets_missing ?? 0) > 0 && (
            <p className="acc-banner acc-banner--warn">
              비밀 값 {restored.secrets_missing}개는 백업을 만든 장비에서 이미 풀 수 없었다 — 그 알림 채널·전송 규칙에 비밀번호·키를 다시 넣는다.
            </p>
          )}
          <p className="ds-text-muted">설정 파일(포트·Journal·디스크 상한)은 복원하지 않았다. 참고 사본: {restored.reference_files.join(', ') || '없음'}.</p>
          <Button icon="refresh-cw" onClick={() => globalThis.location.reload()}>
            다시 로그인
          </Button>
        </section>
      </Page>
    );
  }

  const current = selected === null ? null : (list.find((backup) => backup.id === selected) ?? null);
  const rows: readonly TableRow[] = list.map(backupRow);

  const choose = (event: ChangeEvent<HTMLInputElement>): void => {
    const file = event.target.files?.[0];
    event.target.value = '';
    setUploadError(null);
    if (file === undefined) return;
    if (file.size > BACKUP_UPLOAD_MAX_BYTES) {
      setUploadError(`파일이 ${formatBytes(BACKUP_UPLOAD_MAX_BYTES)}보다 크다 — 설정 백업 파일이 아니다.`);
      return;
    }
    void upload.run(file);
  };

  return (
    <ListPanelHost open={current !== null || creating}>
      <Page status={backups.error === null ? undefined : <ProblemView error={backups.error} />}>
        <div className="ds-g12">
          <Card
            list
            span={12}
            title="설정 백업"
            meta={backups.data === null ? undefined : `${list.length} / 보관 ${backups.data.keep}개`}
            hint="장비·리스너·로그 유형·알람 룰·알림 채널·전송 규칙·계정·보안 정책·저장된 검색·보고서 예약을 파일 하나로 묶어 백업 암호로 잠근다. 감사 기록·알람 이력은 넣지 않는다. 설정 파일은 참고 사본만 들어가고 복원하지 않는다."
            actions={
              <span className="lp-actions">
                <Button
                  icon="plus"
                  onClick={() => {
                    setSelected(null);
                    setCreating(true);
                  }}
                >
                  백업 만들기
                </Button>
                <Button variant="secondary" icon="folder-open" disabled={upload.pending} onClick={() => fileInput.current?.click()}>
                  {upload.pending ? '올리는 중…' : '파일 올리기'}
                </Button>
                <input ref={fileInput} className="bk-file" type="file" accept=".cbk,application/octet-stream" aria-label="백업 파일 고르기" onChange={choose} />
              </span>
            }
          >
            {uploadError !== null && <p className="acc-banner acc-banner--bad">{uploadError}</p>}
            {upload.error !== null && <ProblemView error={upload.error} />}
            {backups.data !== null && list.length === 0 ? (
              <EmptyState title="아직 백업이 없다" detail="장비를 바꾸거나 다시 설치할 때 설정을 옮기려면 백업을 만들어 받아 둔다." icon="database" />
            ) : (
              <DataTable
                label="설정 백업"
                columns={cols.columns}
                rows={rows}
                sort={cols.sort}
                onSortChange={cols.onSortChange}
                onReorder={cols.onReorder}
        control={cols.control}
                selectedKey={current?.id ?? null}
                onRowSelect={(row) => {
                  setCreating(false);
                  setSelected(row.key === selected ? null : row.key);
                }}
                empty={backups.pending ? '읽는 중…' : '백업이 없다.'}
              />
            )}
          </Card>
        </div>
      </Page>
      {creating && (
        <CreatePanel
          onClose={() => setCreating(false)}
          onCreated={(backup) => {
            setCreating(false);
            void load();
            setSelected(backup.id);
          }}
        />
      )}
      {current !== null && (
        <BackupPanel
          key={current.id}
          backup={current}
          onClose={() => setSelected(null)}
          onDeleted={() => {
            setSelected(null);
            void load();
          }}
          onPreviewed={() => void load()}
          onRestored={setRestored}
        />
      )}
    </ListPanelHost>
  );
}

/** 올리기가 끝나면 한 번 부른다(같은 결과로 두 번 부르지 않게 마지막 ID를 기억한다). */
function useEffectOnUpload(uploaded: Backup | null, onUploaded: (backup: Backup) => void): void {
  const seen = useRef<string | null>(null);
  useEffect(() => {
    if (uploaded !== null && seen.current !== uploaded.id) {
      seen.current = uploaded.id;
      onUploaded(uploaded);
    }
  });
}

function CreatePanel({ onClose, onCreated }: { readonly onClose: () => void; readonly onCreated: (backup: Backup) => void }) {
  const [password, setPassword] = useState('');
  const [confirm, setConfirm] = useState('');
  const [touched, setTouched] = useState(false);
  const create = useRequest(useCallback((signal: AbortSignal, secret: string) => createBackup(secret, { signal }), []));
  const errors = passwordErrors(password, confirm);
  const { data } = create;
  useEffect(() => {
    if (data !== null) {
      // 보낸 암호를 화면 상태에 남기지 않는다.
      setPassword('');
      setConfirm('');
      onCreated(data);
    }
  }, [data, onCreated]);

  return (
    <Flyout
      title="설정 백업 만들기"
      label="설정 백업 만들기"
      onClose={onClose}
      footer={
        <>
          <Button variant="secondary" onClick={onClose}>
            닫기
          </Button>
          <Button
            icon="database"
            disabled={create.pending}
            onClick={() => {
              setTouched(true);
              if (errors.length === 0) void create.run(password);
            }}
          >
            {create.pending ? '만드는 중…' : '만들기'}
          </Button>
        </>
      }
    >
      <p className="acc-banner acc-banner--warn">
        백업 암호를 <strong>저장하지 않는다</strong>. 잃으면 이 파일을 아무도 열 수 없다 — 안전한 곳에 따로 적어 둔다. 파일에는 알림 채널·전송 규칙의 비밀 값과 모든 계정의
        비밀번호 해시가 들어 있다.
      </p>
      <label className="ds-field">
        <span>백업 암호({BACKUP_PASSWORD_MIN}자 이상)</span>
        <input className="ds-input" type="password" autoComplete="new-password" maxLength={BACKUP_PASSWORD_MAX} value={password} onChange={(event) => setPassword(event.target.value)} />
      </label>
      <label className="ds-field">
        <span>한 번 더</span>
        <input
          className="ds-input"
          type="password"
          autoComplete="new-password"
          maxLength={BACKUP_PASSWORD_MAX}
          value={confirm}
          onChange={(event) => setConfirm(event.target.value)}
          onBlur={() => setTouched(true)}
        />
      </label>
      <FieldError messages={touched ? errors : undefined} />
      {create.error !== null && <ProblemView error={create.error} />}
    </Flyout>
  );
}

function BackupPanel({
  backup,
  onClose,
  onDeleted,
  onPreviewed,
  onRestored,
}: {
  readonly backup: Backup;
  readonly onClose: () => void;
  readonly onDeleted: () => void;
  readonly onPreviewed: () => void;
  readonly onRestored: (report: RestoreReport) => void;
}) {
  const [restoring, setRestoring] = useState(false);
  const remove = useRequest(useCallback((signal: AbortSignal, backupId: string) => deleteBackup(backupId, { signal }), []));
  const { pending: deleting } = remove;
  return (
    <Flyout
      title={`설정 백업 · ${instantText(backup.created_at) ?? backup.id}`}
      label={`설정 백업 ${backup.id}`}
      onClose={onClose}
      subhead={
        <span className="lp-actions">
          <StatusBadge tone={backup.verified ? 'good' : 'neutral'} label={backup.verified ? '확인됨' : '확인 안 됨'} />
          <span className="ds-text-muted">{backup.id}</span>
        </span>
      }
      footer={
        <>
          <a className="ds-button ds-button--secondary" href={apiUrl(backupFileUrl(backup.id))} download={`${backup.id}.cbk`}>
            받기
          </a>
          <Button icon="refresh-cw" onClick={() => setRestoring((open) => !open)}>
            복원…
          </Button>
          <Button
            variant="danger"
            disabled={deleting}
            onClick={() => {
              if (!globalThis.confirm('이 장비에서 백업을 지운다(받아 둔 파일은 그대로다). 지울까요?')) return;
              void remove.run(backup.id).then(onDeleted);
            }}
          >
            지우기
          </Button>
        </>
      }
    >
      {remove.error !== null && <ProblemView error={remove.error} />}
      {restoring && <RestoreBox backup={backup} onPreviewed={onPreviewed} onRestored={onRestored} />}
      <div className="lp-section">
        <h3 className="ds-section-title">백업</h3>
        <DetailList
          items={[
            { label: '출처', value: ORIGIN_LABELS[backup.origin] },
            { label: '만든 때', value: instantText(backup.created_at) },
            { label: '장비에 놓인 때', value: instantText(backup.stored_at) },
            { label: '만든 사람', value: backup.created_by ?? (backup.origin === 'created' ? '명령(clips-backup)' : null) },
            { label: '원본 판', value: backup.product_version },
            { label: '만든 장비', value: backup.device_name },
            { label: '크기', value: formatBytes(backup.size_bytes) },
            { label: '형식 판', value: String(backup.format_version) },
          ]}
        />
        {!backup.verified && (
          <p className="ds-card__hint">올린 파일의 판·장비·시각은 파일 머리에 적힌 값이다 — 미리 보기에서 암호로 열면 확인된다.</p>
        )}
      </div>
      <div className="lp-section">
        <h3 className="ds-section-title">범위별 건수</h3>
        {backup.sections.length === 0 ? (
          <p className="ds-text-muted">미리 보기에서 암호로 열면 보인다.</p>
        ) : (
          <table className="acc-diff">
            <thead>
              <tr>
                <th>범위</th>
                <th>스키마 판</th>
                <th>건수</th>
              </tr>
            </thead>
            <tbody>
              {backup.sections.map((section) => (
                <tr key={section.name}>
                  <td>{backupSectionLabel(section.name)}</td>
                  <td>{section.schema_version}</td>
                  <td>{sectionRows(section).toLocaleString('ko-KR')}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
    </Flyout>
  );
}

/** 복원: 암호 → 미리 보기 → 확인 → 실행(OP-R15·R16). */
function RestoreBox({
  backup,
  onPreviewed,
  onRestored,
}: {
  readonly backup: Backup;
  readonly onPreviewed: () => void;
  readonly onRestored: (report: RestoreReport) => void;
}) {
  const [password, setPassword] = useState('');
  const [agreed, setAgreed] = useState(false);
  const preview = useRequest(useCallback((signal: AbortSignal, secret: string) => restoreBackup(backup.id, secret, 'preview', { signal }), [backup.id]));
  const apply = useRequest(useCallback((signal: AbortSignal, secret: string) => restoreBackup(backup.id, secret, 'apply', { signal }), [backup.id]));
  const report = preview.data;
  const { data: applied } = apply;
  useEffect(() => {
    if (report !== null) onPreviewed();
    // 미리 보기 결과가 바뀔 때만 목록을 다시 읽는다(올린 파일이 "확인됨"이 된다).
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [report]);
  useEffect(() => {
    if (applied !== null && applied.applied) {
      setPassword('');
      onRestored(applied);
    }
  }, [applied, onRestored]);
  const wrongPassword = preview.error instanceof ApiError && preview.error.problem?.type === 'urn:problem:platform.backup.wrong-password-or-corrupt';

  return (
    <div className="bk-box" role="group" aria-label="복원">
      <h3 className="ds-section-title">복원 — 지금 설정을 통째로 바꾼다</h3>
      <label className="ds-field">
        <span>백업 암호</span>
        <input
          className="ds-input"
          type="password"
          autoComplete="off"
          maxLength={BACKUP_PASSWORD_MAX}
          value={password}
          onChange={(event) => {
            setPassword(event.target.value);
            preview.reset();
            setAgreed(false);
          }}
        />
      </label>
      <span className="lp-actions">
        <Button variant="secondary" disabled={preview.pending || password.length < BACKUP_PASSWORD_MIN} onClick={() => void preview.run(password)}>
          {preview.pending ? '여는 중…' : '미리 보기'}
        </Button>
      </span>
      {wrongPassword ? (
        <p className="acc-banner acc-banner--bad" role="alert">
          백업 암호가 틀렸거나 파일이 깨졌다.
        </p>
      ) : (
        preview.error !== null && <ProblemView error={preview.error} />
      )}
      {report !== null && (
        <>
          <p className={report.compatible ? 'acc-banner acc-banner--good' : 'acc-banner acc-banner--bad'} role="status">
            {report.compatible
              ? `이 장비에서 복원할 수 있다 — ${report.device_name}에서 ${instantText(report.created_at) ?? ''}에 만든 판 ${report.product_version}의 백업.`
              : '이 장비가 복원할 수 없는 백업이다.'}
          </p>
          {report.problems.length > 0 && (
            <ul className="bk-problems">
              {report.problems.map((problem) => (
                <li key={problem}>{problem}</li>
              ))}
            </ul>
          )}
          <table className="acc-diff">
            <thead>
              <tr>
                <th>범위</th>
                <th>백업 건수</th>
                <th>지금 건수(없어진다)</th>
              </tr>
            </thead>
            <tbody>
              {report.sections.map((section) => {
                const counts = restoreSectionText(section);
                return (
                  <tr key={section.name}>
                    <td>{backupSectionLabel(section.name)}</td>
                    <td>{counts.backup.toLocaleString('ko-KR')}</td>
                    <td>{counts.current === null ? '—' : counts.current.toLocaleString('ko-KR')}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          <p className="ds-card__hint">
            설정 파일은 복원하지 않는다(참고 사본: {report.reference_files.join(', ') || '없음'}). 감사 기록·알람 이력은 그대로 남는다.
            {(report.secrets_missing ?? 0) > 0 && ` 비밀 값 ${report.secrets_missing}개는 원본 장비에서 이미 풀 수 없었다 — 복원 뒤 다시 넣는다.`}
          </p>
          {report.compatible && (
            <>
              <label className="bk-agree">
                <input type="checkbox" checked={agreed} onChange={(event) => setAgreed(event.target.checked)} />
                지금 설정을 통째로 바꾸고 <strong>모든 사용자의 로그인을 끊는다</strong>(나도 다시 로그인한다).
              </label>
              <span className="lp-actions">
                <Button variant="danger" disabled={!agreed || apply.pending} onClick={() => void apply.run(password)}>
                  {apply.pending ? '복원하는 중…' : '덮어쓰고 복원'}
                </Button>
              </span>
            </>
          )}
          {apply.error !== null && <ProblemView error={apply.error} />}
        </>
      )}
    </div>
  );
}
