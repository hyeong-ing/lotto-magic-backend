package com.lottomagic.config;

import com.lottomagic.lotto.SignedHeaders;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;

import static java.nio.charset.StandardCharsets.UTF_8;

@Configuration(proxyBeanMethods = false)
public class ServiceAuthFilter extends OncePerRequestFilter {
    private static final int WINDOW_SECONDS = 60;
    private static final int MAX_BODY = 4096;
    private final LinkedHashMap<String, Long> nonces = new LinkedHashMap<>();
    private final SecretKeySpec key;

    public ServiceAuthFilter(@Value("${LOTTO_SERVICE_SECRET:}") String secret,
                             @Value("${LOTTO_STATS_SECRET:}") String statsSecret) {
        key = secret.matches("[!-~]{32,128}") && !secret.equals(statsSecret)
                ? new SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256") : null;
    }

    @Bean
    FilterRegistrationBean<ServiceAuthFilter> serviceAuthentication() {
        var registration = new FilterRegistrationBean<>(this);
        registration.addUrlPatterns("/api/v2/*");
        return registration;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws IOException, ServletException {
        if (key == null) {
            // 설정 사고가 있어도 V1과 상태 확인은 계속 제공한다.
            response.setStatus(503);
            return;
        }
        String time = SignedHeaders.single(request, "X-Service-Time");
        String nonce = SignedHeaders.single(request, "X-Service-Nonce");
        String signature = SignedHeaders.single(request, "X-Service-Signature");
        if (request.getQueryString() != null || time == null || !time.matches("[0-9]{10}") ||
                nonce == null || !nonce.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}") ||
                signature == null || !signature.matches("[0-9a-f]{64}")) {
            response.setStatus(401);
            return;
        }
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            response.setStatus(413);
            return;
        }
        long now = Instant.now().getEpochSecond();
        if (Math.abs(now - Long.parseLong(time)) > WINDOW_SECONDS ||
                !valid(request, body, time, nonce, signature)) {
            response.setStatus(401);
            return;
        }
        int failure = reserve(nonce, now);
        if (failure != 0) {
            response.setStatus(failure);
            return;
        }
        // Jackson에도 서명 검증에 사용한 바이트를 그대로 전달한다.
        chain.doFilter(ApiCapacityFilter.withBody(request, body), response);
    }

    private boolean valid(HttpServletRequest request, byte[] body, String time, String nonce, String signature) {
        try {
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
            String payload = String.join("\n", "lotto-v2", request.getMethod(), request.getRequestURI(), time, nonce, hash);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return MessageDigest.isEqual(mac.doFinal(payload.getBytes(UTF_8)), HexFormat.of().parseHex(signature));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("서비스 인증을 초기화하지 못했습니다.", ex);
        }
    }

    // 단일 프로세스에서 동시 재전송도 한 번만 수락한다. 미래 시각 허용분까지 보관한다.
    private synchronized int reserve(String nonce, long now) {
        var entries = nonces.entrySet().iterator();
        while (entries.hasNext() && entries.next().getValue() < now) entries.remove();
        if (nonces.containsKey(nonce)) return 401;
        if (nonces.size() >= 16384) return 503;
        nonces.put(nonce, now + 2 * WINDOW_SECONDS);
        return 0;
    }
}
