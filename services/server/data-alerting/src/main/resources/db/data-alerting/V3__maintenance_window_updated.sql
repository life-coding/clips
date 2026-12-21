-- 유지보수 창 고치기 기록 (작업 H33, alerting.yaml MaintenanceWindow.updated_at, PUT /api/v1/maintenance-windows/{id}).
-- 이전 행은 고친 적이 없으니 빈 값이다.
ALTER TABLE data.maintenance_window ADD COLUMN updated_at timestamptz;
ALTER TABLE data.maintenance_window ADD COLUMN updated_by text;
-- 지난 창 보기(include_ended=true)는 시작 늦은 순이다(alerting.yaml listMaintenanceWindows).
CREATE INDEX maintenance_window_tenant_start ON data.maintenance_window (tenant_id, starts_at, id);
