/**
 * `spec/openapi/`에서 생성한 타입과, 그 명세를 그대로 호출하는 클라이언트.
 *
 * 화면은 이 패키지만 쓴다. 경로·필드 이름을 화면에 적지 않는다.
 */
export * from './config.js';
export * from './engines.js';
export * from './freshness.js';
export * from './problem.js';
export * from './http.js';
export * from './connection.js';
export * from './data-query.js';
export * from './jobs.js';
export * from './ops-metrics.js';
export * from './pipeline-stream.js';
export * from './metrics.js';
export * from './datetime.js';
export * from './history.js';
export * from './examples.js';
export * from './log-onboarding.js';
export * from './unmatched-stream.js';
export type { components as DataQueryComponents } from './generated/data-query.js';
export type { components as OpsMetricsComponents } from './generated/ops-metrics.js';
export type { components as LogOnboardingComponents } from './generated/log-onboarding.js';
export * from './device-registry.js';
export * from './ingest-config.js';
export type { components as DeviceRegistryComponents } from './generated/device-registry.js';
export type { components as IngestConfigComponents } from './generated/ingest-config.js';
export * from './content.js';
export type { components as ContentComponents } from './generated/content.js';
export * from './alerting.js';
export * from './access.js';
export * from './auth-events.js';
export * from './audit.js';
export * from './forwarding.js';
export * from './reports.js';
export * from './system.js';
export type { components as AlertingComponents } from './generated/alerting.js';
export type { components as AccessComponents } from './generated/access.js';
export type { components as AuditComponents } from './generated/audit.js';
export type { components as ForwardingComponents } from './generated/forwarding.js';
export type { components as ReportsComponents } from './generated/reports.js';
export * from './severity.js';
export type { components as SystemComponents } from './generated/system.js';
