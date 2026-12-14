package com.hs.listing.nearby;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.PropertiesPropertySource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

class NearbyConfigurationTest {
    static Properties applicationProperties() {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.exists(root.resolve("hs-api-service/src/main/resources/application.properties"))) root = root.getParent();
        assertNotNull(root, "Core application.properties must exist");
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(root.resolve("hs-api-service/src/main/resources/application.properties"), StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (Exception error) { throw new IllegalStateException(error); }
        // Offline fixture: never load the developer's .env or system credentials.
        properties.setProperty("MAP_TOMTOM_API_KEY", "offline-test-only");
        properties.setProperty("NEARBY_SYNC_ENABLED", "false");
        properties.setProperty("NEARBY_REQUESTS_PER_DAY", "4000");
        properties.setProperty("NEARBY_REQUESTS_PER_MONTH", "40000");
        return properties;
    }

    static Properties properties() {
        Properties properties = applicationProperties();
        properties.setProperty("nearby.sync-enabled", "false");
        properties.setProperty("nearby.query-enabled", "false");
        properties.setProperty("nearby.tomtom.license-approved", "false");
        properties.setProperty("nearby.tomtom.license-policy-id", "offline-test-policy");
        return properties;
    }

    static NearbySettings configured() { return configured(properties()); }

    @Test void dailyAndMonthlyBudgetsComeFromEnvironmentWhilePollingAndMinuteLimitStayFixed() {
        Properties input = properties();
        input.setProperty("NEARBY_REQUESTS_PER_DAY", "1234");
        input.setProperty("NEARBY_REQUESTS_PER_MONTH", "23456");
        NearbySettings settings = configured(input);
        assertEquals(1234, settings.getRequestsPerDay());
        assertEquals(23456, settings.getRequestsPerMonth());
        assertEquals(40, settings.getRequestsPerMinute());
        assertEquals("5000", input.getProperty("nearby.poll-delay-ms"));
    }

    private static NearbySettings configured(Properties properties) {
        try (var context = new AnnotationConfigApplicationContext()) {
            var sources = context.getEnvironment().getPropertySources();
            sources.remove("systemProperties");
            sources.remove("systemEnvironment");
            sources.addFirst(new PropertiesPropertySource("explicit-test-configuration", properties));
            context.registerBean(PropertySourcesPlaceholderConfigurer.class);
            context.register(NearbySettings.class);
            context.refresh();
            return context.getBean(NearbySettings.class);
        }
    }

    @Test void everyNearbyPropertyIsRequiredEvenWhenSyncIsDisabled() {
        for (var field : NearbySettings.class.getDeclaredFields()) {
            Value annotation = field.getAnnotation(Value.class);
            if (annotation == null) continue;
            String key = annotation.value().substring(2, annotation.value().length() - 1);
            assertFalse(key.contains(":"), "No fallback in @Value: " + key);
            Properties missing = properties();
            missing.remove(key);
            assertThrows(BeanCreationException.class, () -> configured(missing), key);
        }
        Properties missingSecret = properties();
        missingSecret.remove("MAP_TOMTOM_API_KEY");
        assertThrows(BeanCreationException.class, () -> configured(missingSecret));
    }

    @Test void invalidBusinessConfigurationFailsDuringBeanCreation() {
        Properties invalid = properties();
        invalid.setProperty("nearby.default-radius-m", "0");
        assertThrows(BeanCreationException.class, () -> configured(invalid));
    }

    @Test void explicitPropertiesConfigureTheDisabledModuleWithoutCallingAProvider() {
        NearbySettings settings = configured();
        assertFalse(settings.readable());
        assertFalse(settings.runnable());
        assertEquals(Integer.parseInt(properties().getProperty("nearby.default-radius-m")), settings.radius(null));
    }

    // The scan worker is turned off on purpose (nearby.sync-enabled=false, TomTom budget); places already collected stay readable.
    @Test void shippedConfigurationKeepsQueriesButTheSyncWorkerIsOff() {
        NearbySettings settings = configured(applicationProperties());
        assertFalse(settings.runnable());
        assertTrue(settings.readable());
        assertEquals(2000,settings.radius(null));
        assertEquals(2000,settings.getScanRadiusM());
        assertEquals(5,settings.getPublicPageSize());
        assertEquals(100,settings.getResultLimit());
        assertEquals(0,settings.getRetentionHours());
        assertEquals("7372,7377,7321,7326,7332005,9361009,7315,7328,9942002,9362",String.join(",",settings.categoryIds()));
        assertEquals(7,new NearbyCatalog().requestedGroups(settings.categoryIds()).size());
    }
    @Test void categoryScopeChangesInvalidateJobsButOrderingDoesNot() {
        NearbySettings settings=configured();String version=settings.scanVersion();
        var ids=new java.util.ArrayList<>(settings.categoryIds());java.util.Collections.reverse(ids);
        settings.setCategorySet(String.join(",",ids));assertEquals(version,settings.scanVersion());
        settings.setCategorySet("7372");assertNotEquals(version,settings.scanVersion());
        for(String invalid:java.util.List.of("", "7372,7372", "7372,invalid", "99999999")){
            settings.setCategorySet(invalid);assertThrows(IllegalStateException.class,settings::validate);
        }
    }
    @Test void providerResultLimitCannotExceedOneHundred(){
        NearbySettings settings=configured();
        for(int value:java.util.List.of(0,101)){
            settings.setResultLimit(value);assertThrows(IllegalStateException.class,settings::validate);
        }
    }
    @Test void zeroRetentionKeepsSnapshotsAndNegativeRetentionFails(){
        Properties properties=properties();
        properties.setProperty("nearby.retention-hours","0");
        assertEquals(0,configured(properties).getRetentionHours());
        properties.setProperty("nearby.retention-hours","-1");
        assertThrows(BeanCreationException.class,()->configured(properties));
    }
}
