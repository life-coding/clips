// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

/**
 * 영구히 저장할 수 없는 레코드 하나.
 *
 * @param offset 그 레코드의 Journal offset
 * @param reason 이유. 런너가 경고 로그에 그대로 남기므로 비밀정보를 넣지 않는다
 */
public record RejectedRecord(long offset, String reason) {}
