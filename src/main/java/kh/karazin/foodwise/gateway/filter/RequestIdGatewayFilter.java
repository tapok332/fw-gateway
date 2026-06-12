package kh.karazin.foodwise.gateway.filter;

import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Reactive {@link GlobalFilter} that ensures every request entering the
 * mesh carries an {@code X-Request-Id} correlation header.
 *
 * <ul>
 *     <li>If the inbound request already includes {@code X-Request-Id},
 *         that value is honoured and forwarded — useful when an upstream
 *         load balancer or curl session already supplies one.</li>
 *     <li>Otherwise a fresh UUIDv4 is generated.</li>
 *     <li>The chosen value is added to the mutated request (so downstream
 *         services see it) and to the response (so the caller can correlate
 *         its own logs against ours).</li>
 * </ul>
 *
 * <p>Runs at {@link Ordered#HIGHEST_PRECEDENCE} — strictly before the
 * existing JWT authentication filter (order {@code -100}) so that any
 * authentication-related logs are already tagged with the request id.
 */
@Component
public class RequestIdGatewayFilter implements GlobalFilter, Ordered {

    public static final String HEADER = "X-Request-Id";

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String existing = exchange.getRequest().getHeaders().getFirst(HEADER);
        String requestId = (existing == null || existing.isBlank())
                ? UUID.randomUUID().toString()
                : existing;

        ServerHttpRequest mutatedRequest = exchange.getRequest().mutate()
                .header(HEADER, requestId)
                .build();

        exchange.getResponse().getHeaders().set(HEADER, requestId);

        return chain.filter(exchange.mutate().request(mutatedRequest).build());
    }

    @Override
    public int getOrder() {
        // Runs before JwtAuthenticationFilter (order = -100) so its logs are
        // already tagged with the request id.
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
