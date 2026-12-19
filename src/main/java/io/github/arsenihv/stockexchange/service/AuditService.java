package io.github.arsenihv.stockexchange.service;

import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.arsenihv.stockexchange.model.LogEntry;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class AuditService {

    // Entries are appended atomically with each trade by WalletService's Lua scripts.
    static final String LOG_KEY = "audit:log";

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public List<LogEntry> getAll() {
        List<String> raw = redis.opsForList().range(LOG_KEY, 0, -1);
        if (raw == null) return List.of();
        return raw.stream().map(s -> {
            try {
                return mapper.readValue(s, LogEntry.class);
            } catch (JsonProcessingException e) {
                throw new RuntimeException("Failed to deserialize log entry", e);
            }
        }).toList();
    }
}