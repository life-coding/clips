package dev.clipsplatform.device.registry;

// 설정 백업 범위 "device" — 장비 대장·식별 키·HTTP 수집 토큰(해시만) (docs/spec/operations.md §4.6.1).
// 장비 ID 시퀀스 값까지 옮긴다 — 지운 장비의 ID를 새 장비가 다시 받지 않게(로그의 device_id가 다른 장비를 가리키지 않게).

import dev.clipsplatform.platform.backup.BackupSection;
import dev.clipsplatform.platform.backup.BackupTable;
import java.util.List;

/** 상태가 없다. 리비전 올리기는 같은 설정 리비전을 쓰는 수신 설정 범위(ingest-config)가 복원 끝에 한 번 한다. */
public final class DeviceBackupSection implements BackupSection {

    @Override
    public String name() {
        return "device";
    }

    @Override
    public String historyTable() {
        return DeviceSchema.SCHEMA + "." + DeviceSchema.HISTORY_TABLE;
    }

    @Override
    public List<BackupTable> tables() {
        return List.of(BackupTable.of("device.device"), BackupTable.of("device.device_match_key"),
                BackupTable.of("device.device_token"), BackupTable.of("device.device_log_type"));
    }

    @Override
    public List<String> sequences() {
        return List.of("device.device_id_seq");
    }
}
