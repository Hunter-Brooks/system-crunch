package com.lwe.backend;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** Checks the M01 security policy in application.properties: loopback bind, health-only exposure, no password default. */
class ConfigurationPolicyTest {

    private static Properties loadApplicationProperties() throws Exception {
        Properties properties = new Properties();
        try (InputStream in = ConfigurationPolicyTest.class.getClassLoader()
                .getResourceAsStream("application.properties")) {
            assertThat(in).isNotNull();
            properties.load(in);
        }
        return properties;
    }

    @Test
    void serverBindsToLoopbackOnly() throws Exception {
        assertThat(loadApplicationProperties().getProperty("server.address")).isEqualTo("127.0.0.1");
    }

    @Test
    void onlyHealthEndpointIsExposedWithoutDetails() throws Exception {
        Properties properties = loadApplicationProperties();
        assertThat(properties.getProperty("management.endpoints.web.exposure.include")).isEqualTo("health");
        assertThat(properties.getProperty("management.endpoint.health.show-details")).isEqualTo("never");
    }

    @Test
    void databasePasswordHasNoDefault() throws Exception {
        assertThat(loadApplicationProperties().getProperty("spring.datasource.password"))
                .isEqualTo("${LWE_DB_PASSWORD}");
    }
}
