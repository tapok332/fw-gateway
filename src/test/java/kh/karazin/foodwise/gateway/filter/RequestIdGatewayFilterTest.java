package kh.karazin.foodwise.gateway.filter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link RequestIdGatewayFilter}.
 *
 * <p>The reactive global filter must:
 * <ol>
 *     <li>Generate a UUIDv4 when no client {@code X-Request-Id} header is present
 *         and forward it to downstream services via the mutated request, and to
 *         the caller via the response.</li>
 *     <li>Honour and propagate the client-supplied header when present.</li>
 * </ol>
 */
class RequestIdGatewayFilterTest {

    private RequestIdGatewayFilter filter;

    @BeforeEach
    void setUp() {
        filter = new RequestIdGatewayFilter();
    }

    @Test
    @DisplayName("Generates a UUID when X-Request-Id header is missing and forwards it downstream + back to caller")
    void should_generate_uuid_when_header_missing() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/api/anything").build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<String> downstreamHeader = new AtomicReference<>();
        GatewayFilterChain chain = forwarded -> {
            downstreamHeader.set(forwarded.getRequest().getHeaders().getFirst(RequestIdGatewayFilter.HEADER));
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        String forwarded = downstreamHeader.get();
        assertThat(forwarded).isNotNull();
        // Must be a valid UUID string.
        UUID.fromString(forwarded); // throws if not a UUID
        // Response echoes the same id back to the caller.
        assertThat(exchange.getResponse().getHeaders().getFirst(RequestIdGatewayFilter.HEADER))
                .isEqualTo(forwarded);
    }

    @Test
    @DisplayName("Honours client-supplied X-Request-Id header and forwards it downstream + back to caller")
    void should_honour_client_supplied_header() {
        String clientRequestId = "client-correlation-id-987";
        MockServerHttpRequest request = MockServerHttpRequest.get("/api/anything")
                .header(RequestIdGatewayFilter.HEADER, clientRequestId)
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        AtomicReference<ServerHttpRequest> capturedRequest = new AtomicReference<>();
        GatewayFilterChain chain = forwarded -> {
            capturedRequest.set(forwarded.getRequest());
            return Mono.empty();
        };

        filter.filter(exchange, chain).block();

        ServerWebExchange forwardedExchange = exchange;
        assertThat(capturedRequest.get().getHeaders().getFirst(RequestIdGatewayFilter.HEADER))
                .isEqualTo(clientRequestId);
        assertThat(forwardedExchange.getResponse().getHeaders().getFirst(RequestIdGatewayFilter.HEADER))
                .isEqualTo(clientRequestId);
    }
}
