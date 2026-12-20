package dev.clipsplatform.data.query.fields;

import java.util.List;

/**
 * 실행 중 설정(적용된 사용자 로그 유형)의 장비 고유 칸 공급원(H13). 필드 목록({@link LayeredFieldRegistry})과 저장소
 * 엔진의 칸 위치표가 <b>같은 공급원</b>을 본다 — 검증은 통과했는데 엔진이 칸을 못 찾는 일이 없게.
 *
 * <p>구현은 스레드 안전해야 한다. {@link #version()}은 요청마다 불리므로 싸야 한다(메모리 값). {@link #deviceFields()}는
 * 버전이 바뀔 때만 불린다.
 */
public interface RuntimeFieldSource {

    /** 칸 목록이 바뀔 수 있을 때마다 달라지는 값(설정 리비전). */
    long version();

    /** 지금 칸 목록. */
    List<RuntimeDeviceField> deviceFields();

    /** 실행 중 칸이 없는 공급원(설정 저장소를 구성하지 않은 server). */
    RuntimeFieldSource NONE = new RuntimeFieldSource() {
        @Override
        public long version() {
            return 0;
        }

        @Override
        public List<RuntimeDeviceField> deviceFields() {
            return List.of();
        }
    };

    /** 공급원을 받아 쓰는 것(저장소 엔진). 설정 저장소가 엔진보다 늦게 열리므로 나중에 넘긴다. */
    interface Aware {
        void useRuntimeFields(RuntimeFieldSource source);
    }
}
