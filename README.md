# Tomato Live

Single-city dispatch API. Java 21+, JDK HttpServer, Gson and embedded H2. Build with Maven 3.9 or open pom.xml in IntelliJ. The executable JAR contains its runtime dependencies.

## Start an evaluation instance

From this folder in PowerShell run the following. If using a prebuilt JAR, skip Maven and substitute its path for target/tomato.jar.

```powershell
mvn package
$env:JWT_SECRET = [guid]::NewGuid().ToString() + [guid]::NewGuid().ToString()
$env:ENABLE_EVAL = '1'
$env:WEBHOOK_SECRET = (Read-Host "Enter the evaluation webhook value from the brief")
java -jar target/tomato.jar
```

Keep the JWT key stable across restarts. Visit http://127.0.0.1:3000/docs for the API reference, /openapi.json for the specification and /health for a probe. Run `java -jar target/tomato.jar --admin` with the same environment to mint an operations token. Tokens last 24 hours.

For Docker run the following in that same shell with the server stopped.

```powershell
docker build -t tomato-live .
docker run --rm -p 3000:3000 -v tomato-data:/data -e JWT_SECRET -e ENABLE_EVAL -e WEBHOOK_SECRET tomato-live
```

Deploy one container with a writable persistent volume at /data, HTTPS termination and proxy buffering disabled for SSE. PORT defaults to 3000. Outside Docker set HOST=0.0.0.0 for external traffic and DB to a persistent H2 base path such as ./tomato without the .mv.db extension. Evaluation mode permits public account creation and requires the brief's signing value. Isolate it from real orders. Disable ENABLE_EVAL and set a private webhook secret outside evaluation. Production onboarding, menu pricing and refunds are outside this mock service.

## Exercise the contract

All paths below start with /api. Send JSON and Authorization Bearer JWT (header value `Bearer <token>`) except for seeding and payment. Errors have shape `{"error":{"code":409,"message":"Offer unavailable"}}`.

1. POST /eval/actors with `{"riders":2,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}`. Use each returned actor's token for their actions. All actors initially share the provided point.
2. As a rider POST /riders/{id}/location with `{"lat":12.972,"lng":77.591}` every five seconds.
3. As a customer POST /orders with header Idempotency-Key set to a fresh UUID and body `{"restaurant_id":"<id>","total":250,"delivery_location":{"lat":13,"lng":77.6}}`. Use integer minor units. Alternatively supply items with price and quantity instead of total. The mock trusts the quoted total. Equivalent JSON retries by that customer return the same order. Changed payloads conflict.
4. POST /payments/webhook with `{"id":"evt-1","type":"payment.succeeded","data":{"order_id":"<id>","amount":250}}`. Set X-Signature to `t=<seconds>,v1=<hex>` using HMAC-SHA256 over the decimal Unix seconds, a dot and the exact raw body. See Simulator.java for a working signer. Skew limit is five minutes. Duplicate event IDs and repeat payments return 409 without a second mutation. Payment marks PLACED as paid.
5. Restaurant POST /orders/{id}/status with `{"status":"ACCEPTED"}`, then READY. Customer or restaurant may send CANCELLED until pickup. Cancellation removes queued work and releases capacity.
6. Rider GET /riders/{id}/offers then POST /riders/{id}/offers/{offerId}/accept with an empty body. Assigned rider posts PICKED_UP then DELIVERED to the status endpoint.
7. Customer GET /orders/{id} or stream GET /orders/{id}/track using `curl -N -H "Authorization: Bearer $TOKEN" "$BASE/api/orders/$ID/track"`. Each SSE data field is a complete JSON snapshot on connect, on changes observed at 500 ms intervals and every ten seconds. Reconnect for current state. ETA uses remaining estimated prep, pickup and dropoff distances with a 1.25 road factor at 20 km/h plus handoff time. It is unavailable for unpaid, terminal or stale assigned orders.
8. Customer or admin POST /support/ask with `{"order_id":"<id>","question":"Why is it late?"}`. Set OPENAI_API_KEY to enable model tool selection and optionally MODEL. Only the question is sent to the model. Without a key or on failure a local intent rule selects the tool. Both paths render database facts directly. Ops can read delay_reason on orders. Kitchen delay starts after 15 minutes in ACCEPTED and long transit after 30 minutes in PICKED_UP. Labels describe observations and do not infer traffic or other unobserved causes.

## Dispatch walkthrough

READY and its queue record commit together. A timer outside request handling drains up to 20 due jobs every 75 ms. Failed searches retry after a second. RADIUS_KM defaults to 5. Each ping updates a single indexed actor row and the latest server timestamp. The composite B-tree uses role and latitude to narrow the scan before filtering longitude and freshness. No ping history accumulates. The worker bounds candidates by rectangle, excludes riders silent for 60 seconds and ranks by exact great-circle distance.

Store.tx serializes transactions on a single embedded JDBC connection. It commits on success and rolls back on failure. A unique order constraint permits one outstanding offer. Pending offers reserve slots alongside active deliveries. Acceptance checks owner, expiry, freshness and active load under the lock, conditionally updates an unassigned READY row, then deletes the offer and job together. Late accepts get 409 even before cleanup. After 30 seconds the worker rotates to another eligible rider and skips the previous rider for 30 seconds. An assigned rider going offline stays assigned to avoid duplicate pickup.

Authenticated requests have a per-subject fixed window limit of 3000 per minute, configurable via RATE_LIMIT. Rate counters are process-local. SSE readers run on virtual threads. The scheduled worker runs independently of HTTP handlers. Database access is serialized, and each connected stream checks for changes twice per second. This design targets a single instance. For horizontal scaling move the transaction and spatial index to a shared transactional store and distribute notifications through pub/sub.

## Verification

After packaging, run the Java integration suite and simulator.

```powershell
java -cp target/tomato.jar tomato.Simulator
java -cp target/tomato.jar tomato.Simulator 300
```

The first command creates 200 orders. The second creates 300. Both start with isolated checks for auth, idempotency, signed payments, cancellation, stale riders, expiry rotation, tracking and ETA. Stored deadlines are moved back for the expiry checks. Without a model key the suite also checks local support routing.

The simulator uses an in-memory H2 database, 100 moving riders and two concurrent acceptance attempts per offer. It checks assignments before completing deliveries to release capacity. Virtual threads drive the same handler used by the HTTP server. It captures SSE output in memory. This is an accelerated integration test with no network or disk latency. It does not establish production throughput.

For a network smoke test after starting the service, run these commands in another PowerShell session.

```powershell
Invoke-RestMethod http://127.0.0.1:3000/health
Invoke-RestMethod http://127.0.0.1:3000/openapi.json
```


## Evaluation accounts and environment

Copy the variable names from [.env.example](.env.example) into the host's environment settings. Java reads the process environment directly. Generate a private JWT_SECRET of at least 32 random characters and configure WEBHOOK_SECRET with the exact evaluator value from the brief. Neither value belongs in Git. Keep ENABLE_EVAL=1 for scoring. Use a single always-on Docker instance, bind to 0.0.0.0 on the assigned PORT and mount writable persistent storage at /data. Set the health check to /health. The root and /docs serve the same public API guide.

Test accounts are issued on demand. In PowerShell, replace the local origin with the deployment origin for remote testing.

```powershell
$base = 'http://127.0.0.1:3000'
$actors = Invoke-RestMethod -Method Post -Uri "$base/api/eval/actors" -ContentType 'application/json' -Body '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}'
$customer = @{Authorization="Bearer $($actors.customers[0].token)"}
$restaurant = @{Authorization="Bearer $($actors.restaurants[0].token)"}
$rider = @{Authorization="Bearer $($actors.riders[0].token)"}
Invoke-RestMethod "$base/api/riders/$($actors.riders[0].id)/offers" -Headers $rider
```

Pass the corresponding header map to each role's requests. Admin tokens are minted locally by the operator. Never share admin tokens publicly.

## Feature status

| Area | Status |
| --- | --- |
| JWT, role checks, order transitions, idempotency | Implemented |
| Signed mock payment and replay protection | Implemented |
| Location ingestion, offline filtering, queued dispatch and expiry | Implemented |
| SSE tracking and distance-based ETA | Implemented. Updates can coalesce in a 500 ms interval |
| Support and delay labels | Database-backed answers. Model selection requires OPENAI_API_KEY. Local routing tested |
| Rate limiting | Per authenticated subject, fixed minute window |
| Route optimization and surge pricing | Not implemented. Capacity permits simultaneous orders |
| Scale | 300-order simulator with 100 riders passed locally. Daily production traffic and public uptime remain unverified |

See [ARCHITECTURE.md](ARCHITECTURE.md) for data flow, constraints and failure handling.

## AI usage log

- OpenAI Codex assisted with the original prototype, Java port, database design, API handlers, simulator, documentation and packaging. Local checks covered the order lifecycle and concurrent acceptance.
- At runtime the optional model receives the question and selects locate_order or explain_delay. The server checks ownership and retrieves the authorized order. It builds the answer from database values and ignores model-generated arguments and prose.
- No external model credentials were used in local testing. Live model calls remain unverified.
