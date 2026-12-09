package de.mdua.graph;

import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactVersion;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/** The native Maven collection for one module, including Resolver's verbose conflict nodes. */
public record EffectiveGraph(Path module, AnalysisStatus status, List<Occurrence> dependencies,
                             List<Rejection> rejections) {
    public EffectiveGraph {
        dependencies = List.copyOf(dependencies);
        rejections = List.copyOf(rejections);
    }

    public record Occurrence(int parentId, int nodeId, Optional<ArtifactVersion> parent, ArtifactVersion artifact,
                             String declaredVersion, Optional<String> managedVersion,
                             Optional<ArtifactVersion> winner, String scope, boolean optional) {
    }

    public record Rejection(ArtifactVersion parent, ArtifactVersion dependency, String declaredScope,
                            boolean optional, ResolutionEvidence.State reason) {
    }
}
