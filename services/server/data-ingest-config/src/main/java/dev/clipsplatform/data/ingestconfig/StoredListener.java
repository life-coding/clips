package dev.clipsplatform.data.ingestconfig;

// 저장된 리스너 (PostgreSQL data.listener, spec/openapi/ingest-config.yaml SnapshotListener).

import java.time.Instant;
import java.util.Optional;

/**
 * 저장된 리스너. 불변이다.
 *
 * @param id server가 정한 번호(권고 {@code <protocol>-<port>})
 * @param name 이름
 * @param protocol 프로토콜
 * @param bind 바인드 주소
 * @param port 포트
 * @param tlsProfile TLS 프로필
 * @param recvBufferBytes 수신 버퍼
 * @param enabled 사용 여부
 * @param targetInstance 열 ingest. 비면 모두
 * @param revision 마지막으로 바꾼 설정 리비전
 * @param createdAt 만든 시각
 * @param updatedAt 바꾼 시각
 */
public record StoredListener(String id, String name, String protocol, String bind, int port,
        Optional<String> tlsProfile, Optional<Integer> recvBufferBytes, boolean enabled,
        Optional<String> targetInstance, long revision, Instant createdAt, Instant updatedAt) {

    /** 이 instance의 ingest가 여는 리스너인가(target_instance가 비었거나 같다). */
    public boolean openedBy(Optional<String> instance) {
        return targetInstance.isEmpty() || targetInstance.equals(instance);
    }
}
