# stock-exchange

A simplified stock market simulation REST API. Supports wallet management, bank stock control, buy/sell operations, and an audit log. Built to be highly available — killing one instance doesn't kill the service.

## Stack

- **Java 21** + Spring Boot 3.5
- **Redis** — shared state across all instances. Each trade and its audit-log entry run as one Lua script, so they happen together or not at all
- **nginx** — load balancer: retries requests on failed instances and re-resolves instances after a restart
- **Docker Compose** — orchestration

## Architecture

```
Client
  │
  ▼
nginx (port $PORT, default 8080)
  │  round-robin + failover
  ├──▶ app instance 1
  ├──▶ app instance 2
  └──▶ app instance 3
          │
          ▼
        Redis
```

All app instances are stateless — Redis holds everything. When an instance is killed via `POST /chaos`, nginx automatically routes subsequent requests to the remaining instances. Docker's `restart: always` brings the killed container back up in the background.

## Startup

```bash
PORT=8080 docker compose up --build --scale app=3
```

On Windows:
```cmd
set PORT=8080 && docker compose up --build --scale app=3
```

The service will be available at `http://localhost:PORT`.

To stop:
```bash
docker compose down
```

## Endpoints

### Bank

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/stocks` | Returns current bank state |
| `POST` | `/stocks` | Replaces bank state entirely |

**POST /stocks** — request body:
```json
{
  "stocks": [
    {"name": "AAPL", "quantity": 100},
    {"name": "GOOG", "quantity": 50}
  ]
}
```

**GET /stocks** — response:
```json
{
  "stocks": [
    {"name": "AAPL", "quantity": 99},
    {"name": "GOOG", "quantity": 50}
  ]
}
```

---

### Wallets

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/wallets/{wallet_id}/stocks/{stock_name}` | Buy or sell a single stock |
| `GET` | `/wallets/{wallet_id}` | Returns all stocks in a wallet |
| `GET` | `/wallets/{wallet_id}/stocks/{stock_name}` | Returns quantity of one stock in a wallet |

**POST /wallets/{wallet_id}/stocks/{stock_name}** — request body:
```json
{"type": "buy"}
```
or
```json
{"type": "sell"}
```

Responses:
- `200` — operation succeeded
- `404` — stock was never added to the bank
- `400` — bank has no supply (buy) or wallet has no stock (sell)

Wallets are created implicitly on first operation — no separate creation step needed.

**GET /wallets/{wallet_id}** — response:
```json
{
  "id": "w1",
  "stocks": [
    {"name": "AAPL", "quantity": 2}
  ]
}
```

**GET /wallets/{wallet_id}/stocks/{stock_name}** — response:
```
2
```

---

### Audit log

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/log` | Returns all successful operations in order |

Only successful buy/sell operations are logged. Failed attempts (404, 400) are not recorded.

**GET /log** — response:
```json
{
  "log": [
    {"type": "buy", "wallet_id": "w1", "stock_name": "AAPL"},
    {"type": "sell", "wallet_id": "w1", "stock_name": "AAPL"}
  ]
}
```

---

### Chaos

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/chaos` | Kills the instance serving this request |

The instance halts at once, like a crash (no response, so this call itself returns `502`). The service stays available: nginx sends the following requests to the other instances, and Docker's `restart: always` policy brings the killed one back. A request that was already being processed by an instance at the moment it dies can fail with `502`; nginx doesn't resend a `POST` that may already have run.

## Tests

```bash
./mvnw test                       # integration tests against a real Redis (Testcontainers; needs Docker)
scripts/failover-test.sh 600 15   # 3 instances, 600 trades, 15 instances killed mid-run
```

The integration tests cover the bank, buy and sell, every error status, the audit log, and 200 concurrent buys of 50 shares (exactly 50 succeed, nothing is oversold).

The failover test starts the whole stack with `--scale app=3` and keeps trading while it kills instances through `/chaos`. It passes only if every trade request still gets an answer from a surviving instance, no stock is created or lost (bank plus wallets equals the starting supply), and the audit log has exactly one entry per successful trade. Last local run: 600 trades, 15 kills, 0 failed requests. CI runs both on every push.

## Quick test flow

```bash
# Seed the bank
curl -X POST http://localhost:8080/stocks \
  -H "Content-Type: application/json" \
  -d '{"stocks":[{"name":"AAPL","quantity":10}]}'

# Buy
curl -X POST http://localhost:8080/wallets/w1/stocks/AAPL \
  -H "Content-Type: application/json" \
  -d '{"type":"buy"}'

# Check wallet
curl http://localhost:8080/wallets/w1

# Check log
curl http://localhost:8080/log

# Kill an instance — service should stay up
curl -X POST http://localhost:8080/chaos
curl http://localhost:8080/stocks
```