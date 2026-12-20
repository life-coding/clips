package dev.clipsplatform.data.store.clickhouse.ddl;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code create.sql}·{@code drop.sql}을 문 하나씩으로 가른다.
 *
 * <p>ClickHouse HTTP 인터페이스는 요청 하나에 문 하나만 받는다. 생성물은 "문 안에 세미콜론이 없고, 문은
 * 세미콜론 + 줄바꿈으로 끝난다"를 지키므로({@link ClickHouseDdl}) SQL을 해석하지 않고 가를 수 있다.
 * Go 쪽(D1)도 같은 규칙으로 가르면 된다.
 *
 * <p>상태가 없어 스레드 안전하다.
 */
public final class DdlStatements {

    private DdlStatements() {
    }

    /**
     * 가른다. {@code --}로 시작하는 줄(주석)과 빈 문은 버린다.
     *
     * @param script 생성물 내용
     * @return 문 목록. 끝의 세미콜론은 뺀다
     */
    public static List<String> split(String script) {
        StringBuilder withoutComments = new StringBuilder();
        for (String line : script.split("\n", -1)) {
            if (!line.strip().startsWith("--")) {
                withoutComments.append(line).append('\n');
            }
        }
        List<String> statements = new ArrayList<>();
        for (String part : withoutComments.toString().split(";\n", -1)) {
            String statement = part.strip();
            if (!statement.isEmpty()) {
                statements.add(statement);
            }
        }
        return List.copyOf(statements);
    }
}
