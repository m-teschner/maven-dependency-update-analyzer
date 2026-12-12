package de.mdua.maven;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.apache.maven.model.ActivationFile;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.model.path.DefaultPathTranslator;
import org.apache.maven.model.path.ProfileActivationFilePathInterpolator;
import org.apache.maven.model.profile.DefaultProfileActivationContext;
import org.apache.maven.project.MavenProject;
import org.apache.maven.properties.internal.EnvironmentUtils;
import org.apache.maven.settings.io.xpp3.SettingsXpp3Reader;
import org.codehaus.plexus.interpolation.InterpolationException;
import org.codehaus.plexus.util.xml.pull.XmlPullParserException;
import org.eclipse.aether.repository.RemoteRepository;

/** Fingerprints the offline resolution inputs, including descriptors absent from the final dependency tree. */
final class OfflineTreeInputs {
    private static final int MAX_PATHS = 150_000;
    private static final long MAX_INPUT_BYTES = 256L * 1024 * 1024;
    private static final long MAX_MODEL_BYTES = 4L * 1024 * 1024;
    private static final long VALIDATION_NANOS = Duration.ofSeconds(5).toNanos();
    private static final Path TREE_PLUGIN = Path.of("org/apache/maven/plugins/maven-dependency-plugin");
    private static final String VARIABLE_OUTPUT_PATH = "${mdua.untracked.tree.output}";
    private final MessageDigest digest = sha256();
    private final long startedAt = System.nanoTime();
    private final Properties system = new Properties();
    private final Properties user = new Properties();
    private final BooleanSupplier cancelled;
    private final List<Path> moduleDirectories;
    private final Set<Path> projectPoms = new HashSet<>();
    private long bytes;
    private int paths;

    private OfflineTreeInputs(MavenInvocation invocation, Set<Path> modules, BooleanSupplier cancelled) {
        this.cancelled = cancelled;
        moduleDirectories = modules.stream().map(Path::getParent).distinct().sorted().toList();
        EnvironmentUtils.addEnvVars(system);
        system.putAll(System.getProperties());
        system.setProperty("maven.multiModuleProjectDirectory", invocation.baseDirectory().toString());
        user.putAll(invocation.properties());
    }

    static Optional<String> capture(Map<Path, MavenProject> projects, Path pom, MavenInvocation invocation, Path repository,
            Path mavenHome, Path java, Optional<Path> userSettings, Optional<Path> globalSettings, String goal,
            BooleanSupplier cancelled) {
        var inputs = new OfflineTreeInputs(invocation, projects.keySet(), cancelled);
        try {
            inputs.record(goal);
            inputs.record(invocation.baseDirectory().toString());
            inputs.list(invocation.activeProfiles().stream());
            inputs.list(invocation.inactiveProfiles().stream());
            inputs.system.setProperty("user.dir", pom.getParent().toString());
            inputs.system.setProperty("maven.home", mavenHome.toString());
            inputs.system.setProperty("classworlds.conf", mavenHome.resolve("bin/m2.conf").toString());
            inputs.user.setProperty("maven.repo.local", repository.toString());
            inputs.user.setProperty("maven.multiModuleProjectDirectory", invocation.baseDirectory().toString());
            inputs.user.setProperty("outputFile", VARIABLE_OUTPUT_PATH);
            inputs.properties(inputs.system);
            inputs.properties(inputs.user);
            inputs.requireStandardOfflineResolution();
            inputs.file(invocation.baseDirectory().resolve(".mvn/maven.config"), true);
            inputs.file(java, true);
            inputs.file(mavenHome.resolve("bin/m2.conf"), true);
            inputs.directory(mavenHome.resolve("boot"), true);
            inputs.directory(mavenHome.resolve("lib"), true);

            var home = Path.of(System.getProperty("user.home"), ".m2");
            inputs.settings(globalSettings.orElse(mavenHome.resolve("conf/settings.xml")));
            inputs.settings(userSettings.filter(Files::isRegularFile).orElse(home.resolve("settings.xml")));
            inputs.file(home.resolve("settings-security.xml"), true);
            var fileRepositories = new HashSet<Path>();
            for (var entry : projects.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
                var project = entry.getValue();
                inputs.record(MavenProjectModels.coordinates(project));
                inputs.list(project.getActiveProfiles().stream().map(org.apache.maven.model.Profile::getId));
                inputs.projectPom(entry.getKey());
                for (var parent = project.getParent(); parent != null; parent = parent.getParent()) {
                    if (parent.getFile() != null) {
                        inputs.projectPom(parent.getFile().toPath());
                    }
                }
                for (var dependency : project.getDependencies()) {
                    if ("system".equals(dependency.getScope())) {
                        inputs.file(Path.of(dependency.getSystemPath()), false);
                    }
                }
                inputs.repositories(project.getRemoteProjectRepositories(), fileRepositories);
                inputs.repositories(project.getRemotePluginRepositories(), fileRepositories);
            }
            inputs.directory(repository, false);
            for (var remote : fileRepositories.stream().sorted().toList()) {
                inputs.directory(remote, false);
            }
            inputs.checkTime();
            return Optional.of(HexFormat.of().formatHex(inputs.digest.digest()));
        } catch (IOException | IllegalArgumentException | SecurityException | InterpolationException
                | XmlPullParserException exception) {
            return Optional.empty();
        }
    }

    private void requireStandardOfflineResolution() throws IOException {
        for (String key : Set.of("aether.offline.protocols", "aether.offline.hosts", "maven.ext.class.path")) {
            if (!user.getProperty(key, system.getProperty(key, "")).isBlank()) {
                throw new IOException("Nonstandard offline resolution");
            }
        }
    }

    private void repositories(List<RemoteRepository> repositories, Set<Path> fileRepositories) throws IOException {
        if (repositories == null) {
            throw new IOException("Unverifiable repository configuration");
        }
        record(Integer.toString(repositories.size()));
        for (var remote : repositories) {
            record(remote.getId());
            record(remote.getUrl());
            record(remote.getContentType());
            record(Boolean.toString(remote.isBlocked()));
            for (boolean snapshots : new boolean[]{false, true}) {
                var policy = remote.getPolicy(snapshots);
                record(Boolean.toString(policy.isEnabled()));
                record(policy.getUpdatePolicy());
                record(policy.getChecksumPolicy());
            }
            if ("file".equalsIgnoreCase(remote.getProtocol())) {
                fileRepositories.add(Path.of(URI.create(remote.getUrl())));
            }
        }
    }

    private void projectPom(Path path) throws IOException, XmlPullParserException, InterpolationException {
        path = path.toAbsolutePath().normalize();
        if (!projectPoms.add(path)) {
            return;
        }
        if (projectPoms.size() > 1_024) {
            throw new IOException("Too many project model inputs");
        }
        byte[] content = file(path, true);
        if (content == null) {
            return;
        }
        record(path.toRealPath().toString());
        var model = new MavenXpp3Reader().read(new ByteArrayInputStream(content), false);
        activations(model, path.getParent());
        if (model.getParent() != null) {
            String relative = model.getParent().getRelativePath();
            if (relative != null && !relative.isBlank()) {
                var candidate = path.getParent().resolve(relative).normalize();
                projectPom(Files.isDirectory(candidate) ? candidate.resolve("pom.xml") : candidate);
            }
        }
    }

    private void settings(Path path) throws IOException, XmlPullParserException, InterpolationException {
        byte[] content = file(path, true);
        if (content != null) {
            var settings = new SettingsXpp3Reader().read(new ByteArrayInputStream(content), false);
            for (var profile : settings.getProfiles()) {
                if (profile.getActivation() != null && profile.getActivation().getFile() != null) {
                    var source = profile.getActivation().getFile();
                    var file = new ActivationFile();
                    file.setExists(source.getExists());
                    file.setMissing(source.getMissing());
                    activation(file, null, null, new Properties());
                    for (var basedir : moduleDirectories) {
                        activation(file, basedir, null, new Properties());
                    }
                }
            }
        }
    }

    private void activations(Model model, Path modelDirectory) throws IOException, InterpolationException {
        for (var profile : model.getProfiles()) {
            if (profile.getActivation() == null || profile.getActivation().getFile() == null) {
                continue;
            }
            var file = profile.getActivation().getFile();
            // External models can be built without a basedir, or as parents in a reactor model context.
            activation(file, null, model.getPackaging(), model.getProperties());
            activation(file, modelDirectory, model.getPackaging(), model.getProperties());
            for (var basedir : moduleDirectories) {
                activation(file, basedir, model.getPackaging(), model.getProperties());
            }
        }
    }

    private void activation(ActivationFile file, Path basedir, String packaging, Properties projectProperties)
            throws IOException, InterpolationException {
        if (file == null) {
            return;
        }
        String expression = file.getExists();
        if (expression == null || expression.isEmpty()) {
            expression = file.getMissing();
        }
        if (expression == null || expression.isEmpty()) {
            return;
        }
        var properties = new Properties();
        properties.putAll(user);
        if (packaging != null) {
            properties.putIfAbsent("packaging", packaging);
        }
        var context = new DefaultProfileActivationContext().setSystemProperties(system)
                .setUserProperties(properties).setProjectProperties(projectProperties)
                .setProjectDirectory(basedir == null ? null : basedir.toFile());
        var interpolator = new ProfileActivationFilePathInterpolator().setPathTranslator(new DefaultPathTranslator());
        String value = interpolator.interpolate(expression, context);
        if (value == null) {
            return;
        }
        if (value.contains(VARIABLE_OUTPUT_PATH)) {
            throw new IOException("Unverifiable file activation");
        }
        if (!Path.of(value).isAbsolute()) {
            return; // Maven's FileProfileActivator only tests absolute paths.
        }
        if (value.contains("${")) {
            throw new IOException("Unverifiable file activation");
        }
        var path = Path.of(value);
        record(path.toString());
        boolean exists = Files.exists(path);
        record(Boolean.toString(exists));
        if (!exists && !Files.notExists(path)) {
            throw new IOException("Unverifiable activation file");
        }
    }

    private void directory(Path path, boolean toolchain)
            throws IOException, XmlPullParserException, InterpolationException {
        record(path.toString());
        if (Files.notExists(path)) {
            record("absent");
            return;
        }
        Path root = path.toRealPath();
        record(root.toString());
        var files = new ArrayList<RepositoryFile>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                checkPath();
                if (root.relativize(directory).startsWith(".locks")) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (attrs.isOther()) {
                    throw new IOException("Unverifiable repository directory");
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                checkPath();
                if (!attrs.isRegularFile() || attrs.isOther()) {
                    throw new IOException("Unverifiable repository file");
                }
                files.add(new RepositoryFile(file, attrs));
                return FileVisitResult.CONTINUE;
            }
        });
        files.sort(Comparator.comparing(RepositoryFile::path));
        for (var entry : files) {
            checkTime();
            Path member = entry.path();
            String name = member.getFileName().toString().toLowerCase(Locale.ROOT);
            boolean pom = !toolchain && isPom(member);
            boolean plugin = root.relativize(member).startsWith(TREE_PLUGIN);
            byte[] content = file(member, entry.attributes(), toolchain || plugin || pom || name.endsWith(".xml")
                    || name.endsWith(".repositories") || name.endsWith(".properties") || name.endsWith(".lastUpdated"));
            if (pom) {
                repositoryPom(member, root, content);
            }
        }
    }

    private void repositoryPom(Path path, Path root, byte[] content)
            throws IOException, XmlPullParserException, InterpolationException {
        var model = new MavenXpp3Reader().read(new ByteArrayInputStream(content), false);
        activations(model, path.getParent());
        if (model.getParent() == null) {
            return;
        }
        String relative = model.getParent().getRelativePath();
        if (relative == null || relative.isBlank()) {
            return;
        }
        Path candidate = path.getParent().resolve(relative).normalize();
        if (!candidate.startsWith(root)) {
            throw new IOException("Unverifiable external parent");
        }
        // A relative parent may be a file with any name, or a directory containing pom.xml.
        if (!isPom(candidate) && Files.isRegularFile(candidate)) {
            projectPom(candidate);
        }
    }

    private static boolean isPom(Path path) {
        String name = path.getFileName() == null ? "" : path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".pom") || name.equals("pom.xml");
    }

    private record RepositoryFile(Path path, BasicFileAttributes attributes) {}

    private byte[] file(Path path, boolean content) throws IOException {
        checkPath();
        if (Files.notExists(path)) {
            record(path.toString());
            record("absent");
            return null;
        }
        return file(path, Files.readAttributes(path, BasicFileAttributes.class), content);
    }

    private byte[] file(Path path, BasicFileAttributes attrs, boolean content) throws IOException {
        record(path.toString());
        if (!attrs.isRegularFile()) {
            throw new IOException("Input is not a regular file");
        }
        if (!content) {
            record("artifact");
            record(Long.toString(attrs.size()));
            record(attrs.lastModifiedTime().toString());
            return null;
        }
        long limit = Math.min(MAX_INPUT_BYTES - bytes, path.getFileName().toString().endsWith(".jar")
                ? MAX_INPUT_BYTES : MAX_MODEL_BYTES);
        if (attrs.size() > limit) {
            throw new IOException("Input content exceeds cache limit");
        }
        try (var stream = Files.newInputStream(path)) {
            byte[] data = stream.readNBytes((int) Math.min(limit + 1, attrs.size() + 1));
            if (data.length != attrs.size()) {
                throw new IOException("Input changed while being read");
            }
            bytes += data.length;
            record("content");
            update(data);
            return data;
        }
    }

    private void checkPath() throws IOException {
        checkTime();
        if (++paths > MAX_PATHS) {
            throw new IOException("Offline cache input count exceeded");
        }
    }

    private void checkTime() throws IOException {
        if (cancelled.getAsBoolean() || System.nanoTime() - startedAt >= VALIDATION_NANOS) {
            throw new IOException("Offline cache validation stopped");
        }
    }

    private void list(Stream<String> values) {
        var ordered = values.toList();
        record(Integer.toString(ordered.size()));
        ordered.forEach(this::record);
    }

    private void properties(Properties properties) {
        list(properties.stringPropertyNames().stream().sorted()
                .flatMap(key -> Stream.of(key, properties.getProperty(key))));
    }

    private void record(String value) {
        update(value.getBytes(StandardCharsets.UTF_8));
    }

    private void update(byte[] value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value.length).array());
        digest.update(value);
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
