package com.zodiakk.apigateway.security.filter;

import com.zodiakk.apigateway.client.auth.AuthServiceClient;
import com.zodiakk.apigateway.client.auth.dto.response.TokenValidationResponseDto;
import com.zodiakk.apigateway.common.constants.ApiPaths;
import com.zodiakk.apigateway.common.constants.Headers;
import com.zodiakk.apigateway.common.constants.SecurityConstants;
import com.zodiakk.apigateway.common.constants.SecurityPaths;
import com.zodiakk.apigateway.common.exception.AuthServiceUnavailableException;
import com.zodiakk.apigateway.common.exception.ErrorMessages;
import com.zodiakk.apigateway.common.handler.ErrorResponseWriter;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.UriUtils;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class JwtAuthenticationFilter implements GlobalFilter, Ordered {

    private final AuthServiceClient authServiceClient;

    private final ErrorResponseWriter errorResponseWriter;

    private final String internalApiKey;

    private final boolean openApiAnonymous;

    private final ConcurrentHashMap<String, RateLimiter> publicAuthLimiters = new ConcurrentHashMap<>();

    private final RateLimiterConfig publicAuthLimitConfig = RateLimiterConfig.custom()
            .limitForPeriod(10)
            .limitRefreshPeriod(Duration.ofMinutes(1))
            .timeoutDuration(Duration.ZERO)
            .build();

    public JwtAuthenticationFilter(
            AuthServiceClient authServiceClient,
            ErrorResponseWriter errorResponseWriter,
            @Value("${internal.api-key}") String internalApiKey,
            @Value("${app.openapi.anonymous:false}") boolean openApiAnonymous
    ) {
        this.authServiceClient = authServiceClient;
        this.errorResponseWriter = errorResponseWriter;
        this.internalApiKey = internalApiKey;
        this.openApiAnonymous = openApiAnonymous;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest sanitizedRequest = sanitize(exchange.getRequest());
        ServerWebExchange sanitizedExchange = exchange.mutate().request(sanitizedRequest).build();

        if (containsDotSegment(sanitizedRequest)) {
            return errorResponseWriter.write(
                    exchange,
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PATH",
                    ErrorMessages.INVALID_PATH
            );
        }

        if (isPublicAuthPost(sanitizedRequest) && !tryAcquirePublicAuth(sanitizedRequest)) {
            return errorResponseWriter.write(
                    exchange,
                    HttpStatus.TOO_MANY_REQUESTS,
                    "TOO_MANY_REQUESTS",
                    ErrorMessages.TOO_MANY_REQUESTS
            );
        }

        if (isPublicPath(sanitizedRequest)) {
            return chain.filter(sanitizedExchange);
        }

        String authHeader = sanitizedRequest.getHeaders().getFirst(Headers.AUTHORIZATION);

        if (authHeader == null) {
            return unauthorized(exchange, ErrorMessages.AUTHORIZATION_HEADER_MISSING);
        }

        if (!authHeader.startsWith(SecurityConstants.BEARER_PREFIX)) {
            return unauthorized(exchange, ErrorMessages.AUTHORIZATION_HEADER_INVALID);
        }

        String token = authHeader.substring(SecurityConstants.BEARER_PREFIX.length()).trim();

        if (token.isEmpty()) {
            return unauthorized(exchange, ErrorMessages.AUTHORIZATION_HEADER_INVALID);
        }

        return authServiceClient.validateToken(token)
                .defaultIfEmpty(TokenValidationResponseDto.builder().valid(false).build())
                .flatMap(validation -> {
                    if (!isValid(validation)) {
                        return errorResponseWriter.write(
                                exchange,
                                HttpStatus.UNAUTHORIZED,
                                "INVALID_TOKEN",
                                ErrorMessages.INVALID_TOKEN
                        );
                    }

                    ServerHttpRequest forwarded = staysUnderApiPrefix(sanitizedRequest)
                            ? addUserHeaders(sanitizedRequest, validation)
                            : sanitizedRequest;
                    return chain.filter(exchange.mutate().request(forwarded).build());
                })
                .onErrorResume(AuthServiceUnavailableException.class, ex ->
                        errorResponseWriter.write(
                                exchange,
                                HttpStatus.SERVICE_UNAVAILABLE,
                                "AUTH_SERVICE_UNAVAILABLE",
                                ErrorMessages.AUTH_SERVICE_UNAVAILABLE
                        )
                );
    }

    private boolean isValid(TokenValidationResponseDto validation) {
        return validation != null
                && Boolean.TRUE.equals(validation.getValid())
                && validation.getUserId() != null
                && validation.getRole() != null
                && validation.getEmail() != null;
    }

    private ServerHttpRequest sanitize(ServerHttpRequest request) {
        return request.mutate()
                .headers(headers -> {
                    headers.remove(Headers.USER_ID);
                    headers.remove(Headers.USER_ROLE);
                    headers.remove(Headers.USER_EMAIL);
                    headers.remove(Headers.INTERNAL_KEY);
                })
                .build();
    }

    private boolean containsDotSegment(ServerHttpRequest request) {
        return containsDotSegment(request.getURI().getRawPath())
                || containsDotSegment(request.getURI().getPath());
    }

    private boolean containsDotSegment(String path) {
        if (path == null || path.isBlank()) {
            return true;
        }

        String decoded = decodePath(path);
        if (decoded == null) {
            return true;
        }

        for (String segment : decoded.split("/")) {
            if (".".equals(segment) || "..".equals(segment) || segment.indexOf('\\') >= 0) {
                return true;
            }
        }
        return false;
    }

    private String decodePath(String path) {
        String current = path;
        for (int i = 0; i < 3; i++) {
            String decoded;
            try {
                decoded = UriUtils.decode(current, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                return null;
            }
            if (decoded.equals(current)) {
                return current;
            }
            current = decoded;
        }
        return current;
    }

    private boolean staysUnderApiPrefix(ServerHttpRequest request) {
        String normalized = normalizePath(request.getURI().getPath());
        return normalized.startsWith("/api/") || normalized.equals("/api");
    }

    private String normalizePath(String path) {
        String decoded = decodePath(path);
        if (decoded == null) {
            return "";
        }
        List<String> segments = new ArrayList<>();
        for (String segment : decoded.split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
                continue;
            }
            segments.add(segment);
        }
        if (segments.isEmpty()) {
            return "/";
        }
        return "/" + String.join("/", segments);
    }

    private ServerHttpRequest addUserHeaders(ServerHttpRequest request, TokenValidationResponseDto validation) {
        return request.mutate()
                .header(Headers.USER_ID, validation.getUserId().toString())
                .header(Headers.USER_ROLE, toAuthority(validation.getRole()))
                .header(Headers.USER_EMAIL, validation.getEmail())
                .header(Headers.INTERNAL_KEY, internalApiKey)
                .build();
    }

    private String toAuthority(String role) {
        return role.startsWith(SecurityConstants.ROLE_PREFIX)
                ? role
                : SecurityConstants.ROLE_PREFIX + role;
    }

    private boolean isPublicAuthPost(ServerHttpRequest request) {
        if (request.getMethod() != HttpMethod.POST) {
            return false;
        }
        String path = request.getURI().getPath();
        return path.equals(ApiPaths.LOGIN)
                || path.equals(ApiPaths.REFRESH)
                || path.equals(ApiPaths.CHANGE_INITIAL_PASSWORD);
    }

    private boolean tryAcquirePublicAuth(ServerHttpRequest request) {
        String client = clientKey(request);
        RateLimiter limiter = publicAuthLimiters.computeIfAbsent(
                client,
                key -> RateLimiter.of("auth-public-" + key, publicAuthLimitConfig)
        );
        return limiter.acquirePermission();
    }

    private String clientKey(ServerHttpRequest request) {
        String forwarded = request.getHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma < 0 ? forwarded : forwarded.substring(0, comma)).trim();
        }
        InetSocketAddress remote = request.getRemoteAddress();
        if (remote != null && remote.getAddress() != null) {
            return remote.getAddress().getHostAddress();
        }
        return "unknown";
    }

    private boolean isPublicPath(ServerHttpRequest request) {
        if (request.getMethod() == HttpMethod.OPTIONS) {
            return true;
        }

        String path = request.getURI().getPath();

        if (request.getMethod() == HttpMethod.POST
                && (path.equals(ApiPaths.LOGIN)
                || path.equals(ApiPaths.REFRESH)
                || path.equals(ApiPaths.CHANGE_INITIAL_PASSWORD))) {
            return true;
        }

        if (path.equals(SecurityPaths.ACTUATOR_HEALTH)
                || path.startsWith(SecurityPaths.ACTUATOR_HEALTH + "/")
                || path.equals(SecurityPaths.ACTUATOR_INFO)
                || path.equals(SecurityPaths.ERROR)) {
            return true;
        }

        return openApiAnonymous && isOpenApiPath(path);
    }

    private boolean isOpenApiPath(String path) {
        return path.equals(SecurityPaths.SWAGGER_HTML)
                || path.startsWith(SecurityPaths.SWAGGER_UI)
                || path.startsWith(SecurityPaths.API_DOCS)
                || path.startsWith(SecurityPaths.GATEWAY_API_DOCS)
                || path.startsWith(SecurityPaths.AUTH_DOCS)
                || path.startsWith(SecurityPaths.EMPLOYEE_DOCS)
                || path.startsWith(SecurityPaths.PROJECT_DOCS)
                || path.startsWith(SecurityPaths.TIMETRACK_DOCS)
                || path.startsWith(SecurityPaths.ANALYTIC_DOCS)
                || path.startsWith(SecurityPaths.CAREER_DOCS);
    }

    private Mono<Void> unauthorized(ServerWebExchange exchange, String message) {
        return errorResponseWriter.write(
                exchange,
                HttpStatus.UNAUTHORIZED,
                "UNAUTHORIZED",
                message
        );
    }

    @Override
    public int getOrder() {
        return -100;
    }
}
