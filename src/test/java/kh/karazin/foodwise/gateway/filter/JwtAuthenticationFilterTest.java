package kh.karazin.foodwise.gateway.filter;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Encoders;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link JwtAuthenticationFilter}.
 *
 * <p>The filter sits at the very front of the gateway chain and is the only
 * place where caller identity is established. Its responsibilities, in order
 * of importance:
 *
 * <ol>
 *     <li>Always strip caller-supplied {@code X-User-Id} / {@code X-User-Roles} /
 *         {@code X-Internal-Token} headers — these are gateway-controlled and
 *         must never be forwarded from an untrusted client.</li>
 *     <li>Reject protected paths that lack a {@code Bearer} token with 401.</li>
 *     <li>Allow anonymous access to a small allow-list of public paths.</li>
 *     <li>For valid JWTs, decode the subject/roles and forward them as
 *         downstream identity headers.</li>
 * </ol>
 */
class JwtAuthenticationFilterTest {

    private static final SecretKey SIGNING_KEY = Keys.secretKeyFor(io.jsonwebtoken.SignatureAlgorithm.HS256);
    private static final String SIGNING_KEY_BASE64 = Encoders.BASE64.encode(SIGNING_KEY.getEncoded());
    private static final String INTERNAL_SECRET = "test-internal-secret";

    private JwtAuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        filter = new JwtAuthenticationFilter(SIGNING_KEY_BASE64, INTERNAL_SECRET);
    }

    private static String signedToken(String userId, List<String> roles) {
        return Jwts.builder()
                .subject(userId)
                .claim("roles", roles)
                .issuedAt(Date.from(Instant.now()))
                .expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(SIGNING_KEY)
                .compact();
    }

    private static String expiredToken(String userId) {
        return Jwts.builder()
                .subject(userId)
                .issuedAt(Date.from(Instant.now().minusSeconds(120)))
                .expiration(Date.from(Instant.now().minusSeconds(60)))
                .signWith(SIGNING_KEY)
                .compact();
    }

    private record Captured(boolean invoked, ServerHttpRequest forwarded) {}

    private Captured runFilter(MockServerWebExchange exchange) {
        AtomicBoolean invoked = new AtomicBoolean(false);
        AtomicReference<ServerHttpRequest> capturedRequest = new AtomicReference<>();
        GatewayFilterChain chain = forwarded -> {
            invoked.set(true);
            capturedRequest.set(forwarded.getRequest());
            return Mono.empty();
        };
        filter.filter(exchange, chain).block();
        return new Captured(invoked.get(), capturedRequest.get());
    }

    @Nested
    @DisplayName("Header stripping (incoming spoof protection)")
    class HeaderStripping {

        @Test
        @DisplayName("strips caller-supplied X-User-Id even on a public path")
        void strips_x_user_id_on_public_path() {
            MockServerHttpRequest request = MockServerHttpRequest.get("/stores")
                    .header("X-User-Id", "spoofed-admin")
                    .header("X-User-Roles", "ADMIN")
                    .header("X-Internal-Token", "spoofed-secret")
                    .build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isTrue();
            assertThat(result.forwarded().getHeaders().getFirst("X-User-Id")).isNull();
            assertThat(result.forwarded().getHeaders().getFirst("X-User-Roles")).isNull();
            // Gateway always re-adds its own internal token; the value must not be the spoofed one.
            assertThat(result.forwarded().getHeaders().getFirst("X-Internal-Token"))
                    .isEqualTo(INTERNAL_SECRET);
        }
    }

    @Nested
    @DisplayName("Public path access")
    class PublicPaths {

        @Test
        @DisplayName("allows anonymous GET /stores without bearer token")
        void allows_anonymous_to_public_path() {
            MockServerHttpRequest request = MockServerHttpRequest.get("/stores").build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isTrue();
            assertThat(exchange.getResponse().getStatusCode()).isNull();
        }

        @Test
        @DisplayName("forwards valid JWT identity on public path when caller is authenticated")
        void public_path_with_valid_jwt_forwards_identity() {
            String userId = UUID.randomUUID().toString();
            String token = signedToken(userId, List.of("CLIENT"));
            MockServerHttpRequest request = MockServerHttpRequest.get("/stores")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isTrue();
            assertThat(result.forwarded().getHeaders().getFirst("X-User-Id")).isEqualTo(userId);
            assertThat(result.forwarded().getHeaders().getFirst("X-User-Roles")).isEqualTo("CLIENT");
            // Authorization header must not be forwarded downstream.
            assertThat(result.forwarded().getHeaders().getFirst(HttpHeaders.AUTHORIZATION)).isNull();
        }

        @Test
        @DisplayName("/surprise-boxes/{id}/reserve is NOT public (carve-out from /surprise-boxes prefix)")
        void surprise_boxes_reserve_requires_auth() {
            MockServerHttpRequest request =
                    MockServerHttpRequest.post("/surprise-boxes/" + UUID.randomUUID() + "/reserve").build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    @Nested
    @DisplayName("Protected path access")
    class ProtectedPaths {

        @Test
        @DisplayName("returns 401 on /orders/{id} without bearer token")
        void protected_path_without_bearer_returns_401() {
            MockServerHttpRequest request =
                    MockServerHttpRequest.get("/orders/" + UUID.randomUUID()).build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        @Test
        @DisplayName("returns 401 on protected path with invalid bearer token")
        void protected_path_with_invalid_bearer_returns_401() {
            MockServerHttpRequest request = MockServerHttpRequest.get("/orders/abc")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer not-a-real-jwt")
                    .build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        @Test
        @DisplayName("returns 401 on protected path with expired bearer token")
        void protected_path_with_expired_bearer_returns_401() {
            MockServerHttpRequest request = MockServerHttpRequest.get("/orders/abc")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredToken(UUID.randomUUID().toString()))
                    .build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    /**
     * Pack 1, task 1.4 — fixture for the actuator-exposure regression.
     *
     * <p>Before the fix, {@code /actuator} was listed in {@code PUBLIC_PATHS} and the
     * Spring Cloud Gateway routes endpoint ({@code /actuator/gateway/routes}) was
     * publicly reachable, leaking the full routing table including downstream URIs
     * and per-route filter chains.
     *
     * <p>After the fix, {@code /actuator/**} on the main 8080 port is treated like
     * any other protected path — no bearer token, no access. Management endpoints
     * are served on a dedicated 8081 port that is not exposed by docker-compose.
     */
    @Nested
    @DisplayName("Actuator exposure (Pack 1, task 1.4)")
    class ActuatorPaths {

        @Test
        @DisplayName("/actuator/gateway/routes on main port requires auth and returns 401 without bearer")
        void actuator_gateway_routes_requires_auth() {
            MockServerHttpRequest request = MockServerHttpRequest.get("/actuator/gateway/routes").build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        @Test
        @DisplayName("/actuator/health on main port also requires auth (probes hit 8081 directly, not via main port)")
        void actuator_health_on_main_port_requires_auth() {
            MockServerHttpRequest request = MockServerHttpRequest.get("/actuator/health").build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }

        @Test
        @DisplayName("arbitrary /actuator/* subpath also blocked")
        void actuator_arbitrary_subpath_blocked() {
            MockServerHttpRequest request = MockServerHttpRequest.get("/actuator/env").build();
            MockServerWebExchange exchange = MockServerWebExchange.from(request);

            Captured result = runFilter(exchange);

            assertThat(result.invoked()).isFalse();
            assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }
}
