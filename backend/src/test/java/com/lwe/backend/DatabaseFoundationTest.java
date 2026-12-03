package com.lwe.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
@Transactional
class DatabaseFoundationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void postgisAndPgvectorExtensionsAreInstalled() {
        List<String> extensions = jdbc.queryForList(
                "SELECT extname FROM pg_extension WHERE extname IN ('postgis', 'vector')", String.class);
        assertThat(extensions).containsExactlyInAnyOrder("postgis", "vector");
    }

    @Test
    void v1MigrationAppliedSuccessfully() {
        Integer applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success", Integer.class);
        assertThat(applied).isEqualTo(1);
    }

    @Test
    void healthRowIsSeededByMigration() {
        Integer rows = jdbc.queryForObject(
                "SELECT count(*) FROM system_health WHERE id = 1 AND schema_version = 'V1'", Integer.class);
        assertThat(rows).isEqualTo(1);
    }

    @Test
    void healthTableRejectsAdditionalRows() {
        assertThatThrownBy(() -> jdbc.update("INSERT INTO system_health (id, schema_version) VALUES (2, 'X')"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
