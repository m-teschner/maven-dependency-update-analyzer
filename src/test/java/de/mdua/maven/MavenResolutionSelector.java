package de.mdua.maven;

import de.mdua.domain.ArtifactVersion;
import de.mdua.graph.EffectiveGraph;
import de.mdua.graph.ResolutionEvidence.State;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.aether.collection.DependencyCollectionContext;
import org.eclipse.aether.collection.DependencySelector;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.util.graph.selector.AndDependencySelector;
import org.eclipse.aether.util.graph.selector.ExclusionDependencySelector;
import org.eclipse.aether.util.graph.selector.OptionalDependencySelector;
import org.eclipse.aether.util.graph.selector.ScopeDependencySelector;

/** Delegates every decision to Maven. Diagnostic classifiers mirror its verified default selector. */
final class MavenResolutionSelector implements DependencySelector {
    private final DependencySelector delegate;
    private final List<Rule> rules;
    private final ArtifactVersion parent;
    private final Map<Input, State> observations;

    static DependencySelector observe(DependencySelector delegate, Map<Input, State> observations) {
        var rules = List.of(
                new Rule(new ScopeDependencySelector("test", "provided"), State.SCOPE_NOT_INCLUDED),
                new Rule(new OptionalDependencySelector(), State.OPTIONAL_NOT_PROPAGATED),
                new Rule(new ExclusionDependencySelector(), State.EXCLUDED));
        var expected = new AndDependencySelector(rules.stream().map(Rule::selector).toList());
        return expected.equals(delegate) ? new MavenResolutionSelector(delegate, rules, null, observations) : delegate;
    }

    private MavenResolutionSelector(DependencySelector delegate, List<Rule> rules, ArtifactVersion parent,
                                      Map<Input, State> observations) {
        this.delegate = delegate;
        this.rules = rules;
        this.parent = parent;
        this.observations = observations;
    }

    @Override
    public boolean selectDependency(Dependency dependency) {
        boolean accepted = delegate.selectDependency(dependency);
        if (parent != null) {
            var reason = accepted ? State.SELECTED : singleRejection(dependency);
            var input = new Input(parent, MavenEffectiveGraphs.artifact(dependency.getArtifact()),
                    dependency.getScope(), dependency.isOptional());
            observations.merge(input, reason, (before, now) -> before == now ? before : State.UNKNOWN);
        }
        return accepted;
    }

    private State singleRejection(Dependency dependency) {
        State reason = State.UNKNOWN;
        for (Rule rule : rules) {
            if (!rule.selector().selectDependency(dependency)) {
                if (reason != State.UNKNOWN) {
                    return State.UNKNOWN;
                }
                reason = rule.reason();
            }
        }
        return reason;
    }

    @Override
    public DependencySelector deriveChildSelector(DependencyCollectionContext context) {
        var child = context.getDependency();
        return new MavenResolutionSelector(delegate.deriveChildSelector(context),
                rules.stream().map(rule -> new Rule(rule.selector().deriveChildSelector(context), rule.reason())).toList(),
                child == null ? null : MavenEffectiveGraphs.artifact(child.getArtifact()), observations);
    }

    static Map<Input, State> observations() {
        return new ConcurrentHashMap<>();
    }

    static List<EffectiveGraph.Rejection> rejections(Map<Input, State> observations) {
        List<EffectiveGraph.Rejection> rejected = new ArrayList<>();
        observations.forEach((input, reason) -> {
            if (reason != State.SELECTED) {
                rejected.add(new EffectiveGraph.Rejection(input.parent(), input.dependency(),
                        input.scope(), input.optional(), reason));
            }
        });
        return rejected;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof MavenResolutionSelector selector && delegate.equals(selector.delegate)
                && Objects.equals(parent, selector.parent);
    }

    @Override
    public int hashCode() {
        return Objects.hash(delegate, parent);
    }

    record Input(ArtifactVersion parent, ArtifactVersion dependency, String scope, boolean optional) {
    }

    private record Rule(DependencySelector selector, State reason) {
    }
}
