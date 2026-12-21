package com.pulsestream.ingestion.security;

import java.util.HexFormat;
import java.util.List;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

final class ProducerRateLimiter {

    private static final RedisScript<Long> QUOTA = RedisScript.of("""
            local count = redis.call('GET', KEYS[1])
            if not count then
                redis.call('SET', KEYS[1], 1, 'PX', ARGV[2])
                return 0
            end
            local ttl = redis.call('PTTL', KEYS[1])
            if ttl < 0 then
                return -1
            end
            if tonumber(count) >= tonumber(ARGV[1]) then
                return math.max(1, ttl)
            end
            redis.call('INCR', KEYS[1])
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final String limit;
    private final String windowMillis;

    ProducerRateLimiter(StringRedisTemplate redis, int limit, long windowMillis) {
        if (limit <= 0 || windowMillis <= 0) {
            throw new IllegalArgumentException("Ingestion quota and window must be positive");
        }
        this.redis = redis;
        this.limit = Integer.toString(limit);
        this.windowMillis = Long.toString(windowMillis);
    }

    long retryAfterMillis(ProducerIdentity identity) {
        String pair = identity.tenantId().length() + ":" + identity.tenantId() + identity.source();
        String key = "pulsestream:ingestion:quota:" + HexFormat.of().formatHex(ProducerCredentials.sha256(pair));
        Long result = redis.execute(QUOTA, List.of(key), limit, windowMillis);
        if (result == null || result < 0) {
            throw new DataAccessResourceFailureException("Redis did not return an ingestion quota decision");
        }
        return result;
    }
}
