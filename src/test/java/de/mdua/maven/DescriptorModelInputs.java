package de.mdua.maven;

import de.mdua.maven.MavenDescriptorCache.PomInput;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.eclipse.aether.AbstractRepositoryListener;
import org.eclipse.aether.RepositoryCache;
import org.eclipse.aether.RepositoryEvent;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.resolution.ArtifactRequest;

/** Carries the POM inputs through Maven's per-context model cache as well as direct model resolutions. */
final class DescriptorModelInputs extends AbstractRepositoryListener implements RepositoryCache {
    private static final int MAX_INPUTS = 32;
    private static final int MAX_MANIFESTS = 8_192;
    private final RepositoryCache delegate;
    private final List<String> repositories;
    private final Map<Object, List<PomInput>> manifests = new HashMap<>();
    private Capture active;

    DescriptorModelInputs(RepositoryCache delegate, List<String> repositories) {
        this.delegate = delegate;
        this.repositories = repositories;
    }

    Capture collect() {
        active = new Capture();
        return active;
    }

    @Override
    public void artifactResolved(RepositoryEvent event) {
        if (active != null && active.valid) {
            var trace = event.getTrace();
            if (event.getExceptions().isEmpty() && trace != null && trace.getData() instanceof ArtifactRequest request
                    && repositories.equals(MavenDescriptorCache.repositories(request.getRepositories()))) {
                var input = PomInput.from(event.getArtifact(), event.getRepository());
                if (input.isPresent()) {
                    active.add(List.of(input.orElseThrow()));
                    return;
                }
            }
            active.valid = false;
        }
    }

    @Override
    public void metadataResolving(RepositoryEvent event) {
        if (active != null) {
            active.valid = false;
        }
    }

    @Override
    public Object get(RepositorySystemSession session, Object key) {
        var value = delegate.get(session, key);
        if (value != null && active != null && active.valid) {
            var inputs = manifests.get(key);
            if (inputs == null) {
                active.valid = false;
            } else {
                active.add(inputs);
            }
        }
        return value;
    }

    @Override
    public void put(RepositorySystemSession session, Object key, Object value) {
        delegate.put(session, key, value);
        manifests.remove(key);
        if (value != null && active != null && active.valid && manifests.size() < MAX_MANIFESTS) {
            manifests.put(key, List.copyOf(active.inputs));
        }
    }

    final class Capture implements AutoCloseable {
        private final LinkedHashSet<PomInput> inputs = new LinkedHashSet<>();
        private boolean valid = true;

        private void add(List<PomInput> sources) {
            inputs.addAll(sources);
            valid = inputs.size() <= MAX_INPUTS;
        }

        Optional<List<PomInput>> inputs() {
            return valid ? Optional.of(List.copyOf(inputs)) : Optional.empty();
        }

        @Override
        public void close() {
            active = null;
        }
    }
}
