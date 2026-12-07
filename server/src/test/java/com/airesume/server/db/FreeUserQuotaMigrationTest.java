package com.airesume.server.db;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 免费用户六项额度迁移与初始化 schema 一致性测试。
 */
class FreeUserQuotaMigrationTest {

    private static final String MIGRATION_PATH = "db/migrations/TASK_90_FREE_USER_QUOTA_100.sql";

    @Test
    void shouldKeepFreeUserQuotaMigrationScopedToNonAdminUsers() throws Exception {
        String migration = readSql(MIGRATION_PATH);

        assertAll(
                () -> assertTrue(migration.contains("INNER JOIN `sys_user` u")),
                () -> assertTrue(migration.contains("u.`role` <> 9")),
                () -> assertTrue(migration.contains("GREATEST(q.`interview_quota`, 100)")),
                () -> assertTrue(migration.contains("GREATEST(q.`resume_quota`, 100)")),
                () -> assertTrue(migration.contains("GREATEST(q.`free_polish_left`, 100)")),
                () -> assertTrue(migration.contains("GREATEST(q.`free_jd_match_left`, 100)")),
                () -> assertTrue(migration.contains("GREATEST(q.`free_template_left`, 100)")),
                () -> assertTrue(migration.contains("GREATEST(q.`free_offer_left`, 100)"))
        );
    }

    @Test
    void shouldUseOneHundredAsEveryFreeQuotaSchemaDefault() throws Exception {
        String schema = readSql("db/schema.sql");

        assertAll(
                () -> assertTrue(schema.contains("`interview_quota` INT NOT NULL DEFAULT 100")),
                () -> assertTrue(schema.contains("`resume_quota` INT NOT NULL DEFAULT 100")),
                () -> assertTrue(schema.contains("`free_polish_left` INT NOT NULL DEFAULT 100")),
                () -> assertTrue(schema.contains("`free_jd_match_left` INT NOT NULL DEFAULT 100")),
                () -> assertTrue(schema.contains("`free_template_left` INT NOT NULL DEFAULT 100")),
                () -> assertTrue(schema.contains("`free_offer_left` INT NOT NULL DEFAULT 100"))
        );
    }

    private String readSql(String path) throws Exception {
        return Files.readString(Path.of(path), StandardCharsets.UTF_8);
    }
}
