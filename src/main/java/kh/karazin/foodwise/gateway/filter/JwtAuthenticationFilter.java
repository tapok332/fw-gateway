package kh.karazin.foodwise.gateway.filter;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.util.List;
import java.util.Set;

@Slf4j
@Component
public class JwtAuthenticationFilter implements GlobalFilter, Ordered {

    // Management endpoints intentionally NOT public: actuator is served on a
    // dedicated management port (see application.yml: management.server.port=8081),
    // which is not exposed by docker-compose. Any /actuator/* request that still
    // reaches the main 8080 port must be treated as a probe attempt and rejected
    // (Pack 1, task 1.4 — prevents /actuator/gateway/routes leaking the routing table).
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/auth", "/stores", "/home", "/categories", "/menu-items",
            "/promos", "/media", "/surprise-boxes",
            "/payments/webhook",
            "/swagger-ui", "/v3/api-docs", "/fallback"
    );

    private final SecretKey accessSecret;
    private final String internalServiceSecret;

    public JwtAuthenticationFilter(
            @Value("${jwt.secret.access}") String accessSecret,
            @Value("${internal.service.secret}") String internalServiceSecret) {
        this.accessSecret = Keys.hmacShaKeyFor(Decoders.BASE64.decode(accessSecret));
        this.internalServiceSecret = internalServiceSecret;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();

        // Always strip incoming X-User-Id and X-Internal-Token headers from client requests
        ServerHttpRequest.Builder requestBuilder = exchange.getRequest().mutate()
                .headers(h -> {
                    h.remove("X-User-Id");
                    h.remove("X-User-Roles");
                    h.remove("X-Internal-Token");
                });

        String authHeader = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        boolean publicPath = isPublicPath(path);
        boolean hasBearer = authHeader != null && authHeader.startsWith("Bearer ");

        if (publicPath && !hasBearer) {
            // Anonymous access to public path — forward without user identity.
            requestBuilder.header("X-Internal-Token", internalServiceSecret);
            return chain.filter(exchange.mutate().request(requestBuilder.build()).build());
        }

        if (!publicPath && !hasBearer) {
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }

        // hasBearer == true → parse and forward identity headers (works for both public and protected paths).
        String token = authHeader.substring(7);
        try {
            Claims claims = Jwts.parser()
                    .verifyWith(accessSecret)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            String userId = claims.getSubject();
            @SuppressWarnings("unchecked")
            List<String> roles = claims.get("roles", List.class);
            String rolesStr = roles != null ? String.join(",", roles) : "";

            ServerHttpRequest mutatedRequest = requestBuilder
                    .header("X-User-Id", userId)
                    .header("X-User-Roles", rolesStr)
                    .header("X-Internal-Token", internalServiceSecret)
                    .headers(h -> h.remove(HttpHeaders.AUTHORIZATION))
                    .build();

            return chain.filter(exchange.mutate().request(mutatedRequest).build());

        } catch (ExpiredJwtException e) {
            log.warn("JWT expired for path: {}", path);
            if (publicPath) {
                requestBuilder.header("X-Internal-Token", internalServiceSecret);
                return chain.filter(exchange.mutate().request(requestBuilder.build()).build());
            }
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        } catch (Exception e) {
            log.warn("JWT validation failed for path {}: {}", path, e.getMessage());
            if (publicPath) {
                requestBuilder.header("X-Internal-Token", internalServiceSecret);
                return chain.filter(exchange.mutate().request(requestBuilder.build()).build());
            }
            exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
            return exchange.getResponse().setComplete();
        }
    }

    private boolean isPublicPath(String path) {
        if (path.startsWith("/surprise-boxes") && path.contains("/reserve")) {
            return false;
        }
        return PUBLIC_PATHS.stream().anyMatch(p -> path.equals(p) || path.startsWith(p + "/"));
    }

    @Override
    public int getOrder() {
        return -100;
    }
}
