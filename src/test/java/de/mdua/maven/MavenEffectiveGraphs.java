package de.mdua.maven;

import de.mdua.app.AnalysisMetrics;
import de.mdua.domain.AnalysisStatus;
import de.mdua.domain.ArtifactKey;
import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.EffectiveGraph;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import org.apache.maven.project.DefaultDependencyResolutionRequest;
import org.apache.maven.project.DependencyResolutionException;
import org.apache.maven.project.DependencyResolutionResult;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectDependenciesResolver;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.ArtifactProperties;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.util.graph.manager.DependencyManagerUtils;
import org.eclipse.aether.util.graph.transformer.ConflictResolver;

final class MavenEffectiveGraphs {
    private final ProjectDependenciesResolver collector;
    private final RepositorySystem resolver;
    private final RepositorySystemSession base;
    private final SharedPomFiles pomFiles;
    private final AnalysisMetrics metrics;

    MavenEffectiveGraphs(ProjectDependenciesResolver collector, RepositorySystem resolver, RepositorySystemSession base,
            SharedPomFiles pomFiles, AnalysisMetrics metrics) {
        this.collector = collector;
        this.resolver = resolver;
        this.base = base;
        this.pomFiles = pomFiles;
        this.metrics = metrics;
    }

    Map<Path, EffectiveGraph> collect(Map<Path, MavenProject> projects, BooleanSupplier cancelled, IntConsumer progress) {
        var graphs = new LinkedHashMap<Path, EffectiveGraph>();
        var workspace = new MavenWorkspace(projects);
        boolean split = projects.values().stream().flatMap(project -> project.getRemoteProjectRepositories().stream())
                .distinct().limit(2).count() > 1;
        for (var entry : projects.entrySet()) {
            if (cancelled.getAsBoolean()) {
                break;
            }
            var session = FixtureMavenContext.isolatedSession(resolver, base, split, pomFiles, metrics);
            session.setWorkspaceReader(workspace);
            session.setConfigProperty(ConflictResolver.CONFIG_PROP_VERBOSE, ConflictResolver.Verbosity.FULL);
            var observations = MavenResolutionSelector.observations();
            session.setDependencySelector(MavenResolutionSelector.observe(session.getDependencySelector(), observations));
            session.setReadOnly();
            var request = new DefaultDependencyResolutionRequest(entry.getValue(), session);
            request.setResolutionFilter((node, parents) -> false);
            DependencyResolutionResult result;
            AnalysisStatus status;
            try {
                result = collector.resolve(request);
                status = result.getCollectionErrors().isEmpty() ? AnalysisStatus.COMPLETE : AnalysisStatus.PARTIAL;
            } catch (DependencyResolutionException exception) {
                result = exception.getResult();
                status = AnalysisStatus.PARTIAL;
            }
            if (cancelled.getAsBoolean()) {
                status = AnalysisStatus.CANCELLED;
            }
            var graph = result == null ? null : result.getDependencyGraph();
            graphs.put(entry.getKey(), new EffectiveGraph(entry.getKey(), status, flatten(graph),
                    MavenResolutionSelector.rejections(observations)));
            progress.accept(graphs.size());
        }
        return graphs;
    }

    private static List<EffectiveGraph.Occurrence> flatten(DependencyNode root) {
        if (root == null) {
            return List.of();
        }
        var result = new ArrayList<EffectiveGraph.Occurrence>();
        var seen = new IdentityHashMap<DependencyNode, Integer>();
        var queue = new ArrayDeque<DependencyNode>();
        seen.put(root, 0);
        queue.add(root);
        while (!queue.isEmpty()) {
            var parent = queue.removeFirst();
            for (var node : parent.getChildren()) {
                var winner = winner(node);
                Integer id = seen.get(node);
                if (id == null) {
                    id = seen.size();
                    seen.put(node, id);
                    if (winner.isEmpty()) {
                        queue.add(node);
                    }
                }
                if (node.getDependency() != null) {
                    result.add(occurrence(parent, seen.get(parent), node, id, winner));
                }
            }
        }
        return result;
    }

    private static EffectiveGraph.Occurrence occurrence(DependencyNode parent, int parentId, DependencyNode node,
                                                         int nodeId, Optional<ArtifactVersion> winner) {
        var target = artifact(node.getArtifact());
        var constraint = node.getVersionConstraint();
        String managedInput = constraint != null && constraint.getRange() != null
                ? constraint.getRange().toString() : target.version();
        String before = DependencyManagerUtils.getPremanagedVersion(node);
        var managed = Optional.ofNullable(before).filter(version -> !version.equals(managedInput))
                .map(version -> managedInput);
        return new EffectiveGraph.Occurrence(parentId, nodeId,
                parentId == 0 ? Optional.empty() : Optional.of(artifact(parent.getArtifact())),
                target, before == null ? managedInput : before, managed, winner,
                node.getDependency().getScope(), node.getDependency().isOptional());
    }

    private static Optional<ArtifactVersion> winner(DependencyNode node) {
        return node.getData().get(ConflictResolver.NODE_DATA_WINNER) instanceof DependencyNode winner
                ? Optional.of(artifact(winner.getArtifact())) : Optional.empty();
    }

    static ArtifactVersion artifact(Artifact artifact) {
        return new ArtifactVersion(new ArtifactKey(artifact.getGroupId(), artifact.getArtifactId(),
                artifact.getProperty(ArtifactProperties.TYPE, artifact.getExtension()),
                Optional.of(artifact.getClassifier())), artifact.getBaseVersion());
    }
}
