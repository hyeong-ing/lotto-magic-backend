package com.lottomagic.lotto;

import jakarta.servlet.http.HttpServletRequest;

public final class SignedHeaders {
    private SignedHeaders() {}

    // 프록시와 서블릿이 서로 다른 값을 선택하지 않도록 단일 값만 인정한다.
    public static String single(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (values == null || !values.hasMoreElements()) return null;
        String value = values.nextElement();
        return values.hasMoreElements() || value.contains(",") ? null : value;
    }
}
