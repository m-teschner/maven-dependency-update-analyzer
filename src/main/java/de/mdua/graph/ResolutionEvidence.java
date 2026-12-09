package de.mdua.graph;

import java.nio.file.Path;
import java.util.Optional;

public record ResolutionEvidence(Path module, int edgeId, State state, Proof proof,
                                 Optional<String> projectManagedVersion, Optional<String> selectedVersion,
                                 Optional<String> effectiveScope) {
    static ResolutionEvidence unknown(Path module, int edgeId) {
        return new ResolutionEvidence(module, edgeId, State.UNKNOWN, Proof.NONE,
                Optional.empty(), Optional.empty(), Optional.empty());
    }

    public enum State {
        SELECTED, CONFLICT_OMITTED, DUPLICATE_OMITTED, EXCLUDED, OPTIONAL_NOT_PROPAGATED, SCOPE_NOT_INCLUDED,
        NOT_IN_EFFECTIVE_GRAPH, UNKNOWN
    }

    public enum Proof {
        MAVEN_NODE, MAVEN_SAME_VERSION, MAVEN_WINNER, MAVEN_SELECTOR, ABSENT_PARENT, MAVEN_TREE, NONE
    }
}
