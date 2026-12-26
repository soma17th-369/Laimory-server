package com.laimory.server.payment.google;

import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

/** 서명과 시간 검증은 Google 공개 키를 사용하는 Spring Security decoder가 수행한다. */
public record PlayPushVerifier(JwtDecoder decoder, String audience, String email) {

    public boolean accepts(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() <= 7) {
            return false;
        }
        try {
            var jwt = decoder.decode(authorization.substring(7));
            return "https://accounts.google.com".equals(jwt.getClaimAsString("iss"))
                    && jwt.getExpiresAt() != null && jwt.getAudience() != null && jwt.getAudience().contains(audience)
                    && email.equals(jwt.getClaimAsString("email"))
                    && Boolean.TRUE.equals(jwt.getClaimAsBoolean("email_verified"));
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }
}
