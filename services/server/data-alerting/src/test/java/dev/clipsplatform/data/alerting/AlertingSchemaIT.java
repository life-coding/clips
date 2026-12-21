package dev.clipsplatform.data.alerting;

// 수신 설정(data-ingest-config)이 data 스키마를 먼저 채운 뒤에도 알람 마이그레이션이 V1부터 적용되는지(PR #294 CI 회귀).

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class AlertingSchemaIT {

    @Test
    void migratesIntoNonEmptyDataSchema() throws Exception {
        DataSource dataSource = AlertingFixture.fresh();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA data");
            statement.execute("CREATE TABLE data.other_module_table (id int)");
        }
        AlertingSchema.migrate(dataSource);
        AlertingSchema.migrate(dataSource);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT to_regclass('data.alert') IS NOT NULL")) {
            rows.next();
            assertTrue(rows.getBoolean(1));
        }
    }
}
