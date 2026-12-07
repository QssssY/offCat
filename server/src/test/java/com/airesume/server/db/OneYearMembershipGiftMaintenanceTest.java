package com.airesume.server.db;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一年会员存量赠送维护脚本的事务、幂等性与管理员排除规则测试。
 */
class OneYearMembershipGiftMaintenanceTest {

    private static final String SCRIPT_PATH = "db/maintenance/grant_one_year_membership.sql";

    @Test
    void shouldGrantMembershipIdempotentlyAndExcludeAdmins() throws Exception {
        String migration = readSql(SCRIPT_PATH);

        assertAll(
                () -> assertTrue(migration.contains("START TRANSACTION")),
                () -> assertTrue(migration.contains("COMMIT")),
                () -> assertTrue(migration.contains("u.`role` <> 9")),
                () -> assertTrue(migration.contains("FROM `sys_user` u\nINNER JOIN `tmp_one_year_membership_gift_users` gift_user ON gift_user.`id` = u.`id`\nWHERE u.`is_deleted` = 0\n  AND u.`role` <> 9")),
                () -> assertTrue(migration.contains("'vip_year'")),
                () -> assertTrue(migration.contains("DATE_ADD(NOW(), INTERVAL 1 YEAR)")),
                () -> assertTrue(migration.contains("GREATEST")),
                () -> assertTrue(migration.contains("tmp_one_year_membership_gift_users")),
                () -> assertTrue(migration.contains("'membership_gift'")),
                () -> assertTrue(migration.contains("'existing_user_one_year_20260819'")),
                () -> assertTrue(migration.contains("NOT EXISTS"))
        );
    }

    private String readSql(String path) throws Exception {
        return Files.readString(Path.of(path), StandardCharsets.UTF_8);
    }
}
