# fw-gateway

[← FoodWise platform overview](https://github.com/tapok332/foodwise-platform)

The single public entry point for the FoodWise food-rescue marketplace.
All traffic from the web app (`fw-client-ui`) and any external client flows through this service on port **8080**; no downstream service port is reachable from outside the Docker network.

![Java 25](https://img.shields.io/badge/Java-25-blue?logo=openjdk)
![Spring Boot 4.0.5](https://img.shields.io/badge/Spring%20Boot-4.0.5-brightgreen?logo=springboot)
![Spring Cloud Gateway](https://img.shields.io/badge/Spring%20Cloud%20Gateway-WebFlux-brightgreen?logo=spring)
![WebFlux / Netty](https://img.shields.io/badge/Runtime-WebFlux%20%2F%20Netty-informational)
![Redis 7.4](https://img.shields.io/badge/Redis-7.4-red?logo=redis)
![Port 8080](https://img.shields.io/badge/port-8080-lightgrey)

---

## Overview

fw-gateway fronts **9 microservices** (auth, profile, store, surprisebox, cart, order, payment, favorites, and store home). It owns every cross-cutting concern so that downstream services stay focused on business logic:

- JWT validation and identity propagation
- Anti-spoofing header stripping
- Per-client IP rate limiting (Redis-backed)
- Per-route Resilience4j circuit breakers with a unified fallback
- CORS policy
- Distributed request tracing (`X-Request-Id`)
- Actuator isolation (internal management port, never exposed publicly)

---

## Engineering Highlights

### JWT Validation and Header Propagation

`JwtAuthenticationFilter` (`filter/JwtAuthenticationFilter.java`) runs as a `GlobalFilter` at order `-100` — before every route filter chain. On every inbound request it:

1. **Strips** `X-User-Id`, `X-User-Roles`, and `X-Internal-Token` from the client request unconditionally, preventing header-spoofing attacks from outside.
2. Validates the `Authorization: Bearer <token>` against the HMAC-SHA key derived from `JWT_SECRET_ACCESS`.
3. Extracts `sub` (user UUID) and `roles` (string list) from the verified claims.
4. Injects `X-User-Id` and `X-User-Roles` into the mutated downstream request.
5. Injects `X-Internal-Token` (value from `INTERNAL_SERVICE_SECRET`) so downstream services can distinguish calls originating from the gateway.

Public paths (see table below) allow anonymous access without a token. Notably, if a `Bearer` token **is** present on a public path, it is still parsed and the identity headers are set — this lets admin-only operations (e.g. `POST /categories`) work over the same public route predicate without a separate private route.

The `/surprise-boxes/**/reserve` sub-path is explicitly carved out of the public set and requires a valid JWT, even though `/surprise-boxes/**` is otherwise public.

### Redis-Backed Rate Limiting

Applied on the `/auth/**` route (token issuance endpoint — the highest-risk surface). The key resolver is `ipKeyResolver` (`config/RateLimiterConfig.java`), which keys buckets by the client's remote IP address. Current limits: **10 req/s replenish rate, burst capacity 20**. Because the resolver is a plain Spring `@Bean`, swapping to a user-aware resolver (e.g. keyed by `X-User-Id` post-auth) requires changing a single line.

### Per-Route Circuit Breakers and Fallback

Every route has a dedicated Resilience4j `CircuitBreaker` instance (e.g. `orderCircuitBreaker`, `paymentCircuitBreaker`) configured via `application.yml`. Shared defaults: sliding window 10 calls, 50% failure threshold, 10s wait in open state, 3 probe calls in half-open. On open, traffic is forwarded to `forward:/fallback/default` — a `FallbackController` that accepts all HTTP methods (`@RequestMapping`) and returns a structured 503 response.

Time limits are tuned per route: the default is **4 s**; `orderCircuitBreaker` and `paymentCircuitBreaker` allow **10 s** to accommodate the synchronous Stripe API round-trip (~0.6 s) plus DB writes and outbox flush.

### Distributed Tracing with X-Request-Id

`RequestIdGatewayFilter` (`filter/RequestIdGatewayFilter.java`) runs at `HIGHEST_PRECEDENCE` (before `JwtAuthenticationFilter` at `-100`). It accepts an existing `X-Request-Id` from an upstream load balancer or curl session; otherwise it generates a fresh UUIDv4. The chosen value is forwarded to all downstream services and echoed back on the response, so client-side logs can be correlated with server-side traces.

The logging pattern in `application.yml` includes `requestId` and `userId` in the MDC pattern:
```
%5p [${spring.application.name:-},%X{requestId:-},%X{userId:-}]
```

### Actuator Isolation

The management server is bound to port **8081** (`management.server.port=8081`), which docker-compose does not publish to the host. Only `health` and `info` endpoints are exposed — the `gateway` endpoint (which would reveal the full routing table and downstream URIs) is explicitly excluded. Any `/actuator/*` request arriving at the public port 8080 is rejected by `JwtAuthenticationFilter` because `/actuator` is not in the public path set.

---

## Routes

Verified against `src/main/resources/application.yml`:

| Path prefix | Downstream service | Internal port |
|---|---|---|
| `/auth/**` | fw-auth-service | 8081 |
| `/profiles/**`, `/addresses/**` | fw-profile-service | 8082 |
| `/home/**` | fw-store-service | 8083 |
| `/stores/**`, `/categories/**`, `/menu-items/**`, `/promos/**`, `/media/**` | fw-store-service | 8083 |
| `/surprise-boxes/**` | fw-surprisebox-service | 8084 |
| `/cart/**` | fw-cart-service | 8085 |
| `/orders/**` | fw-order-service | 8086 |
| `/payments/**`, `/payment-methods/**` | fw-payment-service | 8087 |
| `/favorites/**` | fw-favorites-service | 8088 |

**Public paths** (no JWT required): `/auth/**`, `/stores/**`, `/home/**`, `/categories/**`, `/menu-items/**`, `/promos/**`, `/media/**`, `/surprise-boxes/**` (except `**/reserve`), `/payments/webhook`, `/swagger-ui/**`, `/v3/api-docs/**`, `/fallback/**`.

Everything else requires a valid `Authorization: Bearer` header.

---

## Security Model

| Concern | Mechanism |
|---|---|
| Authentication | JWT (HMAC-SHA, `JWT_SECRET_ACCESS`) validated at the edge; downstream services receive pre-verified identity only |
| Anti-spoofing | `X-User-Id`, `X-User-Roles`, `X-Internal-Token` stripped from every inbound client request unconditionally |
| Internal trust | `X-Internal-Token: ${INTERNAL_SERVICE_SECRET}` added by the gateway; downstream services reject requests lacking it |
| Rate limiting | Redis token-bucket per client IP on `/auth/**`; key resolver is swappable |
| Actuator | Served on management port 8081, not published externally; routing table endpoint disabled |
| CORS | Explicit origin allowlist via `cors.allowed-origins`; no wildcard |

---

## Why Spring Cloud Gateway

The existing README (written during the technology-selection phase) detailed the evaluation. Summary for reference:

**Alternatives evaluated:**

| Candidate | Strengths | Why not chosen here |
|---|---|---|
| **nginx** | Minimal footprint (~10–30 MB), battle-tested throughput | No native JWT verify (requires nginx-plus or OpenResty + Lua); custom filter logic is a foreign DSL |
| **Traefik v3** | Cloud-native auto-discovery, Let's Encrypt built-in | Custom JWT requires a `ForwardAuth` side-call to auth-service (extra hop); circuit breaker support is thinner than Resilience4j |
| **Kong** | Rich plugin ecosystem (JWT, rate-limit, OAuth2 built in), DB-less mode | Extra service to operate; overkill for a 9-service platform at this stage |
| **Envoy / Istio** | Production-grade, HTTP/3, gRPC, fine-grained observability | xDS API complexity; service mesh requires a separate control plane |
| **Spring Cloud Gateway MVC (servlet)** | Simpler than WebFlux, familiar blocking I/O | Lower throughput on reactive backends; WebFlux is a better fit for I/O-heavy downstream calls |

**Why Spring Cloud Gateway WebFlux won:**

1. **Uniform stack.** The entire backend is Spring Boot 4 / Java 25. One toolchain for builds, metrics (Micrometer), structured logging, and deployment pipelines.
2. **JWT filter as plain Java.** `JwtAuthenticationFilter` shares the same `JWT_SECRET_ACCESS` and JJWT utilities as fw-auth-service. Equivalent on nginx would require Lua or an extra ForwardAuth hop.
3. **Resilience4j first-class.** Declarative per-route circuit breakers with adaptive failure-rate thresholds and explicit fallback URIs. nginx/Traefik have no equivalent.
4. **Reactive Netty.** Non-blocking I/O means one thread services many concurrent clients. Important when downstream services make heavy DB and inter-service calls.
5. **Swappable key resolvers.** `ipKeyResolver` is a `@Bean` — replacing it with a user-aware resolver takes one line, with no config-file templating or Lua scripting.

**Honest trade-offs:**

| Aspect | Reality |
|---|---|
| **Idle RAM** | ~300–500 MB (JVM). nginx ~20 MB, Traefik ~50 MB |
| **Cold start** | 15–30 s. nginx/Traefik start in seconds. Rolling deploys need a warm second instance or blue-green |
| **Tail latency** | JVM GC pauses cause periodic spikes at high RPS; nginx/Envoy are unaffected |
| **Ops surface** | Spring/Netty CVE patches and Java version updates add maintenance overhead |
| **Lock-in** | Custom filters are Spring API; migrating to Traefik/Envoy means rewriting the JWT filter |

**When to reconsider:** sustained thousands of RPS (GC becomes a bottleneck — prefer Envoy); polyglot backends (Spring-stack advantage disappears — prefer Traefik/Envoy); Kubernetes service mesh adoption (gateway-as-app overlaps with sidecar — use ingress/egress gateway); API monetization with partner keys (Kong/Tyk have billing built in).

---

## Configuration

| Environment variable | Required | Description |
|---|---|---|
| `JWT_SECRET_ACCESS` | Yes | Base64-encoded HMAC-SHA key for JWT verification |
| `INTERNAL_SERVICE_SECRET` | Yes | Shared secret injected as `X-Internal-Token` for internal calls |
| `CORS_ALLOWED_ORIGINS` | No | Default: `http://localhost:3000` |
| `SPRING_DATA_REDIS_HOST` | No | Default: `localhost` |
| `SPRING_DATA_REDIS_PORT` | No | Default: `6379` |
| `SERVICES_AUTH_URL` | No | Default: `http://auth-service:8081` |
| `SERVICES_PROFILE_URL` | No | Default: `http://profile-service:8082` |
| `SERVICES_STORE_URL` | No | Default: `http://store-service:8083` |
| `SERVICES_SURPRISEBOX_URL` | No | Default: `http://surprisebox-service:8084` |
| `SERVICES_CART_URL` | No | Default: `http://cart-service:8085` |
| `SERVICES_ORDER_URL` | No | Default: `http://order-service:8086` |
| `SERVICES_PAYMENT_URL` | No | Default: `http://payment-service:8087` |
| `SERVICES_FAVORITES_URL` | No | Default: `http://favorites-service:8088` |

---

## Running

**Full stack (recommended)** — starts all services, Redis, and databases via Docker Compose from the project root:

```bash
cd ..
docker compose up
```

Gateway is then reachable at `http://localhost:8080`.

**Standalone** (gateway only, requires Redis and downstream services running separately):

```bash
export JWT_SECRET_ACCESS=<base64-key>
export INTERNAL_SERVICE_SECRET=<secret>
./gradlew bootRun
```

---

## Testing

```bash
# Unit tests only
./gradlew test

# Smoke test — health check via gateway public port
curl http://localhost:8080/actuator/health   # expects 404 (actuator not on public port)

# Internal management port
curl http://localhost:8081/actuator/health   # expects {"status":"UP"}
```

Test coverage: `JwtAuthenticationFilterTest` and `RequestIdGatewayFilterTest` in `src/test/`.

