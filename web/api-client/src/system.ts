/**
 * 시스템 정보·설정 백업·복원 (spec/openapi/system.yaml, 작업 OP2). Monitor › System(운영 정보)과 System › Backup 화면이 쓴다.
 *
 * 타입은 생성물에서 온다. 여기서는 경로와 호출 모양만 둔다.
 * 권한(system.yaml §6): 시스템 정보는 `view`, 백업·복원은 전부 `account`(최상위 관리자) — 백업에 모든 계정 해시와 비밀 값이 들어 있다.
 * 백업 암호는 요청 본문에만 싣는다. 화면 상태·로그·주소에 남기지 않는다.
 */
import { getJson, sendBytes, sendJson, type RequestOptions } from './http.js';
import type { components } from './generated/system.js';

type Schemas = components['schemas'];

export type SystemInfo = Schemas['SystemInfo'];
export type SystemTimeZone = Schemas['SystemTimeZone'];
export type UpgradeResult = Schemas['UpgradeResult'];
export type UpgradeOutcome = UpgradeResult['outcome'];
export type Backup = Schemas['Backup'];
export type BackupSection = Schemas['BackupSection'];
export type BackupListResponse = Schemas['BackupListResponse'];
export type RestoreReport = Schemas['RestoreReport'];
export type RestoreSection = Schemas['RestoreSection'];
export type RestoreMode = Schemas['RestoreRequest']['mode'];

/** 백업 암호 길이(system.yaml `BackupPassword`). 화면이 먼저 알려 주는 편의이고 막는 것은 server다(422). */
export const BACKUP_PASSWORD_MIN = 12;
export const BACKUP_PASSWORD_MAX = 128;

/** 올리는 파일 상한(system.yaml §5). 넘으면 보내지 않고 알린다. */
export const BACKUP_UPLOAD_MAX_BYTES = 64 * 1024 * 1024;

const backupPath = (backupId: string, rest = ''): string => `/api/v1/system/backups/${encodeURIComponent(backupId)}${rest}`;

export function getSystemInfo(options?: RequestOptions): Promise<SystemInfo> {
  return getJson('/api/v1/system/info', options);
}

export function listBackups(options?: RequestOptions): Promise<BackupListResponse> {
  return getJson('/api/v1/system/backups', options);
}

export function getBackup(backupId: string, options?: RequestOptions): Promise<Backup> {
  return getJson(backupPath(backupId), options);
}

/** 만들기(감사). 암호는 저장하지 않는다 — 잃으면 그 파일을 열 수 없다. */
export function createBackup(password: string, options?: RequestOptions): Promise<Backup> {
  return sendJson('POST', '/api/v1/system/backups', { password }, options);
}

/** 다른 장비의 파일 올리기. 머리만 확인한다(`verified: false`) — 내용은 미리 보기에서 암호로 연다. */
export function uploadBackup(file: Blob, options?: RequestOptions): Promise<Backup> {
  return sendBytes('/api/v1/system/backups/uploads', file, options);
}

export function deleteBackup(backupId: string, options?: RequestOptions): Promise<void> {
  return sendJson('DELETE', backupPath(backupId), undefined, options);
}

/** 받는 주소. 브라우저가 직접 받게 링크만 준다(jobs.ts `exportDownloadUrl`과 같은 이유). 감사에 남는다. */
export function backupFileUrl(backupId: string): string {
  return backupPath(backupId, '/file');
}

/**
 * 복원. `preview`는 아무것도 바꾸지 않는다. `apply`는 범위를 통째로 바꾸고 **모든 세션을 끊는다** — 응답 뒤 다음 요청은 401이다.
 */
export function restoreBackup(backupId: string, password: string, mode: RestoreMode, options?: RequestOptions): Promise<RestoreReport> {
  return sendJson('POST', '/api/v1/system/restore', { backup_id: backupId, password, mode }, options);
}

/** 범위 이름의 사람이 읽는 이름(system.yaml `BackupSection.name`). 모르는 이름은 그대로 보인다 — 판이 오르며 범위가 는다. */
export const BACKUP_SECTION_LABELS: Readonly<Record<string, string>> = Object.freeze({
  iam: '계정·보안 정책',
  device: '장비',
  'ingest-config': '리스너·장비 유형·로그 유형',
  alerting: '알람 룰·채널·유지보수 창',
  forwarding: '전송 규칙',
  report: '보고서 예약',
});

export function backupSectionLabel(name: string): string {
  return BACKUP_SECTION_LABELS[name] ?? name;
}

/** 업그레이드 결과의 사람이 읽는 이름과 색조(design-system `StatusTone`). */
export const UPGRADE_OUTCOME_LABELS: Readonly<Record<UpgradeOutcome, string>> = Object.freeze({
  succeeded: '올림',
  rolled_back: '되돌림',
  failed: '되돌림 실패',
});

export const UPGRADE_OUTCOME_TONES: Readonly<Record<UpgradeOutcome, 'good' | 'warning' | 'critical'>> = Object.freeze({
  succeeded: 'good',
  rolled_back: 'warning',
  failed: 'critical',
});

/** 범위 하나의 행 수 합. */
export function sectionRows(section: BackupSection): number {
  return section.tables.reduce((sum, table) => sum + table.rows, 0);
}

// ---------------------------------------------------------------- 원본 보관 기간 (system.yaml §7, FX11)

export type RetentionSettings = Schemas['RetentionSettings'];
export type LogRetention = Schemas['LogRetention'];
export type RollupRetention = Schemas['RollupRetention'];
export type RetentionUpdate = Schemas['RetentionUpdate'];
export type RetentionPreview = Schemas['RetentionPreview'];
export type RetentionChange = Schemas['RetentionChange'];

/** 바꿀 수 있는 일수 범위(system.yaml `RetentionDays` — 기술 범위). 화면이 먼저 알려 주는 편의이고 막는 것은 server다(422). */
export const RETENTION_MIN_DAYS = 1;
export const RETENTION_MAX_DAYS = 3650;

/** 보기(`view`). 묶음마다 설정 일수·실제 보관 일수(가장 오래된 날), 롤업 보관(보기만). */
export function getRetention(options?: RequestOptions): Promise<RetentionSettings> {
  return getJson('/api/v1/system/retention', options);
}

/** 바꾸면 바로 지워질 양(`account`). 아무것도 바꾸지 않는다. */
export function previewRetention(logs: Readonly<Record<string, number>>, options?: RequestOptions): Promise<RetentionPreview> {
  return sendJson('POST', '/api/v1/system/retention/preview', { logs }, options);
}

/**
 * 바꾸기(`account`, 감사). 지울 날이 생기는 줄이기는 `confirmDelete`가 참이어야 한다 — 아니면 409 `data.retention.confirm-required`.
 * 화면은 먼저 {@link previewRetention}으로 지울 양을 보이고 사람이 확인한 뒤 참으로 보낸다.
 */
export function updateRetention(
  logs: Readonly<Record<string, number>>,
  confirmDelete: boolean,
  options?: RequestOptions,
): Promise<RetentionSettings> {
  return sendJson('PUT', '/api/v1/system/retention', { logs, confirm_delete: confirmDelete }, options);
}
