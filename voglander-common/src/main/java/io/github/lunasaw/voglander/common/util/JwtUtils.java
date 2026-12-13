package io.github.lunasaw.voglander.common.util;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

/**
 * JWT工具类
 *
 * @author luna
 */
@Slf4j
public class JwtUtils {

    /**
     * JWT签名密钥
     */
    private static final String SECRET_KEY = signingSecret();

    private static String signingSecret() {
        String configured = System.getenv("VOG_JWT_SECRET");
        if (configured == null) {
            // Legacy local installs remain compatible. The product launcher requires a secret.
            return "voglander-jwt-secret-key-2024-very-long-secret-key-for-security";
        }
        if (configured.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("VOG_JWT_SECRET 至少需要 32 字节");
        }
        return configured;
    }

    /**
     * JWT过期时间（小时）
     */
    public static final Duration ACCESS_LIFETIME = Duration.ofHours(24);

    /**
     * 刷新token过期时间（天）
     */
    private static final int    REFRESH_EXPIRE_DAYS = 7;

    /**
     * JWT主题
     */
    private static final String SUBJECT             = "voglander-user";

    /**
     * 用户ID声明键
     */
    private static final String CLAIM_USER_ID       = "userId";

    /**
     * 用户名声明键
     */
    private static final String CLAIM_USERNAME      = "username";

    /**
     * 获取签名密钥
     */
    private static SecretKey getSignKey() {
        return Keys.hmacShaKeyFor(SECRET_KEY.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 生成访问token
     *
     * @param userId 用户ID
     * @param username 用户名
     * @return JWT token
     */
    public static String generateAccessToken(Long userId, String username) {
        return generateAccessToken(userId, username, UUID.randomUUID().toString(), Instant.now());
    }

    /** A refresh retains the login session but always has its own token ID. */
    public static String generateAccessToken(Long userId, String username, String sessionId, Instant issuedAt) {
        return generateToken(userId, username, sessionId, issuedAt, ACCESS_LIFETIME);
    }

    public static String generateRefreshToken(Long userId, String username) {
        return generateToken(userId, username, UUID.randomUUID().toString(), Instant.now(), Duration.ofDays(REFRESH_EXPIRE_DAYS));
    }

    private static String generateToken(Long userId, String username, String sessionId, Instant issuedAt, Duration lifetime) {
        return Jwts.builder()
            .setSubject(SUBJECT)
            .claim(CLAIM_USER_ID, userId)
            .claim(CLAIM_USERNAME, username)
            .claim("sid", sessionId)
            .id(UUID.randomUUID().toString())
            .issuedAt(Date.from(issuedAt))
            .setExpiration(Date.from(issuedAt.plus(lifetime)))
            .signWith(getSignKey(), SignatureAlgorithm.HS256)
            .compact();
    }

    public record Session(long userId, String id, Instant expiration) {}

    public static Session parseSession(String token) {
        Claims claims = parseToken(token);
        if (claims == null || !SUBJECT.equals(claims.getSubject()) || claims.getExpiration() == null) {
            return null;
        }
        Long userId = userId(claims);
        if (userId == null) return null;
        Object sid = claims.get("sid");
        if (sid == null) {
            // Pre-upgrade tokens had no session identifier. Only the verified signing
            // input identifies them, independent of signature encoding and padding.
            sid = legacyId(token);
        }
        if (!(sid instanceof String id) || id.isBlank() || id.length() > 64) return null;
        return new Session(userId, id, claims.getExpiration().toInstant());
    }

    private static String legacyId(String token) {
        try {
            String signed = token.substring(0, token.lastIndexOf('.'));
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(signed.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /**
     * 解析token
     *
     * @param token JWT token
     * @return Claims
     */
    public static Claims parseToken(String token) {
        if (StringUtils.isBlank(token)) {
            return null;
        }

        try {
            return Jwts.parser()
                .setSigningKey(getSignKey())
                .build()
                .parseClaimsJws(token)
                .getBody();
        } catch (Exception e) {
            log.debug("JWT 解析失败: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 从token中获取用户ID
     *
     * @param token JWT token
     * @return 用户ID
     */
    public static Long getUserId(String token) {
        Claims claims = parseToken(token);
        if (claims == null) {
            return null;
        }

        return userId(claims);
    }

    private static Long userId(Claims claims) {
        Object userIdObj = claims.get(CLAIM_USER_ID);
        if (userIdObj instanceof Integer) {
            return ((Integer)userIdObj).longValue();
        } else if (userIdObj instanceof Long) {
            return (Long)userIdObj;
        }
        return null;
    }

    /**
     * 从token中获取用户名
     *
     * @param token JWT token
     * @return 用户名
     */
    public static String getUsername(String token) {
        Claims claims = parseToken(token);
        if (claims == null) {
            return null;
        }
        return claims.get(CLAIM_USERNAME, String.class);
    }

    /**
     * 验证token是否有效
     *
     * @param token JWT token
     * @return 是否有效
     */
    public static boolean validateToken(String token) {
        try {
            Claims claims = parseToken(token);
            return claims != null && !isTokenExpired(claims);
        } catch (Exception e) {
            log.warn("验证JWT token失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 检查token是否过期
     *
     * @param claims JWT声明
     * @return 是否过期
     */
    private static boolean isTokenExpired(Claims claims) {
        Date expiration = claims.getExpiration();
        return expiration.before(new Date());
    }

    /**
     * 获取token过期时间
     *
     * @param token JWT token
     * @return 过期时间
     */
    public static Date getExpirationDate(String token) {
        Claims claims = parseToken(token);
        return claims != null ? claims.getExpiration() : null;
    }

    /**
     * 检查token是否即将过期（1小时内）
     *
     * @param token JWT token
     * @return 是否即将过期
     */
    public static boolean isTokenExpiringSoon(String token) {
        Date expiration = getExpirationDate(token);
        if (expiration == null) {
            return true;
        }

        long timeUntilExpiration = expiration.getTime() - System.currentTimeMillis();
        return timeUntilExpiration < 3600000; // 1小时
    }
}