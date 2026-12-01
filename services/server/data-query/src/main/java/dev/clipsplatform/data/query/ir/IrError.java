package dev.clipsplatform.data.query.ir;

/**
 * IR 검증 오류 한 건. spec/openapi/common.yaml의 {@code ProblemItem}로 옮겨 담는다.
 *
 * @param pointer 요청 본문 안의 위치 (RFC 6901 JSON Pointer)
 * @param reason 사람이 읽는 이유
 */
public record IrError(String pointer, String reason) {
}
