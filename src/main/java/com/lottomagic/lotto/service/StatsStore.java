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
    // 요청 중복 방지와 일계 증분을 함께 커밋한다. 전설이면 뱃지도 같은 문장에서 갱신한다.
    private static final String RECORD = """
            WITH accepted AS (
                INSERT INTO receipt(event_id) VALUES (:event)
                ON CONFLICT DO NOTHING RETURNING event_id
            ), metrics(metric, dimension) AS (
                SELECT CASE WHEN :grade = '' THEN 'visitors' ELSE 'grade' END, :grade
                UNION ALL SELECT 'badge', :badge WHERE :grade = 'LEGENDARY'
            )
            INSERT INTO daily(day, metric, dimension, value)
            SELECT :day, metric, dimension, 1 FROM metrics CROSS JOIN accepted
            ORDER BY metric, dimension
            ON CONFLICT (day, metric, dimension) DO UPDATE SET value = daily.value + 1
            RETURNING value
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

    public boolean record(UUID event, LocalDate day, String grade, String badge) {
        return increment(event, day, grade, badge) != null;
    }

    public Long visit(UUID event, LocalDate day) {
        Long count = increment(event, day, "", "");
        return count == null ? visitors(day) : count;
    }

    private Long increment(UUID event, LocalDate day, String grade, String badge) {
        try {
            return write(database(), event, day, grade, badge);
        } catch (CannotGetJdbcConnectionException error) {
            nextAttempt = System.currentTimeMillis() + 30_000;
            throw error;
        }
    }

    private Long write(NamedParameterJdbcTemplate db, UUID event, LocalDate day, String grade, String badge) {
        try {
            cleanup(db);
        } catch (CannotGetJdbcConnectionException error) {
            throw error;
        } catch (DataAccessException error) {
            // 정리 권한이나 잠금 문제로 이번 집계까지 누락시키지 않는다.
            log.warn("event=stats_cleanup_failed type={}", error.getClass().getSimpleName());
        }
        return db.query(RECORD, Map.of("event", event, "day", day, "grade", grade,
                "badge", badge == null ? "" : badge), rs -> rs.next() ? rs.getLong(1) : null);
    }

    public Long visitors(LocalDate day) {
        return database().queryForObject("""
                SELECT max(value) FROM daily
                WHERE day = :day AND metric = 'visitors' AND dimension = ''
                """, Map.of("day", day), Long.class);
    }

    // 유휴 DB를 깨우지 않고 트래픽이 있을 때만 10분마다 한 번 정리한다.
    private void cleanup(NamedParameterJdbcTemplate db) {
        long now = System.currentTimeMillis();
        long due = nextCleanup.get();
        if (now >= due && nextCleanup.compareAndSet(due, now + 600_000)) {
            db.getJdbcTemplate().update("DELETE FROM receipt WHERE created_at < now() - interval '10 minutes'");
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
