package io.legohunter.ingress.scheduling.config;

import io.legohunter.egress.fulfillment.FulfillmentSyncProperties;
import io.legohunter.ingress.orders.BricklinkOrderSyncProperties;
import io.legohunter.lego.data.environment.LegoEnvironmentProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.util.Arrays;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

class BricklinkOrderAndFulfillmentSchedulingProfileTest {
    private static final String ORDER_SCHEDULE = "lego.bricklink.orders.sync.scheduled.";
    private static final String FULFILLMENT_SCHEDULE = "lego.fulfillment.sync.scheduled.";
    private static final String ENVIRONMENT_PRODUCTION = "lego.environment.production";

    @Test
    void unboundPropertiesUseSafeHourlyDefaults() {
        BricklinkOrderSyncProperties orderProperties = new BricklinkOrderSyncProperties();
        FulfillmentSyncProperties fulfillmentProperties = new FulfillmentSyncProperties();

        assertThat(orderProperties.getScheduled().getFixedDelayMs()).isEqualTo(3_600_000L);
        assertThat(orderProperties.getScheduled().isEnabled()).isFalse();
        assertThat(fulfillmentProperties.getSync().getScheduled().getFixedDelayMs()).isEqualTo(3_600_000L);
        assertThat(fulfillmentProperties.getSync().getScheduled().isEnabled()).isFalse();
    }

    @Test
    void baseConfigurationIsProductionSafe() {
        EffectiveSchedule schedule = effectiveSchedule();

        assertThat(schedule.orderFixedDelayMs()).isEqualTo(3_600_000L);
        assertThat(schedule.fulfillmentFixedDelayMs()).isEqualTo(3_600_000L);
        assertThat(schedule.orderEnabled()).isFalse();
        assertThat(schedule.fulfillmentEnabled()).isFalse();
        assertThat(schedule.production()).isFalse();
    }

    @Test
    void unboundEnvironmentDefaultsToNonProduction() {
        assertThat(new LegoEnvironmentProperties().isProduction()).isFalse();
    }

    @Test
    void defaultLocalProfilesResolveToOneMinuteForBothJobs() {
        Properties base = load("application.yml");
        String[] defaultProfiles = Arrays.stream(required(base, "spring.profiles.default").split(","))
                .map(String::trim)
                .toArray(String[]::new);

        assertThat(defaultProfiles).containsExactly("sandbox", "local");
        assertCadence(effectiveSchedule(defaultProfiles), 60_000L);
        assertNonProductionOrderWrites(effectiveSchedule(defaultProfiles));
    }

    @Test
    void sandboxAndDevProfilesResolveToFiveMinutesForBothJobs() {
        // ShipStation is PROD-only (HOMELAB-57/59): the fulfillment job is off outside PROD, but its
        // cadence stays configured.
        assertCadence(effectiveSchedule("sandbox", "kubernetes"), 300_000L, false);
        assertCadence(effectiveSchedule("dev", "kubernetes"), 300_000L, false);
    }

    @Test
    void productionProfileKeepsBothJobsOffUntilTheCutoverWithAnHourlyCadence() {
        // HOMELAB-199: until the PROD cutover the legacy system processes the real orders, so neither job
        // runs in PROD. The hourly cadence stays configured for the day they are turned on.
        EffectiveSchedule production = effectiveSchedule("prod", "kubernetes");

        assertThat(production.orderFixedDelayMs()).isEqualTo(3_600_000L);
        assertThat(production.fulfillmentFixedDelayMs()).isEqualTo(3_600_000L);
        assertThat(production.orderEnabled()).isFalse();
        assertThat(production.orderApply()).isFalse();
        assertThat(production.fulfillmentEnabled()).isFalse();
        assertThat(production.fulfillmentApply()).isFalse();
    }

    @Test
    void onlyProductionProfileMayWriteToRealOrders() {
        assertNonProductionOrderWrites(effectiveSchedule("sandbox", "local"));
        assertNonProductionOrderWrites(effectiveSchedule("sandbox", "kubernetes"));
        assertNonProductionOrderWrites(effectiveSchedule("dev", "kubernetes"));

        // PROD is the production runtime, but its fulfillment job stays off until the cutover (HOMELAB-199).
        EffectiveSchedule production = effectiveSchedule("prod", "kubernetes");
        assertThat(production.production()).isTrue();
        assertThat(production.fulfillmentApply()).isFalse();
    }

    private void assertCadence(EffectiveSchedule schedule, long expectedDelayMs) {
        assertCadence(schedule, expectedDelayMs, true);
    }

    private void assertCadence(EffectiveSchedule schedule, long expectedDelayMs, boolean fulfillmentEnabled) {
        assertThat(schedule.orderFixedDelayMs()).isEqualTo(expectedDelayMs);
        assertThat(schedule.fulfillmentFixedDelayMs()).isEqualTo(expectedDelayMs);
        assertThat(schedule.orderEnabled()).isTrue();
        assertThat(schedule.orderApply()).isTrue();
        assertThat(schedule.fulfillmentEnabled()).isEqualTo(fulfillmentEnabled);
    }

    private void assertNonProductionOrderWrites(EffectiveSchedule schedule) {
        // Order sync may stage real orders into the environment's own database (read-only towards
        // BrickLink), but fulfillment must never write to ShipStation or BrickLink orders.
        assertThat(schedule.production()).isFalse();
        assertThat(schedule.fulfillmentApply()).isFalse();
    }

    private EffectiveSchedule effectiveSchedule(String... profiles) {
        Properties effective = new Properties();
        overlay(effective, load("application.yml"));
        for (String profile : profiles) {
            overlay(effective, load("application-%s.yml".formatted(profile)));
        }
        return new EffectiveSchedule(
                Long.parseLong(required(effective, ORDER_SCHEDULE + "fixed-delay-ms")),
                Long.parseLong(required(effective, FULFILLMENT_SCHEDULE + "fixed-delay-ms")),
                Boolean.parseBoolean(required(effective, ORDER_SCHEDULE + "enabled")),
                Boolean.parseBoolean(required(effective, ORDER_SCHEDULE + "apply")),
                Boolean.parseBoolean(required(effective, FULFILLMENT_SCHEDULE + "enabled")),
                Boolean.parseBoolean(required(effective, FULFILLMENT_SCHEDULE + "apply")),
                Boolean.parseBoolean(required(effective, ENVIRONMENT_PRODUCTION))
        );
    }

    private void overlay(Properties target, Properties source) {
        source.forEach((key, value) -> target.put(key, value));
    }

    private Properties load(String filename) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new FileSystemResource("src/main/resources/" + filename));
        yaml.afterPropertiesSet();
        return yaml.getObject();
    }

    private String required(Properties properties, String key) {
        Object rawValue = properties.get(key);
        if (rawValue == null) {
            throw new IllegalStateException("Missing required scheduling property: " + key);
        }
        String value = rawValue.toString();
        if (value.isBlank()) {
            throw new IllegalStateException("Missing required scheduling property: " + key);
        }
        return value;
    }

    private record EffectiveSchedule(
            long orderFixedDelayMs,
            long fulfillmentFixedDelayMs,
            boolean orderEnabled,
            boolean orderApply,
            boolean fulfillmentEnabled,
            boolean fulfillmentApply,
            boolean production
    ) {
    }
}
