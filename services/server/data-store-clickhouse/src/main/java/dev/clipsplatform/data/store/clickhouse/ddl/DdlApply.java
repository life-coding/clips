package dev.clipsplatform.data.store.clickhouse.ddl;

import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 이 빌드의 {@code create.sql}을 접속의 기본 DB에 돌린다(설정 {@code data.store.clickhouse.apply-ddl}, B9).
 *
 * <p><b>왜:</b> 스키마에 카테고리가 더해진 빌드(예: A23의 {@code log_auth_vpn})로 server·ingest를 바꾸면, 운영 중인 DB에는 그 테이블이
 * 없어 질의가 모두 실패했다(H20, 실제 스택). 생성물은 모든 문이 {@code IF NOT EXISTS}라 매번 돌려도 되므로, 켜 두면 기동만으로 따라온다.
 * 파일이 아니라 이 빌드가 가진 스키마 모델에서 만든다 — 배포물과 DDL이 어긋날 수 없다.
 *
 * <p><b>하지 않는 것:</b> 이미 있는 테이블의 정의를 바꾸지 않는다(정렬 키·MV 본문 변경은 다시 만들어야 한다 — schema/ddl/clickhouse/README.md §2).
 *
 * <p>스레드 안전하다. 한 프로세스에서 같은 접속(URL·DB)에는 한 번만 돈다 — server는 저장과 조회가 각각 접속을 만든다.
 */
public final class DdlApply {

    private static final Set<String> APPLIED = ConcurrentHashMap.newKeySet();

    private DdlApply() {
    }

    /**
     * 돌린다. 문 하나라도 실패하면 멈추고 던진다 — 테이블이 빠진 채로 기동하면 질의·저장이 뒤늦게 실패하므로 기동을 막는 편이 낫다.
     *
     * @param key 같은 프로세스에서 두 번 돌지 않게 가르는 이름(URL·DB). 비밀정보를 넣지 않는다
     * @return 돌린 문 수. 이 프로세스에서 이미 돌렸으면 0
     * @throws UncheckedIOException 문이 실패했다. 메시지에 문 번호와 ClickHouse 오류가 있다
     */
    public static int applyOnce(String key, ClickHouseConnection connection, StorageLayout layout) {
        if (!APPLIED.add(key)) {
            return 0;
        }
        List<String> statements = new ClickHouseDdl(layout).createStatements();
        for (int i = 0; i < statements.size(); i++) {
            try {
                connection.execute(statements.get(i));
            } catch (IOException e) {
                APPLIED.remove(key);
                throw new UncheckedIOException("create.sql 문 " + (i + 1) + "/" + statements.size() + " 실패", e);
            }
        }
        return statements.size();
    }
}
