package com.example.common;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

public class JwtUtil {

    /**
     * JWT 签名密钥：优先读环境变量 JWT_SECRET，未设置时回退到开发默认值。
     * 生产必须 export JWT_SECRET —— 由 RequiredEnvValidator 在非 dev 启动时强制：
     * 缺失、空白或等于开发默认值都拒绝启动，绝不带固定密钥上线。
     * 所有签发/校验方（user 签、order/product 验）同源同钥，换密钥即全链路一致换。
     */
    private static final String SECRET = System.getenv().getOrDefault("JWT_SECRET",
            "MyOrderSystemSecretKeyForJwtToken2024!!!");
    private static final long EXPIRE_MS = 24 * 60 * 60 * 1000;
    private static final SecretKey KEY =
            Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8));

    public static String generate(Long userId, String username, String role) {
        Date now = new Date();
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim("username", username)
                .claim("role", role)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + EXPIRE_MS))
                .signWith(KEY)
                .compact();
    }

    public static Claims parse(String token) {
        return Jwts.parser().verifyWith(KEY).build()
                .parseSignedClaims(token).getPayload();
    }

    public static long getIssuedAt(String token) {
        return parse(token).getIssuedAt().getTime();
    }

    public static String blacklistKey(Long userId) {
        return "TOKEN_VER:" + userId;
    }
}
