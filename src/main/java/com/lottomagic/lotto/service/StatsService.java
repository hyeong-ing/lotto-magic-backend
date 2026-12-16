package com.lottomagic.lotto.service;

import com.lottomagic.lotto.dto.FortuneResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static java.nio.charset.StandardCharsets.UTF_8;

@Slf4j
@Service
public class StatsService implements AutoCloseable {
    public record Today(LocalDate date, Long visitorCount) {}
    private record Event(UUID id, String subject) {}
    private record Cached(Today value, Instant until) {}

    private final StatsStore store;
    private final Clock clock;
    private final byte[] secret;
    // DB 연결 수에 맞춰 동시 쓰기를 제한하고 짧은 요청 집중만 흡수한다.
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128));
    private volatile Cached cached;

    @Autowired
    public StatsService(StatsStore store, @Value("${LOTTO_STATS_SECRET:}") String secret) {
        this(store, secret, Clock.systemUTC());
    }

    public StatsService(StatsStore store, String secret, Clock clock) {
        this.clock = clock;
        workers.allowCoreThreadTimeOut(true);
        this.store = store;
        this.secret = secret.getBytes(UTF_8);
    }

    private Event verify(HttpServletRequest request, String kind, String selection) {
        if (secret.length < 32 || !store.enabled()) return null;
        String id = request.getHeader("X-Stats-Id");
        String subject = request.getHeader("X-Stats-Subject");
        String time = request.getHeader("X-Stats-Time");
        String signature = request.getHeader("X-Stats-Signature");
        if (id == null || subject == null || time == null || signature == null ||
                !subject.matches("[0-9a-f]{64}") || !time.matches("[0-9]{10}") || signature.length() != 64 ||
                Math.abs(clock.instant().getEpochSecond() - Long.parseLong(time)) > 90) return null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            String input = String.join("\n", kind, id, subject, time, selection);
            if (!MessageDigest.isEqual(mac.doFinal(input.getBytes(UTF_8)), HexFormat.of().parseHex(signature))) return null;
            return new Event(UUID.fromString(id), subject);
        } catch (GeneralSecurityException | IllegalArgumentException ignored) {
            return null;
        }
    }

    public boolean duplicate(HttpServletRequest request, FortuneResponse result) {
        Event event = verify(request, "draw", String.join(",", result.selectedElementIds()));
        if (event == null) return false;
        return Boolean.TRUE.equals(run(() -> !store.record(event.id(), event.subject(), result.date(),
                result.grade().name(), result.badgeId()), 250));
    }

    public Today view(HttpServletRequest request) {
        LocalDate day = LocalDate.now(clock.withZone(ZoneId.of("Asia/Seoul")));
        Event event = verify(request, "view", "");
        Long count = event == null ? null : run(() -> {
            store.record(event.id(), event.subject(), day, null, null);
            return visitors(day);
        }, 3000);
        return new Today(day, count);
    }

    private synchronized long visitors(LocalDate day) {
        Instant now = clock.instant();
        if (cached != null && cached.value().date().equals(day) && cached.until().isAfter(now)) {
            return cached.value().visitorCount();
        }
        long count = store.visitors(day);
        cached = new Cached(new Today(day, count), now.plusSeconds(30));
        return count;
    }

    private <T> T run(Callable<T> operation, int timeoutMs) {
        try {
            // 응답 시간 초과 뒤에도 첫 쓰기가 커밋될 수 있어 자동 재전송하지 않는다.
            return workers.submit(() -> {
                try {
                    return operation.call();
                } catch (Exception error) {
                    Throwable cause = error;
                    while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
                    log.warn("event=stats_failed type={} cause={}", error.getClass().getSimpleName(),
                            cause.getClass().getSimpleName());
                    return null;
                }
            }).get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException | RejectedExecutionException ex) {
            log.warn("event=stats_unconfirmed type={}", ex.getClass().getSimpleName());
        }
        return null;
    }

    @Override
    public void close() {
        workers.shutdown();
        try {
            if (!workers.awaitTermination(6, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException error) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
