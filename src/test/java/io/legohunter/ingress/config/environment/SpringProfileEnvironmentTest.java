package io.legohunter.ingress.config.environment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.FileSystemResource;

import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Each environment's Spring profile must connect to its own database and import the credential
 * files mounted from its own ExternalSecret (HOMELAB-26 B9). A pod runs
 * {@code SPRING_PROFILES_ACTIVE=<env>,kubernetes} (see {@link KubernetesOverlayProfileTest}), so the
 * effective configuration is {@code application.yml}, then {@code application-<env>.yml}, then
 * {@code application-kubernetes.yml}, later files winning. The {@code kubernetes} profile is shared
 * by every environment and must not choose a database.
 *
 * <p>Files are read from {@code src/main/resources} because the test classpath has its own
 * {@code application.yml}.
 */
class SpringProfileEnvironmentTest {

    private static final String RESOURCES = "src/main/resources/";

    private static final List<String> CREDENTIAL_IMPORTS = List.of(
            "file:${import-path}/database-configuration.yml",
            "file:${import-path}/kafka-configuration.yml",
            "file:${import-path}/s3-configuration.yml",
            // HOMELAB-134: the Lightroom token secret and admin key. Optional, so an environment without it still starts.
            "optional:file:${import-path}/photo-upload-configuration.yml",
            "file:${import-path}/flickr-api-keys.yml",
            "file:${import-path}/flickr-configuration.yml",
            "file:${import-path}/bitly-configuration.yml",
            "file:${import-path}/bricklink-client-api-keys.yml",
            // Optional everywhere: the gateway's caller token, where the environment has a gateway (HOMELAB-92).
            "optional:file:${import-path}/bricklink-web-gateway-caller.yml",
            "file:${import-path}/shipstation-configuration.yml");

    /** Lower environments: the same files, but ShipStation is optional because it is PROD-only (HOMELAB-57/59). */
    private static final List<String> NON_PROD_CREDENTIAL_IMPORTS = List.of(
            "file:${import-path}/database-configuration.yml",
            "file:${import-path}/kafka-configuration.yml",
            "file:${import-path}/s3-configuration.yml",
            // HOMELAB-134: the Lightroom token secret and admin key. Optional, so an environment without it still starts.
            "optional:file:${import-path}/photo-upload-configuration.yml",
            "file:${import-path}/flickr-api-keys.yml",
            "file:${import-path}/flickr-configuration.yml",
            "file:${import-path}/bitly-configuration.yml",
            "file:${import-path}/bricklink-client-api-keys.yml",
            // Optional everywhere: the gateway's caller token, where the environment has a gateway (HOMELAB-92).
            "optional:file:${import-path}/bricklink-web-gateway-caller.yml",
            "optional:file:${import-path}/shipstation-configuration.yml");

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod"})
    void podRunsItsDatabaseSessionsInUtc(String env) {
        // The MySQL server's own zone is Eastern; without this, CURRENT_TIMESTAMP defaults and
        // TIMESTAMP columns disagree with the UTC values the application writes (HOMELAB-36).
        assertThat(podConfiguration(env).getProperty("spring.datasource.hikari.connection-init-sql"))
                .isEqualTo("SET time_zone = '+00:00'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod"})
    void podConnectsToItsOwnEnvironmentDatabase(String env) {
        assertThat(podConfiguration(env).getProperty("spring.datasource.database-key-name")).isEqualTo("rasppi5-01-lego-" + env);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod"})
    void onlyTheEnvironmentThatRunsTheCrawlerHasTheCrawlerConnection(String env) {
        // The crawler signs in with its own MySQL account (HOMELAB-126). A pod with this key set fails to start
        // unless database-configuration.yml holds it, so it must be set exactly where the crawler is enabled.
        // YAML booleans are Boolean values, which Properties.getProperty does not return.
        boolean crawls = Boolean.TRUE.equals(podConfiguration(env).get("lego.bricklink.pricing.crawl.enabled"));
        String crawlerKey = podConfiguration(env).getProperty("lego.marketplace-pricing.crawler.database-key-name");
        if (crawls) {
            assertThat(crawlerKey).isEqualTo("rasppi5-01-marketplace-pricing-crawler");
        } else {
            assertThat(crawlerKey).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod"})
    void podImportsItsMountedCredentialFiles(String env) {
        Properties effective = podConfiguration(env);

        assertThat(effective.getProperty("import-path")).isEqualTo("/etc/.credentials");
        assertThat(imports(effective)).containsExactlyElementsOf("prod".equals(env) ? CREDENTIAL_IMPORTS : NON_PROD_CREDENTIAL_IMPORTS);
    }

    @Test
    void theLotImageSyncWritesInSandboxDryRunsInDevAndIsOffInProd() {
        // HOMELAB-92 / HOMELAB-94: SANDBOX and DEV have a BrickLink web gateway; PROD has none yet.
        // The token is never in committed configuration.
        Properties sandbox = podConfiguration("sandbox");
        assertThat(String.valueOf(sandbox.get("lego.bricklink.lot-image-sync.mode"))).isEqualTo("APPLY");
        Properties dev = podConfiguration("dev");
        assertThat(String.valueOf(dev.get("lego.bricklink.lot-image-sync.mode"))).isEqualTo("DRY_RUN");
        for (Properties lower : List.of(sandbox, dev)) {
            assertThat(String.valueOf(lower.get("lego.bricklink.lot-image-sync.enabled"))).isEqualTo("true");
            assertThat(String.valueOf(lower.get("lego.bricklink.lot-image-sync.scheduled.enabled"))).isEqualTo("true");
            assertThat(String.valueOf(lower.get("lego.bricklink.web-gateway.base-url")))
                    .isEqualTo("http://bricklink-web-gateway:8080");
        }
        assertThat(String.valueOf(podConfiguration("prod").get("lego.bricklink.lot-image-sync.enabled"))).isEqualTo("false");
        for (String env : List.of("sandbox", "dev", "prod")) {
            assertThat(String.valueOf(podConfiguration(env).get("lego.bricklink.web-gateway.caller-token")))
                    .as(env).isEqualTo("${bricklink.web-gateway.caller-token:}");
        }
    }

    @Test
    void theExtendedDescriptionSyncWritesInSandboxDryRunsInDevAndIsOffInProd() {
        // HOMELAB-82: it writes through the web gateway, which PROD does not have yet (HOMELAB-114). Only APPLY adds
        // the "See Extended Description" sentence to the lot Description.
        assertThat(String.valueOf(podConfiguration("sandbox").get("lego.bricklink.extended-description-sync.mode"))).isEqualTo("APPLY");
        assertThat(String.valueOf(podConfiguration("dev").get("lego.bricklink.extended-description-sync.mode"))).isEqualTo("DRY_RUN");
        for (String env : List.of("sandbox", "dev")) {
            Properties lower = podConfiguration(env);
            assertThat(String.valueOf(lower.get("lego.bricklink.extended-description-sync.enabled"))).as(env).isEqualTo("true");
            assertThat(String.valueOf(lower.get("lego.bricklink.extended-description-sync.scheduled.enabled"))).as(env).isEqualTo("true");
        }
        assertThat(String.valueOf(podConfiguration("prod").get("lego.bricklink.extended-description-sync.enabled"))).isEqualTo("false");
        assertThat(String.valueOf(podConfiguration("sandbox").get("lego.bricklink.inventory-reconciliation.queue-description-updates")))
                .isEqualTo("true");
        assertThat(String.valueOf(podConfiguration("prod").get("lego.bricklink.inventory-reconciliation.queue-description-updates")))
                .isEqualTo("false");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev"})
    void lowerEnvironmentsNeverCallShipStation(String env) {
        // ShipStation is PROD-only (HOMELAB-57/59): the fulfillment sync (its only caller) is off, and
        // no ShipStation credentials are configured, so the ShipStation client is never created.
        Properties effective = podConfiguration(env);

        assertThat(String.valueOf(effective.get("lego.fulfillment.sync.scheduled.enabled"))).isEqualTo("false");
        assertThat(effective.stringPropertyNames()).noneMatch(name -> name.startsWith("shipstation.rest.api-"));
        assertThat(String.valueOf(effective.get("spring.autoconfigure.exclude")))
                .isEqualTo("com.shipstation.api.rest.autoconfigure.ShipStationRestAutoConfiguration");
    }

    @Test
    void prodKeepsTheShipStationStarterWithItsOrderJobsOffUntilTheCutover() {
        // HOMELAB-199: until the PROD cutover the legacy system processes the real orders. The order sync and
        // the fulfillment sync are turned on together at the cutover.
        Properties effective = podConfiguration("prod");

        assertThat(String.valueOf(effective.get("lego.bricklink.orders.sync.scheduled.enabled"))).isEqualTo("false");
        assertThat(String.valueOf(effective.get("lego.bricklink.orders.sync.scheduled.apply"))).isEqualTo("false");
        assertThat(String.valueOf(effective.get("lego.fulfillment.sync.scheduled.enabled"))).isEqualTo("false");
        assertThat(String.valueOf(effective.get("lego.fulfillment.sync.scheduled.apply"))).isEqualTo("false");
        // PROD keeps the starter, which refuses to start without ShipStation credentials.
        assertThat(effective.get("spring.autoconfigure.exclude")).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod", "local"})
    void noProfileSetsTheRetiredPricingJobKeys(String env) {
        // HOMELAB-66 removed the decision, apply-readiness and apply jobs; their keys would now be silently ignored.
        Properties effective = podConfiguration(env);

        assertThat(effective.stringPropertyNames())
                .noneMatch(key -> key.startsWith("lego.bricklink.pricing.decision.")
                        || key.startsWith("lego.bricklink.pricing.apply-readiness.")
                        || key.startsWith("lego.bricklink.pricing.apply."));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev"})
    void lowerEnvironmentsRunRepriceOnASchedule(String env) {
        Properties effective = podConfiguration(env);

        assertThat(String.valueOf(effective.get("lego.pricing.reprice.enabled"))).isEqualTo("true");
        assertThat(String.valueOf(effective.get("lego.pricing.reprice.scheduled.enabled"))).isEqualTo("true");
        // SANDBOX applies; DEV stays in DRY_RUN until it has listings and its decisions are reviewed.
        assertThat(effective.getProperty("lego.pricing.reprice.mode")).isEqualTo(env.equals("sandbox") ? "APPLY" : "DRY_RUN");
    }

    @Test
    void sandboxRepriceWritesOnlyToItsOwnStockroom() {
        // APPLY sends real BrickLink writes, so the non-prod stockroom guard must be on and pointing at C.
        Properties effective = podConfiguration("sandbox");

        assertThat(effective.getProperty("lego.bricklink.marketplace-sync.mode")).isEqualTo("APPLY");
        assertThat(String.valueOf(effective.get("lego.bricklink.marketplace-sync.non-prod-require-stock-room"))).isEqualTo("true");
        assertThat(effective.getProperty("lego.bricklink.marketplace-sync.non-prod-stock-room-id")).isEqualTo("C");
        assertThat(String.valueOf(effective.get("lego.environment.production"))).isNotEqualTo("true");
    }

    @Test
    void devGuardsRepriceLikeSandbox() {
        // The defaults in application.yml are far looser (confidence 0, one comparable, no move limits).
        Properties sandbox = podConfiguration("sandbox");
        Properties dev = podConfiguration("dev");

        for (String key : List.of(
                "lego.pricing.reprice.guard.minimum-confidence",
                "lego.pricing.reprice.guard.minimum-comparable-count",
                "lego.pricing.reprice.guard.minimum-delta.enabled",
                "lego.pricing.reprice.guard.minimum-delta.percent",
                "lego.pricing.reprice.guard.maximum-absolute-delta",
                "lego.pricing.reprice.guard.maximum-percent-delta",
                "lego.pricing.reprice.guard.blocked-reason-codes[1]",
                "lego.pricing.reprice.algorithm.maximum-absolute-change-per-run",
                "lego.pricing.reprice.require-current-snapshot")) {
            assertThat(String.valueOf(dev.get(key))).as(key).isEqualTo(String.valueOf(sandbox.get(key)));
        }
    }

    @Test
    void prodDoesNotRunRepriceYet() {
        // Off until lego_prod exists (HOMELAB-56).
        assertThat(String.valueOf(podConfiguration("prod").get("lego.pricing.reprice.enabled"))).isNotEqualTo("true");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod"})
    void podUsesItsOwnEnvironmentS3StoreAndFinalPhotoBucket(String env) {
        Properties effective = podConfiguration(env);

        assertThat(effective.getProperty("lego.s3.url")).isEqualTo(switch (env) {
            // silo-dev serves SANDBOX and DEV (HOMELAB-54).
            case "sandbox", "dev" -> "http://silo-dev.silo-dev.svc.cluster.local:9000";
            case "prod" -> "http://silo-prod.silo-prod.svc.cluster.local:9000";
            default -> throw new IllegalArgumentException(env);
        });
        assertThat(effective.getProperty("lego.s3.buckets.final-photo")).isEqualTo("lego-photos-" + env);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod"})
    void podConsumesAndRoutesS3EventsOnItsOwnEnvironmentTopics(String env) {
        Properties effective = podConfiguration(env);

        assertThat(effective.getProperty("kafka.topic-configuration.s3-events.topics")).isEqualTo(env + "-s3-events");
        assertThat(effective.getProperty("kafka.topic-configuration.s3-events.consumer.group-id")).isEqualTo(env + "-s3-events-group");
        assertThat(effective.getProperty("kafka.topic-configuration.s3-event-routing.topics").split(",\\s*"))
                .isNotEmpty()
                .allSatisfy(topic -> assertThat(topic).startsWith(env + "-"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod"})
    void podUsesItsOwnEnvironmentKafkaCluster(String env) {
        // SANDBOX and DEV share redpanda-dev; PROD has its own cluster (HOMELAB-47). Without its own
        // setting, a profile would fall back to application.yml, which points at redpanda-dev.
        String cluster = env.equals("prod") ? "redpanda-prod" : "redpanda-dev";
        assertThat(podConfiguration(env).getProperty("kafka.bootstrap-servers").split(","))
                .containsExactly(IntStream.range(0, 3)
                        .mapToObj(i -> "%s-%d.%s.%s.svc.cluster.local:9092".formatted(cluster, i, cluster, cluster))
                        .toArray(String[]::new));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod"})
    void everyTopicAndConsumerGroupBelongsToThePodsEnvironment(String env) {
        Properties effective = podConfiguration(env);
        List<String> keys = effective.stringPropertyNames().stream()
                .filter(key -> key.startsWith("kafka.topic-configuration."))
                .toList();
        List<String> topics = keys.stream()
                .filter(key -> key.endsWith(".topic") || key.endsWith(".topics"))
                .flatMap(key -> Arrays.stream(effective.getProperty(key).split(",\\s*")))
                .toList();
        List<String> groups = keys.stream()
                .filter(key -> key.endsWith(".group-id"))
                .map(effective::getProperty)
                .toList();

        assertThat(topics).hasSizeGreaterThan(15).allSatisfy(topic -> assertThat(topic).startsWith(env + "-"));
        assertThat(groups).hasSizeGreaterThan(10).allSatisfy(group -> assertThat(group).startsWith(env + "-").endsWith("-group"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sandbox", "dev", "prod"})
    void theWoodenToysCatalogLoadUsesItsTwoTopicsAndTakesOneEntryAtATime(String env) {
        Properties effective = podConfiguration(env);
        String upload = "kafka.topic-configuration.upload-lego-wooden-toys-catalog.";
        String entry = "kafka.topic-configuration.lego-wooden-toys-catalog-entry.";

        // The names HOMELAB-178 created in Redpanda. The consumer group ACLs are for <topic>-group.
        assertThat(effective.getProperty(upload + "topic")).isEqualTo(env + "-upload-lego-wooden-toys-catalog");
        assertThat(effective.getProperty(upload + "consumer.group-id"))
                .isEqualTo(env + "-upload-lego-wooden-toys-catalog-group");
        assertThat(effective.getProperty(entry + "topic")).isEqualTo(env + "-lego-wooden-toys-catalog-entry");
        assertThat(effective.getProperty(entry + "consumer.group-id"))
                .isEqualTo(env + "-lego-wooden-toys-catalog-entry-group");
        assertThat(effective.getProperty("kafka.topic-configuration.s3-event-routing.topics").split(",\\s*"))
                .contains(env + "-upload-lego-wooden-toys-catalog");
        // The entry topic has a producer (the capture file listener) and a consumer that stores pictures.
        assertThat(String.valueOf(effective.get(entry + "producer.retries"))).isEqualTo("3");
        assertThat(String.valueOf(effective.get(entry + "consumer.properties.max-poll-records"))).isEqualTo("1");
        assertThat(String.valueOf(effective.get(entry + "consumer.properties.max-poll-interval-ms"))).isEqualTo("1800000");
        assertThat(effective.getProperty(entry + "consumer.properties.spring-json-value-default-type"))
                .isEqualTo("io.legohunter.ingress.source.lego.woodentoys.load.WoodenToysCatalogEntryMessage");
    }

    @Test
    void prodNeverNamesALowerEnvironmentResource() {
        Properties prod = podConfiguration("prod");
        assertThat(prod.stringPropertyNames().stream()
                .filter(name -> name.startsWith("kafka.") || name.startsWith("lego.s3.")
                        || name.startsWith("spring.datasource.") || name.startsWith("spring.config.import"))
                .map(name -> name + "=" + prod.getProperty(name)))
                .noneMatch(entry -> entry.matches("(?i).*(sandbox|redpanda-dev|minio|-dev\\b|\\bdev-).*"));
    }

    @Test
    void noProfileUsesTheRetiredObjectStoreNames() {
        for (String file : new String[]{"application.yml", "application-sandbox.yml", "application-dev.yml",
                "application-prod.yml", "application-kubernetes.yml", "application-local.yml"}) {
            Properties properties = load(file);
            assertThat(properties.stringPropertyNames())
                    .as(file)
                    .noneMatch(name -> name.startsWith("lego.minio.")
                            || name.startsWith("lego.object-storage.")
                            || name.contains(".minio-s3.")
                            || name.contains(".upload-minio-s3."));
        }
    }

    @Test
    void sandboxRunsTheInventoryReconciliationAndTheLotAuditOnASchedule() {
        Properties sandbox = podConfiguration("sandbox");

        assertThat(String.valueOf(sandbox.get("lego.bricklink.inventory-reconciliation.enabled"))).isEqualTo("true");
        assertThat(String.valueOf(sandbox.get("lego.bricklink.inventory-reconciliation.scheduled.enabled"))).isEqualTo("true");
        assertThat(String.valueOf(sandbox.get("lego.bricklink.lot-audit.enabled"))).isEqualTo("true");
        assertThat(String.valueOf(sandbox.get("lego.bricklink.lot-audit.scheduled.enabled"))).isEqualTo("true");
    }

    @Test
    void theInventoryChecksAreOffUnlessAProfileTurnsThemOn() {
        Properties shared = load("application.yml");

        assertThat(String.valueOf(shared.get("lego.bricklink.inventory-reconciliation.enabled"))).isEqualTo("false");
        assertThat(String.valueOf(shared.get("lego.bricklink.lot-audit.enabled"))).isEqualTo("false");
    }

    @Test
    void theWoodenToysCaptureRunsWeeklyInSandboxEveryTwoWeeksInDevNotInProdAndEveryProfileNamesItsUploadsBucket() {
        Properties shared = load("application.yml");
        assertThat(String.valueOf(shared.get("lego.catalog-capture.lego-wooden-toys.enabled"))).isEqualTo("false");
        assertThat(String.valueOf(shared.get("lego.catalog-capture.lego-wooden-toys.scheduled.enabled"))).isEqualTo("false");

        Properties sandbox = load("application-sandbox.yml");
        assertThat(String.valueOf(sandbox.get("lego.catalog-capture.lego-wooden-toys.enabled"))).isEqualTo("true");
        assertThat(String.valueOf(sandbox.get("lego.catalog-capture.lego-wooden-toys.scheduled.enabled"))).isEqualTo("true");
        assertThat(sandbox.get("lego.catalog-capture.lego-wooden-toys.scheduled.cron")).isEqualTo("0 15 4 * * SUN");

        Properties dev = load("application-dev.yml");
        assertThat(String.valueOf(dev.get("lego.catalog-capture.lego-wooden-toys.enabled"))).isEqualTo("true");
        assertThat(String.valueOf(dev.get("lego.catalog-capture.lego-wooden-toys.scheduled.enabled"))).isEqualTo("true");
        assertThat(dev.get("lego.catalog-capture.lego-wooden-toys.scheduled.cron")).isEqualTo("0 15 4 1,15 * *");

        for (String env : new String[]{"sandbox", "dev", "prod"}) {
            Properties profile = load("application-" + env + ".yml");
            assertThat(profile.get("lego.s3.buckets.uploads")).as(env).isEqualTo("lego-uploads-" + env);
            if (env.equals("prod")) {
                assertThat(profile).as(env).doesNotContainKey("lego.catalog-capture.lego-wooden-toys.enabled");
                assertThat(profile).as(env)
                        .doesNotContainKey("lego.catalog-capture.lego-wooden-toys.scheduled.enabled");
            }
        }
    }

    @Test
    void sharedProfilesDoNotChooseADatabase() {
        for (String shared : new String[]{"application.yml", "application-kubernetes.yml"}) {
            assertThat(load(shared)).as(shared)
                    .doesNotContainKey("spring.datasource.database-key-name")
                    .doesNotContainKey("lego.s3.url");
        }
    }

    private static List<String> imports(Properties properties) {
        return IntStream.range(0, CREDENTIAL_IMPORTS.size() + 1)
                .mapToObj(i -> properties.getProperty("spring.config.import[%d]".formatted(i)))
                .takeWhile(value -> value != null)
                .toList();
    }

    private static Properties podConfiguration(String env) {
        Properties effective = new Properties();
        for (String file : new String[]{"application.yml", "application-%s.yml".formatted(env), "application-kubernetes.yml"}) {
            effective.putAll(load(file));
        }
        return effective;
    }

    private static Properties load(String file) {
        YamlPropertiesFactoryBean factory = new YamlPropertiesFactoryBean();
        factory.setResources(new FileSystemResource(RESOURCES + file));
        factory.afterPropertiesSet();
        return factory.getObject();
    }
}
