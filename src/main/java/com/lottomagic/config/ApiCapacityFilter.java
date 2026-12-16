package com.lottomagic.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.Semaphore;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiCapacityFilter extends OncePerRequestFilter {
    // 통계 조회와 구버전 요청이 추첨용 슬롯을 점유하지 않도록 분리한다.
    private final Semaphore legacy = new Semaphore(8);
    private final Semaphore views = new Semaphore(8);
    private final Semaphore draws = new Semaphore(16);
    private final Semaphore options = new Semaphore(8);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getServletPath();
        if (path.startsWith("/api/v2/") || path.equals("/actuator/health")) {
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Cache-Control", "no-store");
        }
        Semaphore slots;
        if (path.startsWith("/api/lotto/")) slots = legacy;
        else if (path.startsWith("/api/v2/stats/")) slots = views;
        else if (path.equals("/api/v2/lotto/draw")) slots = draws;
        else if (path.startsWith("/api/v2/")) slots = options;
        else {
            chain.doFilter(request, response);
            return;
        }
        if (!slots.tryAcquire()) {
            response.setHeader("Retry-After", "1");
            response.setHeader("Cache-Control", "no-store");
            response.setStatus(503);
            return;
        }
        try {
            // V2 본문은 서비스 서명 필터에서 한 번만 읽고 제한한다.
            if (slots == legacy && request.getMethod().equals("POST")) {
                byte[] body = request.getInputStream().readNBytes(4097);
                if (body.length > 4096) {
                    response.setStatus(413);
                    return;
                }
                request = withBody(request, body);
            }
            chain.doFilter(request, response);
        } finally {
            slots.release();
        }
    }

    static HttpServletRequest withBody(HttpServletRequest request, byte[] body) {
        return new HttpServletRequestWrapper(request) {
            private final ByteArrayInputStream input = new ByteArrayInputStream(body);

            @Override
            public ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    public int read() { return input.read(); }
                    public int read(byte[] b, int off, int len) { return input.read(b, off, len); }
                    public boolean isFinished() { return input.available() == 0; }
                    public boolean isReady() { return true; }
                    public void setReadListener(ReadListener listener) { throw new UnsupportedOperationException(); }
                };
            }
        };
    }
}
