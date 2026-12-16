package com.lottomagic.lotto.service;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

@Slf4j
@Service
public class StatsStore implements AutoCloseable {
    // 한 SQL 문 안에서 수신, 최초 기록, 일계를 함께 커밋한다. 잠금 순서는 항상 동일하다.
    private static final String RECORD = """
            WITH accepted AS (
                INSERT INTO receipt(event_id) VALUES (:event)
                ON CONFLICT DO NOTHING RETURNING event_id
            ), metrics(metric, dimension, period) AS (
                VALUES
                    ('views', '', CASE WHEN :grade = '' THEN 'all' END),
                    ('visitors', '', CASE WHEN :grade = '' THEN 'day' END),
                    ('draws', '', CASE WHEN :grade <> '' THEN 'all' END),
                    ('generators', '', CASE WHEN :grade <> '' THEN 'day' END),
                    ('grade', :grade, CASE WHEN :grade <> '' THEN 'all' END),
                    ('earners', :grade, CASE WHEN :grade IN ('SUPREME','LEGENDARY','HIDDEN') THEN 'day' END),
                    ('hundred', '', CASE WHEN :grade IN ('SUPREME','LEGENDARY') THEN 'day' END),
                    ('first', :grade, CASE WHEN :grade IN ('LEGENDARY','HIDDEN') THEN 'first' END),
                    ('badge_first', :badge, CASE WHEN :grade = 'LEGENDARY' THEN 'first' END)
            ), fresh AS (
                INSERT INTO seen(scope, subject, day, expires_at)
                SELECT metric || '/' || dimension, :subject,
                       CASE WHEN period = 'day' THEN :day ELSE DATE '1970-01-01' END,
                       now() + CASE WHEN period = 'day' THEN INTERVAL '35 days' ELSE INTERVAL '365 days' END
                FROM metrics CROSS JOIN accepted
                WHERE period IN ('day','first')
                ORDER BY metric, dimension
                ON CONFLICT DO NOTHING RETURNING scope
            )
            INSERT INTO daily(day, metric, dimension, value)
            SELECT :day, metric, dimension, 1 FROM metrics CROSS JOIN accepted
            WHERE period = 'all' OR metric || '/' || dimension IN (SELECT scope FROM fresh)
            ORDER BY metric, dimension
            ON CONFLICT (day, metric, dimension) DO UPDATE SET value = daily.value + 1
            """;

    private static final Pattern NEON = Pattern.compile(
            "jdbc:postgresql://(ep-[a-z0-9-]+(?:\\.[a-z0-9-]+)+\\.neon\\.tech)(?::5432)?/([a-zA-Z0-9_]+)\\?(.+)");

    private final Environment env;
    private final AtomicLong nextCleanup = new AtomicLong();
    private HikariDataSource pool;
    private volatile NamedParameterJdbcTemplate jdbc;
    private boolean closed;
    private volatile long nextAttempt;

    public StatsStore(Environment env) {
        this.env = env;
    }

    public boolean enabled() {
        String mode = env.getProperty("LOTTO_STATS_MODE", "off");
        boolean prod = env.acceptsProfiles(Profiles.of("prod"));
        return (prod ? mode.equals("prod") : Set.of("test", "local").contains(mode))
                && !env.getProperty("LOTTO_STATS_URL", "").isBlank()
                && !env.getProperty("LOTTO_STATS_USER", "").isBlank()
                && !env.getProperty("LOTTO_STATS_PASSWORD", "").isBlank();
    }

    public boolean record(UUID event, String subject, LocalDate day, String grade, String badge) {
        try {
            return write(database(), event, subject, day, grade, badge);
        } catch (CannotGetJdbcConnectionException error) {
            nextAttempt = System.currentTimeMillis() + 30_000;
            throw error;
        }
    }

    private boolean write(NamedParameterJdbcTemplate db, UUID event, String subject, LocalDate day, String grade, String badge) {
        try {
            cleanup(db);
        } catch (CannotGetJdbcConnectionException error) {
            throw error;
        } catch (DataAccessException error) {
            // 정리 권한이나 잠금 문제로 이번 집계까지 누락시키지 않는다.
            log.warn("event=stats_cleanup_failed type={}", error.getClass().getSimpleName());
        }
        return db.update(RECORD, Map.of("event", event, "subject", subject, "day", day,
                "grade", grade == null ? "" : grade, "badge", badge == null ? "" : badge)) > 0;
    }

    public long visitors(LocalDate day) {
        return database().queryForObject("""
                SELECT coalesce(sum(value), 0) FROM daily
                WHERE day = :day AND metric = 'visitors' AND dimension = ''
                """, Map.of("day", day), Long.class);
    }

    // 유휴 DB를 깨우지 않고 트래픽이 있을 때만 시간당 한 번 정리한다.
    private void cleanup(NamedParameterJdbcTemplate db) {
        long now = System.currentTimeMillis();
        long due = nextCleanup.get();
        if (now >= due && nextCleanup.compareAndSet(due, now + 3_600_000)) {
            db.getJdbcTemplate().update("DELETE FROM receipt WHERE created_at < now() - interval '48 hours'");
            db.getJdbcTemplate().update("DELETE FROM seen WHERE expires_at < now()");
        }
    }

    private NamedParameterJdbcTemplate database() {
        if (System.currentTimeMillis() < nextAttempt) throw new IllegalStateException("Statistics unavailable");
        var current = jdbc;
        return current != null ? current : initialize();
    }

    // 배포 전 Flyway와 서버가 같은 대상 검증을 거친다. URL 자체는 예외에 포함하지 않는다.
    static String checkedUrl(String mode, String url, String host) {
        if (Set.of("local", "test").contains(mode)
                && url.matches("jdbc:postgresql://(localhost|127\\.0\\.0\\.1)(:[0-9]{1,5})?/[a-zA-Z0-9_]+(\\?currentSchema=[a-zA-Z0-9_]+)?")) {
            return url;
        }
        var target = NEON.matcher(url);
        if (Set.of("prod", "test").contains(mode) && target.matches() && target.group(1).equals(host)
                && !host.contains("-pooler.") && target.group(2).endsWith("_test") == mode.equals("test")) {
            var options = Arrays.asList(target.group(3).split("&", -1));
            if (options.size() == 3 && options.containsAll(Set.of("sslmode=verify-full", "channelBinding=require"))) {
                for (String option : options) {
                    if (!option.matches("sslrootcert=/[a-zA-Z0-9_./-]+")) continue;
                    Path ca = Path.of(option.substring("sslrootcert=".length()));
                    if (Files.isRegularFile(ca) && Files.isReadable(ca)) return url;
                }
            }
        }
        throw new IllegalStateException("Invalid statistics connection settings");
    }

    private synchronized NamedParameterJdbcTemplate initialize() {
        if (closed || !enabled()) throw new IllegalStateException("Statistics disabled");
        if (jdbc != null) return jdbc;
        String url = checkedUrl(env.getRequiredProperty("LOTTO_STATS_MODE"),
                env.getRequiredProperty("LOTTO_STATS_URL"), env.getProperty("LOTTO_STATS_HOST", ""));
        if (NEON.matcher(url).matches()
                && !"lotto_stats_app".equals(env.getProperty("LOTTO_STATS_USER"))) {
            throw new IllegalStateException("Invalid statistics runtime role");
        }
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(env.getRequiredProperty("LOTTO_STATS_USER"));
        config.setPassword(env.getRequiredProperty("LOTTO_STATS_PASSWORD"));
        config.setMinimumIdle(0);
        config.setMaximumPoolSize(4);
        config.setIdleTimeout(60_000);
        config.setKeepaliveTime(0);
        config.setConnectionTimeout(6_000);
        config.setValidationTimeout(500);
        config.setInitializationFailTimeout(-1);
        config.addDataSourceProperty("connectTimeout", "2");
        config.addDataSourceProperty("socketTimeout", "3");
        config.setConnectionInitSql("SET statement_timeout = 1500; SET lock_timeout = 1000");
        pool = new HikariDataSource(config);
        jdbc = new NamedParameterJdbcTemplate(pool);
        return jdbc;
    }

    @Override
    public synchronized void close() {
        closed = true;
        jdbc = null;
        if (pool != null) pool.close();
    }
}
