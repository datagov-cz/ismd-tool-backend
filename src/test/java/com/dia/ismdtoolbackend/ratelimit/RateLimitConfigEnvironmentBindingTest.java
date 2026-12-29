package com.dia.ismdtoolbackend.ratelimit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Every limiter setting, a new group included, can be set by environment variables alone. */
class RateLimitConfigEnvironmentBindingTest {

    private static RateLimitConfig bind(Map<String, Object> variables) {
        return bind(variables, Map.of());
    }

    private static RateLimitConfig bind(Map<String, Object> variables, Map<String, Object> applicationProperties) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addLast(new MapPropertySource("applicationProperties", applicationProperties));
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables));
        ConfigurationPropertySources.attach(environment);
        return Binder.get(environment).bind("rate-limit", RateLimitConfig.class).get();
    }

    @Test
    void aNewGroupAndTheGeneralSettingsBindFromEnvironmentVariables() {
        RateLimitConfig config = bind(Map.of(
                "RATELIMIT_MODE", "LOG",
                "RATELIMIT_MAXTRACKEDCALLERS", "500",
                "RATELIMIT_TRUSTEDPROXIES", "10.0.0.0/8,198.51.100.20",
                "RATELIMIT_GROUPS_CODELIST_PATHS", "/api/codelist/**,/api/user/me",
                "RATELIMIT_GROUPS_CODELIST_LIMIT", "15",
                "RATELIMIT_GROUPS_CODELIST_PERIOD", "30s"));

        assertThat(config.getMode()).isEqualTo(RateLimitConfig.Mode.LOG);
        assertThat(config.getMaxTrackedCallers()).isEqualTo(500);
        assertThat(config.getTrustedProxies()).containsExactly("10.0.0.0/8", "198.51.100.20");
        RateLimitConfig.Group group = config.getGroups().get("codelist");
        assertThat(group.getPaths()).containsExactly("/api/codelist/**", "/api/user/me");
        assertThat(group.getLimit()).isEqualTo(15);
        assertThat(group.getPeriod()).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void anExistingGroupsPathsAndPeriodCanBeReplaced() {
        RateLimitConfig config = bind(Map.of(
                "RATELIMIT_GROUPS_ESBIRKA_PATHS", "/api/eli/law/content",
                "RATELIMIT_GROUPS_ESBIRKA_LIMIT", "10",
                "RATELIMIT_GROUPS_ESBIRKA_PERIOD", "5m"));

        RateLimitConfig.Group group = config.getGroups().get("esbirka");
        assertThat(group.getPaths()).isEqualTo(List.of("/api/eli/law/content"));
        assertThat(group.getLimit()).isEqualTo(10);
        assertThat(group.getPeriod()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void aGroupFromEnvironmentVariablesIsAddedToThoseInTheApplicationProperties() {
        RateLimitConfig config = bind(
                Map.of("RATELIMIT_GROUPS_CODELIST_PATHS", "/api/codelist/**",
                        "RATELIMIT_GROUPS_CODELIST_LIMIT", "15"),
                Map.of("rate-limit.groups.search.paths", "/api/search/**",
                        "rate-limit.groups.search.limit", "120"));

        assertThat(config.getGroups()).containsOnlyKeys("search", "codelist");
        assertThat(config.getGroups().get("search").getLimit()).isEqualTo(120);
    }
}
