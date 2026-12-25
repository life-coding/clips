package dev.clipsplatform.app.visibility.ops;

// 일별 저장 사용량의 원천 (작업 H39 할 일 5, ST-K6, ops-metrics.yaml getStorageDailyUsage).
// 저장소마다 재는 법이 달라(ClickHouse = system.parts의 일 파티션) 조립(bootstrap)이 구현을 꽂는다. 이 모듈은 저장소를 모른다.

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

/** 저장소의 일별 크기. 구현은 여러 요청 스레드가 함께 불러도 안전해야 한다. */
public interface StorageUsage {

    /**
     * {@code from}(UTC 날, 포함)부터의 날별 원본 크기와 롤업·상태 표 크기.
     *
     * @return 데이터가 있는 날만(없는 날은 부르는 쪽이 0으로 채운다)
     * @throws IOException 저장소에 묻지 못했다
     */
    Measured since(LocalDate from) throws IOException;

    /** 날 하나. */
    record Day(LocalDate day, long bytes, long rows) {
    }

    /** 한 번 잰 값. */
    record Measured(List<Day> days, long rollupBytes) {

        public Measured {
            days = List.copyOf(days);
        }
    }
}
