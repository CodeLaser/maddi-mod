package io.codelaser.maddi.modification.link.impl.linkgraph;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import io.codelaser.maddi.cst.api.info.MethodInfo;
import io.codelaser.maddi.cst.api.translate.TranslationMap;
import io.codelaser.maddi.cst.api.variable.Variable;
import io.codelaser.maddi.modification.link.impl.graph.Fact;
import io.codelaser.maddi.modification.prepwork.variable.LinkNature;
import io.codelaser.maddi.modification.prepwork.variable.Links;

/**
 * An optional observer of the calls made into a {@link LinkGraph} and its {@link Graph} from outside the link-graph
 * package, for diagnostics and for replaying a method's graph elsewhere (cf. the engine's
 * {@link io.codelaser.maddi.modification.link.impl.graph.EngineTap}). Each mutation is reported on entry with its
 * arguments, before the graph acts; a call that returns a {@link Graph.State} is reported after, with the state.
 * Calls the graph makes on itself are not reported. Off unless a {@link Factory} is installed; then each new
 * {@link LinkGraph} asks it for a tap.
 */
public interface GraphTap {

    interface Factory {
        /** Asked once per {@link LinkGraph}; may return null (no tap for that graph). */
        GraphTap created(LinkGraph linkGraph);

        /** {@link Graph.State#copy()}: {@code copy} is a copy of {@code original}. */
        default void stateCopied(Graph.State original, Graph.State copy) {
        }
    }

    final class Install {
        private static volatile Factory factory;

        private Install() {
        }

        public static void factory(Factory f) {
            factory = f;
        }

        static Factory factory() {
            return factory;
        }
    }

    void compute(String statementIndex, Map<Variable, Links> newLinks, Set<Variable> toRemove,
                 TranslationMap replaceConstants, Map<Variable, Set<MethodInfo>> modifiedInThisEvaluation);

    void carryReturn(Links linksBeforeThisStatement);

    void snapshot(Graph.State result);

    void detach(Graph.State result);

    void restore(Graph.State state);

    void join(List<Graph.State> alternatives, String statementIndex);

    void enterAlternatives();

    void leaveAlternatives();

    void markPatternBinding(Variable container, Variable binding);

    void markPatternBindingAlias(Variable original, Variable alias);

    void refreshImplicit();

    void recompute(Set<Variable> affected, String statementIndex, Predicate<Fact<Variable, LinkNature>> acceptRemoval);

    void replaceReturnAffected(Variable from, Variable to, LinkNature currentLinkNature, LinkNature newLinkNature,
                               String skipStatementIndex, Predicate<Fact<Variable, LinkNature>> acceptRaw);

    void drainRaw();

    void drainDirtyVariables();

    void liftElementsLeavingScope(Set<Variable> toRemove, String statementIndex);

    void remove(Set<Variable> toRemove);

    /** a field the statement's call certainly reassigns is cleared, from outside the graph's own computation (#224) */
    default void clearByCall(Variable variable, String statementIndex) {
    }
}
