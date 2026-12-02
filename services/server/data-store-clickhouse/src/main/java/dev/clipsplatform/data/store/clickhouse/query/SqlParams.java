package dev.clipsplatform.data.store.clickhouse.query;

import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 질의 하나의 매개변수. IR 값은 <b>전부 여기로</b> 들어가고 SQL에는 {@code {pN:Type}} 자리표만 남는다
 * (docs/coding-rules.md §3.2, SQL 주입 방지). 타입 이름은 이 패키지의 상수만 쓴다.
 *
 * <p>스레드 안전하지 않다. 질의 하나를 만드는 동안만 쓴다.
 */
final class SqlParams {

    private final Map<String, String> values = new LinkedHashMap<>();

    /**
     * 값을 더하고 자리표를 돌려준다.
     *
     * @param chType ClickHouse 타입(이 패키지의 상수)
     * @param text   ClickHouse 매개변수 형식의 값. String은 이 메서드가 이스케이프한다
     */
    String add(String chType, String text) {
        String name = "p" + values.size();
        values.put(name, chType.equals("String") ? ClickHouseConnection.escapeParam(text) : text);
        return "{" + name + ":" + chType + "}";
    }

    Map<String, String> values() {
        return Collections.unmodifiableMap(values);
    }
}
