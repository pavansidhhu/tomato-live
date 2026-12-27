# Tomato Live architecture

```mermaid
flowchart LR
  C[Customer] --> API[Java HTTP handlers]
  R[Restaurant] --> API
  D[Rider] --> API
  P[Payment provider] -->|Signed webhook| API
  API -->|Serialized transaction| DB[(H2)]
  DB -->|Due jobs| W[Dispatch worker]
  W -->|Offer and retry time| DB
  D -->|Poll and accept| API
  DB --> S[SSE snapshots]
  S --> C
  API --> T[Support tools]
  T --> DB
  T -. Optional intent selection .-> M[Model]
```

## Data model

| Table | Keys and purpose |
| --- | --- |
| actors | id, role, capacity, latest lat/lng and server receipt time. Index on role, lat, lng and seen |
| orders | id, customer_id, restaurant_id, nullable rider_id, status, paid, total, destination, timestamps, original request. Unique customer_id and ikey |
| payments | Unique provider event ID and unique order_id |
| queue | One job per order_id, indexed by due time |
| offers | offer_id, unique order_id, rider_id, expiry. Index on rider_id and expiry |
| skipped | Composite order_id and rider_id with a cooldown deadline |

## Invariants and recovery

A signed payment with a matching total sets paid. The restaurant accepts and marks the order ready. READY and the queue insert share a transaction. A scheduled executor drains 20 due jobs per pass with a 75 ms delay. Unassigned orders with no eligible rider retry after one second. Due jobs and offers survive a restart on persistent storage.

The worker checks the bounding rectangle and computes great-circle distance for eligible riders. It excludes pings at least 60 seconds old. Active orders and unexpired offers consume slots. Acceptance checks offer ownership, time, rider freshness and active load inside the same synchronized transaction as the conditional READY update and queue cleanup. A competing or late accept gets HTTP 409 even before the worker clears an expired offer. After expiry the worker skips that rider for 30 seconds. A sole rider can become eligible again after the cooldown.

Customers and restaurants may cancel before pickup. Cancellation removes outstanding dispatch work. A silent assigned rider retains the assignment to avoid a second pickup. Tracking flags the rider offline and withholds the ETA. Operations must resolve abandoned deliveries manually.

## Capacity and trade-offs

Each ping updates one indexed row regardless of trip length. Location history is discarded. One embedded database and one transaction monitor simplify race handling but serialize writes. Each SSE connection reads a snapshot twice per second and sends changes or a ten-second refresh. At high subscriber counts these reads compete with dispatch. ETA uses distance and fixed speeds, without road routing or traffic data.

Use one replica. Multiple independent H2 files would diverge. For horizontal scaling, move state to a shared spatial database, lock order and rider records in consistent order, lease queue jobs and publish committed updates to streaming gateways. The simulator checks concurrency invariants in memory. It does not measure network latency or persistent-storage throughput.
