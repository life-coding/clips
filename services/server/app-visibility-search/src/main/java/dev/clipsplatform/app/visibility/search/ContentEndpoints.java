package dev.clipsplatform.app.visibility.search;

// GET /api/v1/content/boards, GET /api/v1/content/boards/{boardId} (작업 H14), GET /api/v1/content/entities (H16, S11-IA).
// 출처: spec/openapi/content.yaml.
//
// 펼치기(이름 → 코드, 상수, 조건 합치기, enabled·availability)는 data-query의 ContentBoards가 한다. 이 클래스는 HTTP 모양
// (파라미터 검증, ETag/304, JSON)만 맡는다(ADR-0001). 위젯 데이터 경로는 두지 않는다 — 화면이 stats/query·logs/search·
// devices/status를 직접 부른다(SC-D6, spec/content/README.md §6).

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.content.ContentBoards;
import dev.clipsplatform.data.query.content.ContentPack;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;

/**
 * 콘텐츠 화면 엔드포인트. 불변이고 {@link ContentBoards}가 스레드 안전하므로 스레드 안전하다.
 *
 * <p><b>권한.</b> 두 경로의 {@code x-permission}은 {@value #PERMISSION}(lead 잠정 CT-Q2)이다. v0 server에는 인증·권한
 * 검사가 아직 없다(H4 결정, 다른 엔드포인트와 같다) — 권한 검사가 생기면 {@link QueryApi}의 경로 분기에서 이 값을 본다.
 */
final class ContentEndpoints {

    /** content.yaml {@code x-permission}. CT-Q2 lead 잠정. */
    static final String PERMISSION = "content:board:read";

    static final String BOARDS_PATH = "/api/v1/content/boards";
    static final String BOARD_PREFIX = BOARDS_PATH + "/";
    static final String ENTITIES_PATH = "/api/v1/content/entities";

    /** 목록 질의 인자 이름(content.yaml {@code menu}). */
    static final String MENU = "menu";

    /** 응답 버퍼 처음 크기. 화면 하나(위젯 4~7개)가 수 KB다. 어림값이다. */
    private static final int BUFFER_HINT = 8 * 1024;

    private final ContentBoards boards;

    ContentEndpoints(ContentBoards boards) {
        this.boards = boards;
    }

    /**
     * {@code GET /api/v1/content/boards}.
     *
     * @throws QueryException {@code menu}가 {@code MenuSection}이 아니면 400
     */
    ApiResponse list(ApiRequest request, QueryCaller caller) throws QueryException {
        Optional<String> menu = request.queryParameter(MENU);
        if (menu.isPresent() && !ContentBoards.MENU_SECTIONS.contains(menu.get())) {
            throw JsonRequests.badRequest(MENU, "menu는 " + String.join(", ", ContentBoards.MENU_SECTIONS)
                    + " 중 하나다: " + SafeText.safe(menu.get()));
        }
        return respond(request, caller, boards.list(menu, caller.tenantId()));
    }

    /**
     * {@code GET /api/v1/content/boards/{boardId}}.
     *
     * @param boardId 경로의 화면 ID. 아직 검증하지 않은 외부 입력이다
     * @throws QueryException ID가 {@code ContentId} 규칙과 다르면 400, 그런 화면이 없으면 404
     */
    ApiResponse board(ApiRequest request, String boardId, QueryCaller caller) throws QueryException {
        if (boardId.length() > ContentPack.ID_MAX_LENGTH || !ContentPack.ID_PATTERN.matcher(boardId).matches()) {
            throw JsonRequests.badRequest("boardId", "화면 ID는 " + ContentPack.ID_PATTERN.pattern() + " 꼴, "
                    + ContentPack.ID_MAX_LENGTH + "자 이내다: " + SafeText.safe(boardId));
        }
        JsonObject body = boards.board(boardId, caller.tenantId()).orElseThrow(
                () -> new IrException(ProblemTypes.NOT_FOUND, "boardId", "그런 화면이 없다: " + boardId));
        return respond(request, caller, body);
    }

    /**
     * {@code GET /api/v1/content/entities}(README §4.19). 인자가 없다 — 테넌트와 무관한 콘텐츠 팩 값이다.
     */
    ApiResponse entities(ApiRequest request, QueryCaller caller) {
        return respond(request, caller, boards.entities());
    }

    /**
     * 본문을 쓰고 ETag를 붙인다.
     *
     * <p>ETag는 본문의 SHA-256이다. content.yaml은 "콘텐츠 팩 버전 + 테넌트의 등록 장비 유형 집합에서 나온 불투명 값"이라
     * 하는데, 본문에는 그 둘(pack_version, enabled)과 함께 위젯 사용 가능 여부(엔진·필드 레지스트리)도 들어 있다. 본문에서
     * 만들면 셋 중 무엇이 바뀌어도 태그가 바뀌고, 따로 조합하다 빠뜨릴 일이 없다. 본문은 64화면 상한 안의 작은 값이다.
     */
    private static ApiResponse respond(ApiRequest request, QueryCaller caller, JsonObject body) {
        StringBuilder out = new StringBuilder(BUFFER_HINT);
        body.writeTo(new JsonWriter(out));
        String text = out.toString();
        String etag = EntityTags.quote("sha256-" + sha256(text));
        if (EntityTags.notModified(request, etag)) {
            return ApiResponse.notModified(caller.requestId(), etag);
        }
        return ApiResponse.json(text, caller.requestId(), etag);
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // 모든 JDK가 SHA-256을 갖춰야 한다(MessageDigest 명세). 없으면 실행 환경의 결함이다.
            throw new IllegalStateException("SHA-256을 쓸 수 없다", e);
        }
    }
}
