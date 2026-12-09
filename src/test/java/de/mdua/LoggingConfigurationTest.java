package de.mdua;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class LoggingConfigurationTest {
    @Test
    void usesOneBindingAndSuppressesRepositoryMessagesByDefault() throws IOException {
        var resources = LoggingConfigurationTest.class.getClassLoader()
                .getResources("org/slf4j/impl/StaticLoggerBinder.class");
        assertEquals(1, Collections.list(resources).size());
        assertTrue(LoggerFactory.getLogger("de.mdua.ui.MainController").isWarnEnabled());
        assertFalse(LoggerFactory.getLogger("org.eclipse.aether.internal.impl.DefaultArtifactResolver").isErrorEnabled());
    }
}
