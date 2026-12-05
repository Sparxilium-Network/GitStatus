package com.sparxilium.gitstatus.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparxilium.gitstatus.config.AppSettings;
import com.sparxilium.gitstatus.config.StartupCheckException;
import com.sparxilium.gitstatus.model.Language;
import com.sparxilium.gitstatus.model.Records.InstallationStatus;

class SchemaMigrationTest {

    @TempDir
    Path tmp;

    @Test
    void addsLanguageColumnToExistingDatabase() throws Exception {
        String db = tmp.resolve("bot.db").toString();
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + db);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        // destination table as created by the first release (no language column)
        jdbc.execute("""
                CREATE TABLE discord_destination (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL UNIQUE, guild_id TEXT,
                    channel_id TEXT NOT NULL, bot_profile TEXT NOT NULL DEFAULT 'default',
                    enabled INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL)
                """);
        jdbc.update("INSERT INTO discord_destination (name, channel_id, created_at) VALUES ('old', '111111111111111111', 'x')");
        // installation table from before multi-App support (no app_id column)
        jdbc.execute("""
                CREATE TABLE provider_installation (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, provider TEXT NOT NULL, external_id TEXT NOT NULL,
                    owner TEXT NOT NULL, type TEXT NOT NULL, status TEXT NOT NULL,
                    permissions TEXT NOT NULL DEFAULT '{}', events TEXT NOT NULL DEFAULT '[]',
                    updated_at TEXT NOT NULL, UNIQUE (provider, external_id))
                """);
        jdbc.update("INSERT INTO provider_installation (provider, external_id, owner, type, status, updated_at) "
                + "VALUES ('github', '7', 'acme', 'Organization', 'SELECTED', 'x')");

        AppSettings settings = new AppSettings(db, "https://api.github.com", "", "", "", "", "", 5000, 1000, 33444);
        SchemaInitializer init = new SchemaInitializer(jdbc, settings);
        init.afterPropertiesSet();
        init.afterPropertiesSet(); // idempotent

        ConfigStore store = new ConfigStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(ds)));
        assertEquals(Language.EN, store.destinations().get(0).language());
        store.setDestinationLanguage(store.destinations().get(0).id(), Language.ZH_TW);
        assertEquals(Language.ZH_TW, store.destinations().get(0).language());

        assertNull(store.installations("github").get(0).appId());
        assertEquals(1, store.installationsWithoutApp("github"));
        store.assignInstallationsWithoutApp("github", "1234567");
        assertEquals("1234567", store.installations("github").get(0).appId());
        assertEquals(InstallationStatus.SELECTED, store.installations("github").get(0).status());
        assertEquals(SchemaInitializer.SCHEMA_VERSION, jdbc.queryForObject("PRAGMA user_version", Integer.class));
    }

    @Test
    void version2CommitMessageSettingMovesFromTheChannelToItsPushRules() throws Exception {
        String db = tmp.resolve("v2.db").toString();
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + db);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        new SchemaInitializer(jdbc, settings(db)).afterPropertiesSet();
        // turn the database back into version 2: the setting was a column of discord_destination
        jdbc.execute("ALTER TABLE notification_rule DROP COLUMN show_commit_message");
        jdbc.execute("ALTER TABLE discord_destination ADD COLUMN show_commit_message INTEGER NOT NULL DEFAULT 1");
        jdbc.execute("PRAGMA user_version = 2");
        jdbc.update("INSERT INTO provider_installation (provider, external_id, owner, type, status, updated_at) "
                + "VALUES ('github', '7', 'acme', 'Organization', 'SELECTED', 'x')");
        jdbc.update("INSERT INTO repository (installation_id, external_repo_id, full_name, visibility, updated_at) "
                + "VALUES (1, '42', 'acme/api', 'PRIVATE', 'x')");
        jdbc.update("INSERT INTO discord_destination (name, channel_id, created_at, show_commit_message) VALUES "
                + "('hide', '111111111111111111', 'x', 0), ('show', '222222222222222222', 'x', 1)");
        jdbc.update("INSERT INTO notification_rule (repository_id, event_type, destination_id) VALUES "
                + "(1, 'PUSH', 1), (1, 'PR_OPENED', 1), (1, 'PUSH', 2)");

        new SchemaInitializer(jdbc, settings(db)).afterPropertiesSet();

        ConfigStore store = new ConfigStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(ds)));
        Map<String, Boolean> show = new java.util.HashMap<>();
        store.rules(1).forEach(r -> show.put(r.destinationId() + ":" + r.eventType(), r.showCommitMessage()));
        assertEquals(Map.of("1:PUSH", false, "1:PR_OPENED", true, "2:PUSH", true), show);
        assertFalse(jdbc.queryForList("SELECT name FROM pragma_table_info('discord_destination')", String.class)
                .contains("show_commit_message"));
        assertEquals(SchemaInitializer.SCHEMA_VERSION, jdbc.queryForObject("PRAGMA user_version", Integer.class));
    }

    @Test
    void newDatabaseGetsTheCurrentSchemaVersion() throws Exception {
        String db = tmp.resolve("new.db").toString();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + db));
        new SchemaInitializer(jdbc, settings(db)).afterPropertiesSet();
        assertEquals(SchemaInitializer.SCHEMA_VERSION, jdbc.queryForObject("PRAGMA user_version", Integer.class));
    }

    @Test
    void databaseFromANewerReleaseRefusesToStart() {
        String db = tmp.resolve("newer.db").toString();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + db));
        jdbc.execute("PRAGMA user_version = " + (SchemaInitializer.SCHEMA_VERSION + 1));
        StartupCheckException e = assertThrows(StartupCheckException.class,
                () -> new SchemaInitializer(jdbc, settings(db)).afterPropertiesSet());
        assertTrue(e.getMessage().contains("schema version " + (SchemaInitializer.SCHEMA_VERSION + 1)));
        // nothing was created or changed
        assertEquals(SchemaInitializer.SCHEMA_VERSION + 1, jdbc.queryForObject("PRAGMA user_version", Integer.class));
        assertTrue(jdbc.queryForList("SELECT name FROM sqlite_master", String.class).isEmpty());
    }

    private static AppSettings settings(String db) {
        return new AppSettings(db, "https://api.github.com", "", "", "", "", "", 5000, 1000, 33444);
    }
}
