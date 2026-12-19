package io.github.arsenihv.stockexchange.service;

import java.util.ArrayList;
import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.github.arsenihv.stockexchange.model.StockEntry;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class BankService {

    static final String BANK_KEY = "bank:stocks";

    /*
     * Replaces the whole bank in one step: KEYS[1] = bank:stocks, ARGV = name1, qty1, name2, qty2, ...
     * Done in a script so that no other instance ever sees the bank empty halfway through.
     */
    private static final RedisScript<Long> SET_SCRIPT = RedisScript.of("""
            redis.call('DEL', KEYS[1])
            if #ARGV > 0 then redis.call('HSET', KEYS[1], unpack(ARGV)) end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public void setStocks(List<StockEntry> stocks) {
        if (stocks == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Body must contain a \"stocks\" list");
        }
        List<String> args = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (StockEntry s : stocks) {
            if (s == null || s.name() == null || s.name().isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Every stock needs a name");
            }
            if (s.quantity() < 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Quantity can't be negative: " + s.name());
            }
            if (!seen.add(s.name())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Duplicate stock: " + s.name());
            }
            args.add(s.name());
            args.add(String.valueOf(s.quantity()));
        }
        redis.execute(SET_SCRIPT, List.of(BANK_KEY), args.toArray());
    }

    public List<StockEntry> getStocks() {
        return redis.opsForHash().entries(BANK_KEY)
                .entrySet().stream()
                .map(e -> new StockEntry((String) e.getKey(), Long.parseLong((String) e.getValue())))
                .toList();
    }
}
