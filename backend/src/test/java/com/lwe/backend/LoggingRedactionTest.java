package com.lwe.backend;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class LoggingRedactionTest {

    @Test
    void secretValuesAreRedactedFromConsoleOutput() throws Exception {
        PrintStream originalOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        LoggerContext context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            JoranConfigurator configurator = new JoranConfigurator();
            configurator.setContext(context);
            try (InputStream config = getClass().getClassLoader().getResourceAsStream("logback-spring.xml")) {
                assertThat(config).isNotNull();
                configurator.doConfigure(config);
            }
            context.getLogger("com.lwe.backend.test")
                    .info("login password=hunter2 token: abc123 api_key=xyz123 plain=visible");
        } finally {
            System.setOut(originalOut);
            context.stop();
        }

        String output = captured.toString(StandardCharsets.UTF_8);
        assertThat(output)
                .contains("password=[REDACTED]", "token: [REDACTED]", "api_key=[REDACTED]", "plain=visible")
                .doesNotContain("hunter2", "abc123", "xyz123");
    }
}
