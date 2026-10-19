package com.example.research.api;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 幂等与并发冲突拦截。
 *
 * 同一研究问题的重复提交：
 * - 首选 Redis SETNX（分布式环境多实例共享），key 带 TTL 防泄漏
 * - Redis 不可用自动降级本地 Caffeine（单实例有效，进程重启失效）
 *
 * 语义：
 * - acquire() 返回 NEW → 放行执行
 * - 返回 IN_FLIGHT → 相同请求正在执行，调用方返回 HTTP 409
 * - 执行完 complete() 写入结果；之后相同请求命中 REPLAY → 直接回放结果（幂等）
 */
@Component
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    public enum AcquireResult { NEW, IN_FLIGHT }

    private static final String KEY_PREFIX = "research:idem:";
    private static final String RESULT_PREFIX = "research:result:";
    private static final String IN_FLIGHT_MARK = "IN_FLIGHT";

    private final StringRedisTemplate redis;
    private final Duration ttl;

    /** 本地降级缓存：value = IN_FLIGHT 或序列化结果 */
    private final Cache<String, String> localFallback = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(1))
            .maximumSize(10_000)
            .build();

    public IdempotencyService(
            @Autowired(required = false) StringRedisTemplate redis,
            @Value("${research.idempotency.ttl-hours:1}") long ttlHours) {
        this.redis = redis;
        this.ttl = Duration.ofHours(ttlHours);
    }

    /**
     * 尝试获取执行权。
     */
    public AcquireResult acquire(String question) {
        String key = KEY_PREFIX + hash(question);
        if (redis != null) {
            try {
                Boolean ok = redis.opsForValue().setIfAbsent(key, IN_FLIGHT_MARK, ttl.toSeconds(), TimeUnit.SECONDS);
                return Boolean.TRUE.equals(ok) ? AcquireResult.NEW : AcquireResult.IN_FLIGHT;
            } catch (Exception e) {
                log.warn("Redis SETNX 失败，降级本地幂等: {}", e.getMessage());
            }
        }
        // 本地降级
        String existing = localFallback.asMap().putIfAbsent(key, IN_FLIGHT_MARK);
        return existing == null ? AcquireResult.NEW : AcquireResult.IN_FLIGHT;
    }

    /** 执行完成后写入结果，供后续相同请求幂等回放 */
    public void complete(String question, String serializedResult) {
        String key = KEY_PREFIX + hash(question);
        String resultKey = RESULT_PREFIX + hash(question);
        // 先写结果再置 DONE：避免回放方看到 DONE 但结果尚未就绪的竞态窗口
        if (redis != null) {
            try {
                redis.opsForValue().set(resultKey, serializedResult, ttl.toSeconds(), TimeUnit.SECONDS);
                redis.opsForValue().set(key, "DONE", ttl.toSeconds(), TimeUnit.SECONDS);
                return;
            } catch (Exception e) {
                log.warn("Redis 写结果失败，降级本地: {}", e.getMessage());
            }
        }
        localFallback.put(resultKey, serializedResult);
        localFallback.put(key, "DONE");
    }

    /**
     * 执行失败时释放执行权标记。
     * 不释放的话，IN_FLIGHT 标记会一直挂到 TTL 过期，期间相同问题全被误判 409。
     */
    public void release(String question) {
        String key = KEY_PREFIX + hash(question);
        if (redis != null) {
            try {
                redis.delete(key);
            } catch (Exception e) {
                log.warn("Redis 释放标记失败，降级本地: {}", e.getMessage());
            }
        }
        // 两条路径都清：acquire 可能写的是 Redis，而 complete 落到本地，反之亦然
        localFallback.invalidate(key);
    }

    /** 查询已完成的结果（幂等回放） */
    public Optional<String> lookupResult(String question) {
        String resultKey = RESULT_PREFIX + hash(question);
        if (redis != null) {
            try {
                String cached = redis.opsForValue().get(resultKey);
                if (cached != null) {
                    return Optional.of(cached);
                }
                // Redis 里没有不代表没结果：complete() 可能在 Redis 写失败后落到了本地
            } catch (Exception e) {
                log.warn("Redis 读结果失败，查本地: {}", e.getMessage());
            }
        }
        return Optional.ofNullable(localFallback.getIfPresent(resultKey));
    }

    /** 判断重复请求是"执行中"还是"可回放" */
    public boolean isDone(String question) {
        String key = KEY_PREFIX + hash(question);
        if (redis != null) {
            try {
                if ("DONE".equals(redis.opsForValue().get(key))) {
                    return true;
                }
                // 关键：Redis 里仍是 acquire 写的 IN_FLIGHT，而 complete() 可能因 Redis 写失败
                // 落到了本地。只信 Redis 会让相同问题在 TTL（默认 1 小时）内一直 409，
                // 尽管结果本地已经有了 —— 必须再看一眼本地。
            } catch (Exception e) {
                log.warn("Redis 读幂等状态失败，查本地: {}", e.getMessage());
            }
        }
        return "DONE".equals(localFallback.getIfPresent(key));
    }

    private String hash(String question) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String normalized = question == null ? "" : question.toLowerCase().replaceAll("\\s+", " ").trim();
            return HexFormat.of().formatHex(md.digest(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
