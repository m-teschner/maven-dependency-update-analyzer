package de.mdua.maven;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/** Provides the app-owned observer to the isolated Maven process and validates its recorded inputs. */
record OfflineTreeTrace(Path extension, Path report) {
    static final int MAX_REPORT_BYTES = 2 * 1024 * 1024;
    private static final String COMPONENT = """
            <component>
              <role>org.apache.maven.eventspy.EventSpy</role>
              <role-hint>mdua-offline-repository-inputs</role-hint>
              <implementation>de.mdua.maven.OfflineTreeRepositorySpy</implementation>
            </component>
            """;
    private static final String ALIAS_COMPONENT = """
            <component>
              <role>org.eclipse.aether.spi.localrepo.LocalRepositoryManagerFactory</role>
              <role-hint>mdua-offline-aliases</role-hint>
              <implementation>de.mdua.maven.OfflineRepositoryAliases$Factory</implementation>
              <requirements>
                <requirement>
                  <role>org.eclipse.aether.spi.localrepo.LocalRepositoryManagerFactory</role>
                  <role-hint>enhanced</role-hint>
                  <field-name>enhanced</field-name>
                </requirement>
              </requirements>
            </component>
            """;

    static boolean supportsAliases(Path mavenHome) {
        return Files.isRegularFile(mavenHome.resolve("lib/maven-resolver-impl-1.9.27.jar"));
    }

    static List<Class<?>> extensionClasses(boolean aliases) {
        return aliases ? List.of(OfflineTreeRepositorySpy.class, OfflineRepositoryAliases.class,
                OfflineRepositoryAliases.Factory.class) : List.of(OfflineTreeRepositorySpy.class);
    }

    static Optional<OfflineTreeTrace> prepare(Path temporary, Iterable<Path> projects, boolean aliases) {
        Path extension = temporary.resolve("inputs.jar");
        Path report = temporary.resolve("inputs.properties");
        try {
            var directories = new TreeSet<String>();
            for (Path project : projects) {
                String path = project.getParent().toString();
                if (path.contains("\n") || path.contains("\r")) {
                    return Optional.empty();
                }
                directories.add(path);
            }
            Files.write(temporary.resolve("modules.txt"), directories);
            try (var jar = new JarOutputStream(Files.newOutputStream(extension))) {
                for (Class<?> type : extensionClasses(aliases)) {
                    jar.putNextEntry(new JarEntry(classEntry(type)));
                    try (var source = bytecode(type)) {
                        source.transferTo(jar);
                    }
                    jar.closeEntry();
                }
                jar.putNextEntry(new JarEntry("META-INF/plexus/components.xml"));
                String components = "<component-set><components>" + COMPONENT
                        + (aliases ? ALIAS_COMPONENT : "") + "</components></component-set>";
                jar.write(components.getBytes(StandardCharsets.UTF_8));
            }
            return Optional.of(new OfflineTreeTrace(extension, report));
        } catch (IOException exception) {
            return Optional.empty();
        }
    }

    static InputStream bytecode(Class<?> type) throws IOException {
        var source = type.getResourceAsStream("/" + classEntry(type));
        if (source == null) {
            throw new IOException("Repository observer unavailable");
        }
        return source;
    }

    private static String classEntry(Class<?> type) {
        return type.getName().replace('.', '/') + ".class";
    }

    void configure(List<String> arguments) {
        arguments.add(1, "-Dmaven.ext.class.path=" + extension);
        arguments.add(1, "-D" + OfflineTreeRepositorySpy.PROPERTY + "=" + report);
    }

    boolean started() {
        return Files.isRegularFile(report.resolveSibling("inputs.started"));
    }

    Optional<String> read(BooleanSupplier cancelled) {
        try (var stream = Files.newInputStream(report)) {
            byte[] data = stream.readNBytes(MAX_REPORT_BYTES + 1);
            if (data.length > MAX_REPORT_BYTES) {
                return Optional.empty();
            }
            String trace = new String(data, StandardCharsets.UTF_8);
            return matches(trace, cancelled) ? Optional.of(trace) : Optional.empty();
        } catch (IOException exception) {
            return Optional.empty();
        }
    }

    static boolean matches(String trace, BooleanSupplier cancelled) {
        if (!trace.startsWith("#" + OfflineTreeRepositorySpy.FORMAT + "\n")
                && !trace.startsWith("#" + OfflineTreeRepositorySpy.FORMAT + "\r\n")) {
            return false;
        }
        var files = new Properties();
        long start = System.nanoTime();
        try {
            files.load(new StringReader(trace));
            if (files.isEmpty() || files.size() > OfflineTreeRepositorySpy.MAX_INPUTS) {
                return false;
            }
            for (String key : files.stringPropertyNames()) {
                if (cancelled.getAsBoolean() || System.nanoTime() - start > 5_000_000_000L || key.length() < 2
                        || (key.charAt(0) != 'e' && key.charAt(0) != 'f')) {
                    return false;
                }
                var path = Path.of(key.substring(1));
                if (!path.isAbsolute() || !path.equals(path.normalize()) || !files.getProperty(key)
                        .equals(OfflineTreeRepositorySpy.fingerprint(path, key.charAt(0) == 'e'))) {
                    return false;
                }
            }
            return !cancelled.getAsBoolean();
        } catch (IOException | IllegalArgumentException | SecurityException exception) {
            return false;
        }
    }
}
