package de.mdua.graph;

import de.mdua.domain.ArtifactVersion;
import de.mdua.domain.DependencyDeclaration;
import de.mdua.domain.ProjectPom;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** Context IDs are local to one provider and identify ordered effective repository sets. */
public interface DescriptorProvider extends AutoCloseable {
    int contextOf(Path pom);

    Descriptor load(ArtifactVersion artifact, int context);

    @Override
    void close();

    record Descriptor(
            int childContext,
            Optional<Path> pom,
            List<DependencyDeclaration> dependencies,
            Optional<ArtifactVersion> relocation,
            List<ReferenceGraph.IssueCode> problems) {
        public Descriptor {
            dependencies = List.copyOf(dependencies);
            problems = List.copyOf(problems);
        }
    }

    @FunctionalInterface
    interface Factory {
        Optional<DescriptorProvider> open();
    }

    record Input(List<ProjectPom> projects, Factory provider) {
        public Input {
            projects = List.copyOf(projects);
        }
    }
}
