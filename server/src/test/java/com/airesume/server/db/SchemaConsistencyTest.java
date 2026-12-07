package com.airesume.server.db;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 校验唯一数据库入口及历史升级脚本的关键表、字段和索引。
 */
class SchemaConsistencyTest {

    @Test
    void shouldKeepSingleSchemaWithCriticalTablesAndIndexes() throws Exception {
        String schema = readSql("db/schema.sql");

        assertFalse(Files.exists(Path.of("../db/schema.sql")), "数据库结构仅在 server/db/schema.sql 维护");
        assertContainsCriticalSchema(schema);
    }

    @Test
    void shouldKeepPerformanceIndexMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_58_PERFORMANCE_INDEXES.sql");

        assertTrue(migration.contains("information_schema.STATISTICS"));
        assertTrue(migration.contains("idx_community_comment_parent_time"));
        assertTrue(migration.contains("`parent_comment_id`, `create_time`"));
        assertTrue(migration.contains("idx_resume_task_status_failed_at"));
        assertTrue(migration.contains("`status`, `failed_at`"));
    }

    @Test
    void shouldKeepCompositePerformanceIndexMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_60_PERFORMANCE_COMPOSITE_INDEXES.sql");

        assertTrue(migration.contains("information_schema.STATISTICS"));
        assertTrue(migration.contains("idx_resume_task_user_status_time"));
        assertTrue(migration.contains("idx_interview_session_user_status_time"));
        assertTrue(migration.contains("idx_notification_user_read_time"));
        assertTrue(migration.contains("idx_community_post_deleted_category_time"));
        assertTrue(migration.contains("idx_community_comment_reply_user_actor_time"));
    }

    @Test
    void shouldKeepAdminNotificationFilterIndexMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_ADMIN_NOTIFICATION_FILTER_INDEXES.sql");

        assertTrue(migration.contains("information_schema.STATISTICS"));
        assertTrue(migration.contains("idx_admin_notification_filter_time"));
        assertTrue(migration.contains("`target_type`, `status`, `type`, `create_time`"));
    }

    @Test
    void shouldKeepAdminVersionLogFilterIndexMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_ADMIN_VERSION_LOG_FILTER_INDEXES.sql");

        assertTrue(migration.contains("information_schema.STATISTICS"));
        assertTrue(migration.contains("idx_version_log_filter_time"));
        assertTrue(migration.contains("`status`, `type`, `create_time`"));
    }

    @Test
    void shouldKeepCommunityModerationMigrationUtf8Safe() throws Exception {
        String migration = readSql("db/migrations/TASK_61_COMMUNITY_CONTENT_MODERATION.sql");

        assertTrue(migration.contains("SET NAMES utf8mb4;"));
        assertTrue(migration.contains("IN p_column_definition TEXT CHARACTER SET utf8mb4"));
        assertTrue(migration.contains("IN p_index_definition TEXT CHARACTER SET utf8mb4"));
        assertTrue(migration.contains("COMMENT ''审核状态：pending-待审，approved-通过，rejected-拒绝，hidden-隐藏''"));
        assertTrue(migration.contains("idx_community_post_review_time"));
        assertTrue(migration.contains("idx_community_comment_post_review_time"));
    }

    @Test
    void shouldKeepUserBanFieldsMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_66_USER_BAN_FIELDS.sql");

        assertTrue(migration.contains("SET NAMES utf8mb4;"));
        assertTrue(migration.contains("IN p_column_definition TEXT CHARACTER SET utf8mb4"));
        assertTrue(migration.contains("ban_reason"));
        assertTrue(migration.contains("banned_until"));
        assertTrue(migration.contains("idx_sys_user_banned_until"));
    }

    @Test
    void shouldKeepUserCustomAiMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_68_USER_CUSTOM_AI_PROVIDER.sql");

        assertTrue(migration.contains("SET NAMES utf8mb4;"));
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS `user_ai_config`"));
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS `user_ai_daily_usage`"));
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS `sys_config`"));
        assertTrue(migration.contains("custom_ai_daily_limit"));
        assertTrue(migration.contains("ai_billing_source"));
        assertTrue(migration.contains("fallback_to_platform"));
    }

    @Test
    void shouldKeepUserCustomAiUsageStatsMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_68_CUSTOM_AI_USAGE_STATS.sql");

        assertTrue(migration.contains("SET NAMES utf8mb4;"));
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS `user_ai_usage_detail`"));
        assertTrue(migration.contains("usage_type"));
        assertTrue(migration.contains("uk_user_ai_usage_detail_user_date_type"));
        assertTrue(migration.contains("idx_user_ai_usage_detail_date_type"));
    }

    @Test
    void shouldKeepInterviewPlatformFallbackBillingMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_74_INTERVIEW_PLATFORM_FALLBACK_BILLING.sql");

        assertTrue(migration.contains("SET NAMES utf8mb4;"));
        assertTrue(migration.contains("interview_session"));
        assertTrue(migration.contains("ai_billing_source"));
        assertTrue(migration.contains("platform_fallback"));
    }

    @Test
    void shouldKeepSystemTtsConfigMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_80_SYSTEM_TTS_CONFIG.sql");

        assertTrue(migration.contains("SET NAMES utf8mb4;"));
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS `sys_tts_config`"));
        assertTrue(migration.contains("singleton_key"));
        assertTrue(migration.contains("uk_sys_tts_config_singleton"));
        assertTrue(migration.contains("idx_sys_tts_config_enabled"));
    }

    @Test
    void shouldKeepSecurityAbuseHardeningMigrationRepeatable() throws Exception {
        String migration = readSql("db/migrations/TASK_86_SECURITY_ABUSE_HARDENING.sql");

        assertTrue(migration.contains("SET NAMES utf8mb4;"));
        assertTrue(migration.contains("CREATE TABLE IF NOT EXISTS `community_image`"));
        assertTrue(migration.contains("idx_community_image_cleanup"));
    }

    @Test
    void shouldKeepTtsProviderMigrations() throws Exception {
        String endpointMigration = readSql("db/migrations/alter_tts_endpoint_path.sql");
        String providerMigration = readSql("db/migrations/alter_tts_provider.sql");

        assertTrue(endpointMigration.contains("tts_endpoint_path"));
        assertTrue(providerMigration.contains("tts_provider"));
        assertTrue(providerMigration.contains("AFTER tts_endpoint_path"));
    }

    private void assertContainsCriticalSchema(String schema) {
        assertTrue(schema.contains("CREATE TABLE `user_settings`"));
        assertTrue(schema.contains("idx_user_settings_resume_retention"));
        assertTrue(schema.contains("CREATE TABLE `community_comment`"));
        assertTrue(schema.contains("idx_community_comment_parent_time"));
        assertTrue(schema.contains("idx_resume_task_status_failed_at"));
        assertTrue(schema.contains("idx_resume_task_user_status_time"));
        assertTrue(schema.contains("idx_interview_session_user_status_time"));
        assertTrue(schema.contains("idx_notification_user_read_time"));
        assertTrue(schema.contains("idx_community_post_deleted_category_time"));
        assertTrue(schema.contains("idx_community_comment_reply_user_actor_time"));
        assertTrue(schema.contains("idx_admin_notification_filter_time"));
        assertTrue(schema.contains("idx_version_log_filter_time"));
        assertTrue(schema.contains("ban_reason"));
        assertTrue(schema.contains("banned_until"));
        assertTrue(schema.contains("idx_sys_user_banned_until"));
        assertTrue(schema.contains("idx_chat_log_message_role"));
        assertTrue(schema.contains("CONVERT(0x"));
        assertTrue(schema.contains("CREATE TABLE `user_ai_config`"));
        assertTrue(schema.contains("`tts_endpoint_path`"));
        assertTrue(schema.contains("`tts_provider`"));
        assertTrue(schema.contains("CREATE TABLE `user_ai_daily_usage`"));
        assertTrue(schema.contains("CREATE TABLE `user_ai_usage_detail`"));
        assertTrue(schema.contains("idx_user_ai_usage_detail_date_type"));
        assertTrue(schema.contains("CREATE TABLE `sys_config`"));
        assertTrue(schema.contains("custom_ai_daily_limit"));
        assertTrue(schema.contains("ai_billing_source"));
        assertTrue(schema.contains("fallback_to_platform"));
        assertTrue(schema.contains("platform_fallback"));
        assertTrue(schema.contains("CREATE TABLE `sys_tts_config`"));
        assertTrue(schema.contains("uk_sys_tts_config_singleton"));
        assertTrue(schema.contains("idx_sys_tts_config_enabled"));
        assertTrue(schema.contains("CREATE TABLE `community_image`"));
        assertTrue(schema.contains("idx_community_image_cleanup"));
    }

    private String readSql(String path) throws Exception {
        return Files.readString(Path.of(path), StandardCharsets.UTF_8);
    }
}
