-- 알람의 묶인 발동 횟수 (작업 H33, alerting.yaml AlertFields.fire_count, alerting.md §4.3.3·AL-D28).
-- 출처: lead 2026-12-22, J31 #325 CF-D12 — 화면의 "묶인 건수". count(이벤트 수 합)와 다른 수다.
--
-- 기존 행은 1로 둔다: 지금까지 몇 번 묶였는지는 남아 있지 않다. 알람을 만든 발동 하나는 확실하다.
ALTER TABLE data.alert ADD COLUMN fire_count bigint NOT NULL DEFAULT 1 CHECK (fire_count >= 1);
