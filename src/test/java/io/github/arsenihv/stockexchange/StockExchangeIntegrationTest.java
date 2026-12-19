package io.github.arsenihv.stockexchange;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.fasterxml.jackson.databind.JsonNode;

/** The REST API of one instance against a real Redis (Testcontainers). */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StockExchangeIntegrationTest {

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @Autowired
    TestRestTemplate rest;

    @Autowired
    StringRedisTemplate redisTemplate;

    @BeforeEach
    void emptyRedis() {
        redisTemplate.getConnectionFactory().getConnection().serverCommands().flushAll();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private HttpStatusCode setBank(Object stocks) {
        return rest.postForEntity("/stocks", Map.of("stocks", stocks), String.class).getStatusCode();
    }

    private HttpStatusCode trade(String wallet, String stock, String type) {
        return rest.postForEntity("/wallets/" + wallet + "/stocks/" + stock, Map.of("type", type), String.class)
                .getStatusCode();
    }

    private long bankQty(String stock) {
        JsonNode stocks = rest.getForObject("/stocks", JsonNode.class).get("stocks");
        for (JsonNode s : stocks) {
            if (s.get("name").asText().equals(stock)) {
                return s.get("quantity").asLong();
            }
        }
        return -1;
    }

    private long walletQty(String wallet, String stock) {
        return rest.getForObject("/wallets/" + wallet + "/stocks/" + stock, Long.class);
    }

    private JsonNode log() {
        return rest.getForObject("/log", JsonNode.class).get("log");
    }

    // ── bank ─────────────────────────────────────────────────────────────────

    @Test
    void setStocksReplacesTheWholeBank() {
        assertThat(setBank(List.of(Map.of("name", "AAPL", "quantity", 5), Map.of("name", "GOOG", "quantity", 1))))
                .isEqualTo(HttpStatus.OK);
        assertThat(setBank(List.of(Map.of("name", "MSFT", "quantity", 2)))).isEqualTo(HttpStatus.OK);

        JsonNode stocks = rest.getForObject("/stocks", JsonNode.class).get("stocks");
        assertThat(stocks).hasSize(1);
        assertThat(bankQty("MSFT")).isEqualTo(2);
    }

    @Test
    void invalidBankUpdatesAreRejectedAndChangeNothing() {
        setBank(List.of(Map.of("name", "AAPL", "quantity", 5)));

        assertThat(setBank(List.of(Map.of("name", "AAPL", "quantity", -1)))).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(setBank(List.of(Map.of("name", "X", "quantity", 1), Map.of("name", "X", "quantity", 2))))
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(rest.postForEntity("/stocks", Map.of(), String.class).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);

        assertThat(bankQty("AAPL")).isEqualTo(5);
    }

    // ── trading ──────────────────────────────────────────────────────────────

    @Test
    void buyAndSellMoveOneUnitBetweenBankAndWallet() {
        setBank(List.of(Map.of("name", "AAPL", "quantity", 2)));

        assertThat(trade("w1", "AAPL", "buy")).isEqualTo(HttpStatus.OK);
        assertThat(bankQty("AAPL")).isEqualTo(1);
        assertThat(walletQty("w1", "AAPL")).isEqualTo(1);

        assertThat(trade("w1", "AAPL", "sell")).isEqualTo(HttpStatus.OK);
        assertThat(bankQty("AAPL")).isEqualTo(2);
        assertThat(walletQty("w1", "AAPL")).isZero();
    }

    @Test
    void failedTradesAreRefusedWithTheRightStatus() {
        setBank(List.of(Map.of("name", "AAPL", "quantity", 0)));

        assertThat(trade("w1", "NOPE", "buy")).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(trade("w1", "AAPL", "buy")).isEqualTo(HttpStatus.BAD_REQUEST);   // no supply
        assertThat(trade("w1", "AAPL", "sell")).isEqualTo(HttpStatus.BAD_REQUEST);  // wallet holds none
        assertThat(trade("w1", "AAPL", "steal")).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(log()).isEmpty();
    }

    @Test
    void auditLogRecordsEverySuccessfulTradeInOrder() {
        setBank(List.of(Map.of("name", "AAPL", "quantity", 1)));
        trade("w1", "AAPL", "buy");
        trade("w2", "AAPL", "buy");   // refused: no supply left
        trade("w1", "AAPL", "sell");

        JsonNode log = log();
        assertThat(log).hasSize(2);
        assertThat(log.get(0).get("type").asText()).isEqualTo("buy");
        assertThat(log.get(0).get("wallet_id").asText()).isEqualTo("w1");
        assertThat(log.get(0).get("stock_name").asText()).isEqualTo("AAPL");
        assertThat(log.get(1).get("type").asText()).isEqualTo("sell");
    }

    @Test
    void concurrentBuysNeverOversell() throws Exception {
        int supply = 50;
        int buyers = 200;
        setBank(List.of(Map.of("name", "AAPL", "quantity", supply)));

        List<Callable<HttpStatusCode>> calls = new ArrayList<>();
        for (int i = 0; i < buyers; i++) {
            String wallet = "w" + (i % 10);
            calls.add(() -> trade(wallet, "AAPL", "buy"));
        }
        List<HttpStatusCode> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(32)) {
            for (Future<HttpStatusCode> f : pool.invokeAll(calls)) {
                results.add(f.get());
            }
        }

        long ok = results.stream().filter(s -> s.equals(HttpStatus.OK)).count();
        long held = 0;
        for (int w = 0; w < 10; w++) {
            held += walletQty("w" + w, "AAPL");
        }
        assertThat(ok).isEqualTo(supply);
        assertThat(results).filteredOn(s -> !s.equals(HttpStatus.OK)).allMatch(s -> s.equals(HttpStatus.BAD_REQUEST));
        assertThat(bankQty("AAPL")).isZero();
        assertThat(held).isEqualTo(supply);
        assertThat(log()).hasSize(supply);
    }
}
