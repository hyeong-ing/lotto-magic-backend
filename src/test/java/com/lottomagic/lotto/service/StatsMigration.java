package com.lottomagic.lotto.service;

import org.flywaydb.core.Flyway;

public class StatsMigration {
    public static void main(String[] args) {
        var env = System.getenv();
        String url = StatsStore.checkedUrl(env.getOrDefault("LOTTO_STATS_MODE", "off"),
                env.getOrDefault("LOTTO_STATS_URL", ""), env.getOrDefault("LOTTO_STATS_HOST", ""));
        migrate(url, env.get("LOTTO_MIGRATION_USER"), env.get("LOTTO_MIGRATION_PASSWORD"));
    }

    static void migrate(String url, String user, String password) {
        if (user == null || user.isBlank() || password == null || password.isBlank()) {
            throw new IllegalStateException("Missing migration credentials");
        }
        try {
            Flyway.configure().dataSource(url, user, password).cleanDisabled(true).lockRetryCount(1).load().migrate();
        } catch (RuntimeException error) {
            throw new IllegalStateException("Statistics migration failed (" + error.getClass().getSimpleName() + ")");
        }
    }
}
