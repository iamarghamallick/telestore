package com.argha.telestore.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class RedisService {

    private static final String REDIS_ACCESS_TOKEN_PREFIX = "redis:access:";

    private final StringRedisTemplate redisTemplate;
    private final Long expirationTime;

    public RedisService(StringRedisTemplate redisTemplate,
            @Value("${jwt.jwt-expiration}") Long expirationTime) {

        this.redisTemplate = redisTemplate;
        this.expirationTime = expirationTime;
    }

    public void saveAccessToken(String userId, String token) {
        String key = REDIS_ACCESS_TOKEN_PREFIX + userId;
        String value = hashToken(token);

        try {
            redisTemplate.opsForValue().set(key, value, Duration.ofMillis(expirationTime));
        } catch (Exception e) {
            log.error("Exception in Redis saving access token", e);
        }
    }

    public String getAccessToken(String userId) {
        String key = REDIS_ACCESS_TOKEN_PREFIX + userId;
        String value = "";

        try {
            value = redisTemplate.opsForValue().get(key);
        } catch (Exception e) {
            log.error("Exception in Redis getting access token", e);
        }

        return value;
    }

    public boolean isValidAccessToken(String userId, String token) {
        String key = REDIS_ACCESS_TOKEN_PREFIX + userId;
        String value = hashToken(token);
        String savedValue = "";

        try {
            savedValue = redisTemplate.opsForValue().get(key);
        } catch (Exception e) {
            log.error("Exception in Redis validating access token", e);
        }

        return value.equals(savedValue);
    }

    public void deleteAccessToken(String userId) {
        String key = REDIS_ACCESS_TOKEN_PREFIX + userId;

        try {
            redisTemplate.delete(key);
        } catch (Exception e) {
            log.error("Exception in deleting access token", e);
        }
    }

    private String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            byte[] hash = digest.digest(
                    token.getBytes(StandardCharsets.UTF_8));

            return java.util.HexFormat
                    .of()
                    .formatHex(hash);

        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(
                    "SHA-256 algorithm not available",
                    e);
        }
    }
}