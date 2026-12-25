package dev.clipsplatform.platform.backup;

// PostgreSQL 표를 행 단위로 꺼내고 넣는다(설정 백업 §4.6). 칸 모양은 표마다 쓰지 않고 카탈로그에서 읽는다 — 모듈이 칸을 더해도
// (추가형 이관) 이 코드는 그대로다.
//
// 값은 모두 PostgreSQL의 **글 표현**(`칸::text`)으로 꺼내고, 넣을 때 `CAST(? AS <형>)`으로 되돌린다. 모든 PostgreSQL 형은 글 입출력이
// 있어 jsonb·배열·timestamptz·bytea가 한 길로 왕복한다. 식별자(표·칸 이름)는 바인딩할 수 없어 SQL에 넣는다 — 표 이름은 범위가 준 코드
// 상수(무늬 검사), 칸 이름·형은 카탈로그(pg_attribute)에서 온 값이고 따옴표로 감싼다(coding-rules §3.2 "식별자는 허용 목록").

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 상태가 없다. 연결은 호출자가 가진다(트랜잭션 경계도 호출자가 정한다). */
@SuppressFBWarnings(value = {"SQL_NONCONSTANT_STRING_PASSED_TO_EXECUTE",
        "SQL_PREPARED_STATEMENT_GENERATED_FROM_NONCONSTANT_STRING"},
        justification = "식별자(표·칸 이름·형)는 바인딩할 수 없다. 표 이름은 범위의 코드 상수(QUALIFIED 무늬), 칸 이름·형은 카탈로그 값이고"
                + " 따옴표로 감싼다. 값은 모두 바인딩한다(파일 머리 주석)")
final class TableCopier {

    /** 한 번에 보내는 INSERT 묶음 크기. 설정 표는 작다 — 왕복 수만 줄인다. */
    private static final int BATCH = 500;

    /** 카탈로그가 준 형 이름의 허용 글자. 우리 표의 형(`character varying(64)`, `text[]`, `timestamp with time zone`)이 다 든다. */
    private static final Pattern TYPE = Pattern.compile("^[a-z0-9 _\\[\\](),.\"]{1,128}$");

    private TableCopier() {
    }

    /** 칸 하나(넣을 수 있는 칸만 — 생성 칸·지운 칸 제외). */
    record Column(String name, String type) {
    }

    /** 꺼낸 표. */
    record Exported(byte[] jsonl, long rows, long secretsMissing, long secrets) {
    }

    /** 넣은 표. */
    record Imported(long rows, long secretsSealed) {
    }

    static boolean exists(Connection connection, String table) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            statement.setString(1, table);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }

    /** 넣을 수 있는 칸(순서 = 표의 칸 순서). 표가 없으면 빈 목록. */
    static List<Column> columns(Connection connection, String table) throws SQLException {
        if (!exists(connection, table)) {
            return List.of();
        }
        List<Column> columns = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT a.attname, format_type(a.atttypid, a.atttypmod)"
                + " FROM pg_attribute a WHERE a.attrelid = to_regclass(?) AND a.attnum > 0 AND NOT a.attisdropped"
                + " AND a.attgenerated = '' ORDER BY a.attnum")) {
            statement.setString(1, table);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String type = rows.getString(2);
                    if (!TYPE.matcher(type).matches()) {
                        // 우리 이관이 만든 표에는 없는 형이다. 모르는 형을 SQL에 넣지 않는다.
                        throw new SQLException(table + "의 칸 형을 다룰 수 없다");
                    }
                    columns.add(new Column(rows.getString(1), type));
                }
            }
        }
        return columns;
    }

    /**
     * Flyway 이력 표의 마지막 성공 판(정수 판만). 표가 없으면 0 — 그 범위의 이관이 한 번도 돌지 않았다.
     */
    static long schemaVersion(Connection connection, String historyTable) throws SQLException {
        if (!exists(connection, historyTable)) {
            return 0;
        }
        try (Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT coalesce(max(CAST(version AS bigint)), 0) FROM "
                        + qualified(historyTable) + " WHERE success AND version ~ '^[0-9]{1,9}$'")) {
            return rows.next() ? rows.getLong(1) : 0;
        }
    }

    static long count(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT count(*) FROM " + qualified(table))) {
            return rows.next() ? rows.getLong(1) : 0;
        }
    }

    /**
     * 표 전체를 jsonl로 꺼낸다. 비밀 칸은 장비 키로 풀어 평문으로 둔다 — 풀 수 없으면 null로 두고 센다(§4.6.3 "장비 키를 잃음").
     *
     * @throws BackupException {@code INVALID_FILE} 행 수가 상한을 넘는다(만든 백업을 어디서도 복원할 수 없게 되므로 만들지 않는다)
     */
    static Exported export(Connection connection, BackupTable table, SecretCodec codec) throws SQLException {
        List<Column> columns = columns(connection, table.name());
        if (columns.isEmpty()) {
            throw new SQLException("백업할 표가 없다: " + table.name());
        }
        StringBuilder select = new StringBuilder("SELECT ");
        for (int i = 0; i < columns.size(); i++) {
            select.append(i == 0 ? "" : ", ").append(quote(columns.get(i).name())).append("::text");
        }
        select.append(" FROM ").append(qualified(table.name()));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long rowCount = 0;
        long missing = 0;
        long secrets = 0;
        try (Statement statement = connection.createStatement()) {
            // 큰 표를 한 번에 메모리로 올리지 않는다(트랜잭션 안이라 커서로 읽힌다).
            statement.setFetchSize(BATCH);
            try (ResultSet rows = statement.executeQuery(select.toString())) {
                StringBuilder line = new StringBuilder();
                while (rows.next()) {
                    if (++rowCount > BackupArchive.MAX_ROWS_PER_TABLE) {
                        throw new BackupException(BackupException.Kind.INVALID_FILE, "표 " + table.name()
                                + "의 행 수가 백업 상한 " + BackupArchive.MAX_ROWS_PER_TABLE + "을 넘는다");
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 0; i < columns.size(); i++) {
                        String name = columns.get(i).name();
                        String value = rows.getString(i + 1);
                        if (value != null && table.secretColumns().contains(name)) {
                            secrets++;
                            Optional<String> plain = codec.reveal(value);
                            if (plain.isEmpty()) {
                                missing++;
                            }
                            value = plain.orElse(null);
                        }
                        row.put(name, value == null ? Json.NULL : value);
                    }
                    line.setLength(0);
                    Json.append(line, row);
                    line.append('\n');
                    out.writeBytes(line.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
        }
        return new Exported(out.toByteArray(), rowCount, missing, secrets);
    }

    static void deleteAll(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM " + qualified(table));
        }
    }

    /** 복원 동안 다른 쓰기(화면·내부 경로)가 끼어들지 않게 잠근다. 읽기도 잠깐 막힌다 — 복원은 몇 초다. */
    static void lock(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("LOCK TABLE " + qualified(table) + " IN ACCESS EXCLUSIVE MODE");
        }
    }

    /**
     * jsonl 행을 넣는다. 백업의 칸은 지금 표의 칸이어야 한다(호출자가 먼저 검사한다). 백업에 없는 칸은 표의 기본값이 된다.
     *
     * @param expectedRows manifest의 행 수. 줄 수가 다르면 거절한다
     * @throws BackupException {@code INVALID_FILE} 줄 모양·행 수가 틀렸다
     */
    static Imported insert(Connection connection, BackupTable table, List<Column> current, byte[] jsonl, long expectedRows,
            SecretCodec codec) throws SQLException {
        Map<String, String> types = new LinkedHashMap<>();
        for (Column column : current) {
            types.put(column.name(), column.type());
        }
        List<String> lines = lines(jsonl);
        if (lines.size() != expectedRows) {
            throw invalid("표 " + table.name() + "의 줄 수가 manifest와 다르다");
        }
        long sealed = 0;
        List<String> order = null;
        PreparedStatement statement = null;
        try {
            int pending = 0;
            for (String line : lines) {
                Map<String, Object> row;
                try {
                    row = Json.parseObject(line);
                } catch (IllegalArgumentException e) {
                    throw invalid("표 " + table.name() + "의 행을 읽을 수 없다");
                }
                if (order == null) {
                    order = new ArrayList<>(row.keySet());
                    statement = connection.prepareStatement(insertSql(table.name(), order, types));
                } else if (!order.equals(new ArrayList<>(row.keySet()))) {
                    throw invalid("표 " + table.name() + "의 행마다 칸이 다르다");
                }
                for (int i = 0; i < order.size(); i++) {
                    Object value = row.get(order.get(i));
                    if (value == Json.NULL) {
                        statement.setNull(i + 1, java.sql.Types.VARCHAR);
                    } else if (value instanceof String text) {
                        if (table.secretColumns().contains(order.get(i))) {
                            text = codec.seal(text);
                            sealed++;
                        }
                        statement.setString(i + 1, text);
                    } else {
                        throw invalid("표 " + table.name() + "의 값이 글 또는 null이 아니다");
                    }
                }
                statement.addBatch();
                if (++pending == BATCH) {
                    statement.executeBatch();
                    pending = 0;
                }
            }
            if (statement != null && pending > 0) {
                statement.executeBatch();
            }
        } finally {
            if (statement != null) {
                statement.close();
            }
        }
        return new Imported(lines.size(), sealed);
    }

    private static String insertSql(String table, List<String> columns, Map<String, String> types) {
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(qualified(table)).append(" (");
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            String name = columns.get(i);
            String type = types.get(name);
            if (type == null) {
                throw invalid("표 " + table + "에 이 장비가 모르는 칸이 있다");
            }
            sql.append(i == 0 ? "" : ", ").append(quote(name));
            values.append(i == 0 ? "" : ", ").append("CAST(? AS ").append(type).append(')');
        }
        // 식별 칸(GENERATED ALWAYS AS IDENTITY)에도 백업의 값을 그대로 넣는다 — 다른 표가 그 ID를 가리킨다.
        return sql.append(") OVERRIDING SYSTEM VALUE VALUES (").append(values).append(')').toString();
    }

    /** jsonl → 줄. 빈 마지막 줄은 버린다. 행 수 상한을 넘으면 거절한다. */
    static List<String> lines(byte[] jsonl) {
        String text = new String(jsonl, StandardCharsets.UTF_8);
        List<String> lines = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = text.indexOf('\n', start);
            if (end < 0) {
                end = text.length();
            }
            if (end > start) {
                lines.add(text.substring(start, end));
                if (lines.size() > BackupArchive.MAX_ROWS_PER_TABLE) {
                    throw invalid("표의 행 수가 상한 " + BackupArchive.MAX_ROWS_PER_TABLE + "을 넘는다");
                }
            }
            start = end + 1;
        }
        return lines;
    }

    /** 독립 시퀀스의 지금 값. */
    static BackupArchive.SequenceValue readSequence(Connection connection, String sequence) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT last_value, is_called FROM " + qualified(sequence))) {
            if (!rows.next()) {
                throw new SQLException("시퀀스를 읽을 수 없다: " + sequence);
            }
            return new BackupArchive.SequenceValue(sequence, rows.getLong(1), rows.getBoolean(2));
        }
    }

    static void writeSequence(Connection connection, BackupArchive.SequenceValue value) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT setval(to_regclass(?), ?, ?)")) {
            statement.setString(1, value.name());
            statement.setLong(2, value.lastValue());
            statement.setBoolean(3, value.isCalled());
            statement.execute();
        }
    }

    /**
     * 칸에 딸린 시퀀스(bigserial·OWNED BY)를 넣은 값 뒤로 민다 — 다음 새 행이 넣은 ID와 부딪치지 않게. 이미 더 앞서 있으면 그대로 둔다.
     */
    static void advanceOwnedSequences(Connection connection, String table, List<Column> columns) throws SQLException {
        for (Column column : columns) {
            String sequence;
            try (PreparedStatement statement = connection.prepareStatement("SELECT pg_get_serial_sequence(?, ?)")) {
                statement.setString(1, table);
                statement.setString(2, column.name());
                try (ResultSet rows = statement.executeQuery()) {
                    sequence = rows.next() ? rows.getString(1) : null;
                }
            }
            if (sequence == null) {
                continue;
            }
            long max;
            try (Statement statement = connection.createStatement();
                    ResultSet rows = statement.executeQuery("SELECT coalesce(max(" + quote(column.name()) + ")::bigint, 0) FROM "
                            + qualified(table))) {
                max = rows.next() ? rows.getLong(1) : 0;
            }
            if (max <= 0) {
                continue;
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT setval(to_regclass(?), greatest(?, coalesce(pg_sequence_last_value(to_regclass(?)), 0)), true)")) {
                statement.setString(1, sequence);
                statement.setLong(2, max);
                statement.setString(3, sequence);
                statement.execute();
            }
        }
    }

    /** 칸 이름 집합(검사용). */
    static Set<String> names(List<Column> columns) {
        Set<String> names = new java.util.LinkedHashSet<>();
        for (Column column : columns) {
            names.add(column.name());
        }
        return names;
    }

    /** 백업 jsonl 첫 줄의 칸 이름. 행이 없으면 빈 목록. */
    static List<String> backupColumns(byte[] jsonl) {
        List<String> lines = lines(jsonl);
        if (lines.isEmpty()) {
            return List.of();
        }
        try {
            return new ArrayList<>(Json.parseObject(lines.get(0)).keySet());
        } catch (IllegalArgumentException e) {
            throw invalid("백업 표의 행을 읽을 수 없다");
        }
    }

    static String qualified(String table) {
        if (!BackupSection.QUALIFIED.matcher(table).matches()) {
            throw new IllegalArgumentException("표 이름 무늬 밖: " + table);
        }
        int dot = table.indexOf('.');
        return quote(table.substring(0, dot)) + "." + quote(table.substring(dot + 1));
    }

    static String quote(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    private static BackupException invalid(String message) {
        return new BackupException(BackupException.Kind.INVALID_FILE, message);
    }
}
