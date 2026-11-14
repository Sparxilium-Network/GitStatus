package com.sparxilium.gitstatus.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.sparxilium.gitstatus.config.AppSettings;
import com.sparxilium.gitstatus.db.ConfigStore;
import com.sparxilium.gitstatus.db.SchemaInitializer;

class RuleSetHolderTest {

    @TempDir
    Path tmp;

    private ConfigStore store;
    private final AtomicInteger loads = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        String db = tmp.resolve("bot.db").toString();
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:sqlite:" + db + "?foreign_keys=true");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        new SchemaInitializer(jdbc, new AppSettings(db, "https://api.github.com", "", "", "", "", "", 5000, 1000, 33444))
                .afterPropertiesSet();
        store = new ConfigStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(ds)));
    }

    private RuleSetHolder holder(Supplier<RuleSet> load) {
        return new RuleSetHolder(new RuleSetLoader(null, store) {
            @Override
            public RuleSet load() {
                loads.incrementAndGet();
                return load.get();
            }
        }, store);
    }

    @Test
    void transientFailureIsRetriedOnTheNextPoll() {
        AtomicInteger calls = new AtomicInteger();
        RuleSetHolder holder = holder(() -> {
            if (calls.incrementAndGet() == 1) {
                throw new CannotAcquireLockException("database is locked");
            }
            return new RuleSet(store.revision(), Map.of());
        });
        holder.reloadIfChanged();
        assertEquals(-1, holder.current().revision());
        holder.reloadIfChanged();
        assertEquals(store.revision(), holder.current().revision());
    }

    @Test
    void invalidConfigurationIsNotRetriedUntilItChanges() {
        RuleSetHolder holder = holder(() -> {
            throw new RuleSetLoader.InvalidConfigurationException("unknown event type in rule: X");
        });
        holder.reloadIfChanged();
        holder.reloadIfChanged();
        holder.reloadIfChanged();
        assertEquals(1, loads.get());
        assertEquals(-1, holder.current().revision());
    }
}
