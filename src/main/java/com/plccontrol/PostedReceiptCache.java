package com.plccontrol;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

@Component
class PostedReceiptCache {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(PostedReceiptCache.class);
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final boolean enabled;
    private final String prefix;

    PostedReceiptCache(StringRedisTemplate redis, ObjectMapper json,
                       @Value("${workshop.posted-receipt-cache.enabled}") boolean enabled,
                       @Value("${workshop.posted-receipt-cache.key-prefix}") String prefix) {
        this.redis = redis;
        this.json = json;
        this.enabled = enabled;
        this.prefix = prefix + ":posted-receipt:v1:";
    }

    ResponseEntity<?> read(PurchaseReceipts.Header header, Supplier<PurchaseReceipts.Detail> load) {
        if (!enabled || header.status() != PurchaseReceipts.Status.POSTED) {
            return ResponseEntity.ok(load.get());
        }
        String key = key(header);
        try {
            String hit = redis.opsForValue().get(key);
            if (hit != null) return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(hit);
        } catch (DataAccessException error) {
            LOG.debug("Posted receipt cache read unavailable", error);
            return ResponseEntity.ok(load.get());
        }

        var result = load.get();
        try {
            long ttl = ThreadLocalRandom.current().nextLong(90, 121);
            redis.opsForValue().set(key, json.writeValueAsString(result), Duration.ofSeconds(ttl));
        } catch (DataAccessException | JsonProcessingException error) {
            LOG.debug("Could not cache posted receipt", error);
        }
        return ResponseEntity.ok(result);
    }

    private String key(PurchaseReceipts.Header header) {
        // Supplier names can change without updating the receipt's version.
        String context = header.contractNumber().length() + ":" + header.contractNumber() + header.supplierName();
        String encodedContext = Base64.getUrlEncoder().withoutPadding().encodeToString(context.getBytes(StandardCharsets.UTF_8));
        return prefix + header.receiptId() + ":" + header.version() + ":" + encodedContext;
    }
}
