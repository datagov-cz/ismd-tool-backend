package com.dia.ismdtoolbackend.config.security;

import com.dia.ismdtoolbackend.enums.ErrorCode;
import com.dia.ismdtoolbackend.ratelimit.ClientIpResolver;
import com.dia.ismdtoolbackend.ratelimit.RateLimitConfig;
import com.dia.ismdtoolbackend.ratelimit.RateLimitFilter;
import com.dia.ismdtoolbackend.ratelimit.RateLimiter;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.util.StringUtils;

@Slf4j
@Configuration
@Profile("!junit")
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    /**
     * Served by the optional-auth chain: anonymous allowed, a token is validated when sent. The handler decides
     * what an anonymous caller may see: NKD only, never ISMD-local data.
     */
    public static final String[] OPTIONAL_AUTH_PATHS = {"/api/search/**", "/api/ontology/concepts"};

    /**
     * Served by the public chain without authentication. Everything else needs a valid token. Every ISMD
     * vocabulary is a draft or a working copy, so ISMD-local reads are never public: the published version lives
     * in NKD.
     */
    public static final String[] PUBLIC_PATHS = {
            "/actuator/health",
            "/actuator/health/*",
            "/actuator/info",
            "/api/nkd/ontology/list",
            "/api/nkd/ontology/detail",
            "/api/nkd/ontology/all",
            "/api/nkd/ontology/download",
            "/api/nkd/concept/detail",
            "/api/nkod/dataset/all",
            "/api/nkod/dataset/detail",
            "/api/nkod/concept/datasets",
            "/api/rpp/agenda/search",
            "/api/rpp/ais/search",
            "/api/eli/law/search/grouped",
            "/api/eli/law/versions",
            "/api/eli/law/content",
            "/api/eli/resolve",
            "/api/codelist/**",
            "/v3/api-docs/**",
            "/swagger-ui/**",
            "/swagger-ui.html",
    };

    private final JwtAuthenticationConverter jwtAuthenticationConverter;
    private final org.springframework.web.cors.CorsConfigurationSource corsConfigurationSource;
    private final RateLimitConfig rateLimitConfig;
    private final RateLimiter rateLimiter;
    private final ClientIpResolver clientIpResolver;

    @Value("${spring.security.oauth2.client.registration.keycloak.client-id}")
    private String clientId;

    @Value("${spring.security.oauth2.client.registration.keycloak.client-secret}")
    private String clientSecret;

    @Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri}")
    private String issuerUri;

    /**
     * Validates Keycloak configuration at application startup.
     * Fails fast if required configuration is missing.
     */
    @PostConstruct
    public void validateKeycloakConfiguration() {
        log.info("Validating Keycloak OAuth2 configuration...");

        if (!StringUtils.hasText(clientId)) {
            throw new IllegalStateException(
                    "Keycloak client ID is not configured. " +
                            "Set KEYCLOAK_CLIENT_ID environment variable or application property.");
        }

        if (!StringUtils.hasText(clientSecret)) {
            throw new IllegalStateException(
                    "Keycloak client secret is not configured. " +
                            "Set KEYCLOAK_CLIENT_SECRET environment variable or application property.");
        }

        if (!StringUtils.hasText(issuerUri)) {
            throw new IllegalStateException(
                    "Keycloak issuer URI is not configured. " +
                            "Set KEYCLOAK_ISSUER_URI environment variable or application property.");
        }

        log.info("Keycloak configuration validated successfully.");
    }

    /**
     * The rate limiter, added to every chain: which requests it limits is configuration alone
     * ({@code rate-limit.groups}). One instance per chain; not a bean, so it is not also registered as a
     * servlet filter.
     */
    private RateLimitFilter rateLimitFilter() {
        return new RateLimitFilter(rateLimitConfig, rateLimiter, clientIpResolver);
    }

    /**
     * Optional-auth security filter chain for {@link #OPTIONAL_AUTH_PATHS} (search and vocabulary concepts by IRI).
     * Allows anonymous access but processes JWT if present (to populate SecurityUser).
     * <p>
     * Order(0) ensures this chain is evaluated before all others.
     * Anonymous requests pass through without 401; authenticated requests get SecurityUser populated.
     *
     * @param http HttpSecurity configuration
     * @return configured SecurityFilterChain for search endpoints
     */
    @Bean
    @Order(0)
    public SecurityFilterChain searchSecurityFilterChain(HttpSecurity http) {
        log.info("Configuring search security filter chain (Order 0)...");

        http
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                .securityMatcher(OPTIONAL_AUTH_PATHS)
                .authorizeHttpRequests(auth -> auth
                        .anyRequest().permitAll()
                )
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )
                // Process JWT if present — populates SecurityUser for authenticated users
                // Anonymous requests (no Authorization header) pass through without error
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter))
                        .authenticationEntryPoint((request, response, authException) -> {
                            // If an Authorization header was provided but the token is invalid,
                            // return 401 instead of silently degrading to anonymous
                            String authHeader = request.getHeader("Authorization");
                            if (authHeader != null && authHeader.startsWith("Bearer ")) {
                                log.warn("Invalid JWT token on optional-auth endpoint: {}", authException.getMessage());
                                response.setStatus(401);
                                response.setContentType("application/json;charset=UTF-8");
                                response.getWriter().write(
                                        "{\"success\":false,\"message\":\"" + ErrorCode.UNAUTHORIZED.getDefaultMessage()
                                                + "\",\"errorCode\":\"" + ErrorCode.UNAUTHORIZED + "\"}");
                            }
                            // No token — allow anonymous access to proceed
                        })
                )
                .addFilterAfter(rateLimitFilter(), AuthorizationFilter.class);

        log.info("Search security filter chain configured successfully");
        return http.build();
    }

    /**
     * Public security filter chain for unauthenticated endpoints.
     * Handles public download endpoint and actuator health/info endpoints.
     * <p>
     * Order(1) ensures this chain is evaluated after the search chain.
     * Requests matching these patterns bypass OAuth2 JWT validation entirely.
     *
     * @param http HttpSecurity configuration
     * @return configured SecurityFilterChain for public endpoints
     */
    @Bean
    @Order(1)
    public SecurityFilterChain publicSecurityFilterChain(HttpSecurity http) {
        log.info("Configuring public security filter chain (Order 1)...");

        http
                // CORS configuration
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                // Only apply this chain to public endpoints
                .securityMatcher(PUBLIC_PATHS)
                // Allow all requests to these endpoints
                .authorizeHttpRequests(auth -> auth
                        .anyRequest().permitAll()
                )
                // Disable CSRF for stateless API
                .csrf(AbstractHttpConfigurer::disable)
                // Stateless session management
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )
                .addFilterAfter(rateLimitFilter(), AuthorizationFilter.class);

        log.info("Public security filter chain configured successfully");
        return http.build();
    }

    /**
     * Authenticated security filter chain for protected endpoints.
     * Handles all endpoints requiring OAuth2/JWT authentication.
     * <p>
     * Order(2) ensures this chain is evaluated after the public chain.
     * All requests not matched by the public chain will be processed here.
     *
     * @param http HttpSecurity configuration
     * @return configured SecurityFilterChain for authenticated endpoints
     */
    @Bean
    @Order(2)
    public SecurityFilterChain authenticatedSecurityFilterChain(HttpSecurity http) {
        log.info("Configuring authenticated security filter chain (Order 2)...");

        http
                // CORS configuration
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                // Authorization rules for authenticated endpoints
                .authorizeHttpRequests(auth -> auth
                        // Explicitly configured authenticated endpoints
                        .requestMatchers(HttpMethod.GET, "/api/user/me").authenticated()
                        // ISMD-local reads: drafts and working copies, never public.
                        .requestMatchers(HttpMethod.GET, "/api/ontology/list").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/ontology/*/detail").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/ontology/*/download").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/ontology/*/validation-report").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/ontology/concepts/resolve").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/concept/*/detail").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/ontology/upload").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/ontology/create").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/ontology/check-iri").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/ontology/create-with-concepts").authenticated()
                        .requestMatchers(HttpMethod.PATCH, "/api/ontology/*/edit").authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/api/ontology/*/delete").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/ontology/*/validate").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/ontology/*/rename-impact").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/ontology/*/renamed-references").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/concept/*/create").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/concept/*/create/bulk").authenticated()
                        .requestMatchers(HttpMethod.PATCH, "/api/concept/*/edit").authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/api/concept/*/delete").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/concept/*/localcopy/*/update").authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/api/concept/*/localcopy/*").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/concept/*/sync").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/concept/*/rename-impact").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/comment/post").authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/api/comment/*/delete").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/diagram/all").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/diagram/*/list").authenticated()
                        // Concept-addressed rather than diagram-addressed. Nested under /usage/ so it
                        // cannot be ambiguous with the {ontologySlug}/{diagramId} routes even if some
                        // ontology were slugged "usage" — nothing else lives at this depth.
                        .requestMatchers(HttpMethod.GET, "/api/diagram/usage/concept/*").authenticated()
                        .requestMatchers(HttpMethod.POST, "/api/diagram/*/create").authenticated()
                        .requestMatchers(HttpMethod.GET, "/api/diagram/*/*/detail").authenticated()
                        .requestMatchers(HttpMethod.PUT,   "/api/diagram/*/*/layout").authenticated()
                        .requestMatchers(HttpMethod.PATCH, "/api/diagram/*/*/rename").authenticated()
                        .requestMatchers(HttpMethod.POST,  "/api/diagram/*/*/materialize").authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/api/diagram/*/*").authenticated()
                        .requestMatchers("/api/ai/**").authenticated()
                        // Admin-only PG↔TDB2 reconciler. Role check is enforced by
                        // @PreAuthorize("hasRole('ADMIN')") on the controller; this matcher
                        // only lets the request reach it (otherwise denyAll() 403s first).
                        .requestMatchers("/api/admin/reconciler/**").authenticated()
                        // Admin-only PG↔TDB2 outbox observability/recovery. Same pattern: the role
                        // is enforced by @PreAuthorize on the controller; this only lets the request
                        // reach it (otherwise denyAll() 403s first).
                        .requestMatchers("/api/admin/outbox/**").authenticated()
                        // Admin-only on-demand publication of the open data. Same pattern.
                        .requestMatchers("/api/admin/publikace/**").authenticated()
                        // Admin-only delete audit trail. Same pattern as the outbox.
                        .requestMatchers(HttpMethod.GET, "/api/admin/audit/deletes").authenticated()
                        .anyRequest().denyAll()
                )
                // CSRF disabled: auth is stateless Bearer-JWT only (no cookie/session
                // credential exists), so cross-site request forgery is not possible.
                .csrf(AbstractHttpConfigurer::disable)
                // Stateless session management — identity comes solely from the validated
                // Bearer JWT. The interactive OIDC login flow lives in the frontend
                // (NextAuth + Keycloak, brokered via CAAIS); this backend is a pure
                // resource server and never initiates a browser login.
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )
                // OAuth2 Resource Server for JWT validation
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter))
                )
                // After authorization: an unauthenticated request is refused before it costs a token.
                .addFilterAfter(rateLimitFilter(), AuthorizationFilter.class);

        log.info("Authenticated security filter chain configured successfully");
        return http.build();
    }
}
