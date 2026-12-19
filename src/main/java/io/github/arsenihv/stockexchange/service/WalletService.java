package io.github.arsenihv.stockexchange.service;

import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.arsenihv.stockexchange.model.LogEntry;
import io.github.arsenihv.stockexchange.model.StockEntry;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class WalletService {

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    // Lua return codes — keep them in sync with the scripts below
    private static final long OK              =  0L;
    private static final long NO_STOCK        = -1L; // stock never existed in bank
    private static final long NO_SUPPLY       = -2L; // bank has 0 of this stock
    private static final long NO_WALLET_STOCK = -3L; // wallet has 0 to sell

    /*
     * BUY script:
     *   KEYS[1] = bank:stocks
     *   KEYS[2] = wallet:{id}:stocks
     *   KEYS[3] = audit:log
     *   ARGV[1] = stock name
     *   ARGV[2] = audit entry (JSON)
     *
     * Atomically: checks the stock exists in the bank and has supply, moves one unit from the bank
     * to the wallet, and appends the audit entry. Redis runs a script as one step, so a trade and
     * its log entry can't be separated, even if the instance that sent it dies right after.
     */
    private static final RedisScript<Long> BUY_SCRIPT = RedisScript.of("""
            local exists = redis.call('HEXISTS', KEYS[1], ARGV[1])
            if exists == 0 then return -1 end
            local qty = tonumber(redis.call('HGET', KEYS[1], ARGV[1]))
            if qty <= 0 then return -2 end
            redis.call('HINCRBY', KEYS[1], ARGV[1], -1)
            redis.call('HINCRBY', KEYS[2], ARGV[1], 1)
            redis.call('RPUSH', KEYS[3], ARGV[2])
            return 0
            """, Long.class);

    /*
     * SELL script: same keys and arguments. Atomically: checks the stock exists in the bank and
     * the wallet holds at least one, moves it back to the bank, and appends the audit entry.
     */
    private static final RedisScript<Long> SELL_SCRIPT = RedisScript.of("""
            local exists = redis.call('HEXISTS', KEYS[1], ARGV[1])
            if exists == 0 then return -1 end
            local walletQty = tonumber(redis.call('HGET', KEYS[2], ARGV[1]))
            if walletQty == nil or walletQty <= 0 then return -3 end
            redis.call('HINCRBY', KEYS[2], ARGV[1], -1)
            redis.call('HINCRBY', KEYS[1], ARGV[1], 1)
            redis.call('RPUSH', KEYS[3], ARGV[2])
            return 0
            """, Long.class);

    public void buy(String walletId, String stockName) {
        trade(BUY_SCRIPT, "buy", walletId, stockName);
    }

    public void sell(String walletId, String stockName) {
        trade(SELL_SCRIPT, "sell", walletId, stockName);
    }

    private void trade(RedisScript<Long> script, String type, String walletId, String stockName) {
        String entry;
        try {
            entry = mapper.writeValueAsString(new LogEntry(type, walletId, stockName));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize log entry", e);
        }
        Long result = redis.execute(script,
                List.of(BankService.BANK_KEY, walletKey(walletId), AuditService.LOG_KEY),
                stockName, entry);
        handleResult(result, stockName);
    }

    private void handleResult(Long result, String stockName) {
        long code = result == null ? OK : result;
        if (code == NO_STOCK) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Stock not found: " + stockName);
        } else if (code == NO_SUPPLY) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Bank has no supply of: " + stockName);
        } else if (code == NO_WALLET_STOCK) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Wallet has no stock to sell: " + stockName);
        }
    }

    public List<StockEntry> getWalletStocks(String walletId) {
        return redis.opsForHash().entries(walletKey(walletId))
                .entrySet().stream()
                .map(e -> new StockEntry((String) e.getKey(), Long.parseLong((String) e.getValue())))
                .toList();
    }

    public long getWalletStockQty(String walletId, String stockName) {
        Object val = redis.opsForHash().get(walletKey(walletId), stockName);
        return val == null ? 0L : Long.parseLong((String) val);
    }

    private String walletKey(String walletId) {
        return "wallet:" + walletId + ":stocks";
    }
}
