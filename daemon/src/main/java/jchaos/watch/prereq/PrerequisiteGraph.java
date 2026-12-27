package jchaos.watch.prereq;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.function.Function;
import jchaos.store.CandidatePrerequisite;

/**
 * Pure graph algorithms for prerequisite dependency analysis (architecture 5.3.1):
 * <ul>
 *   <li>Cycle detection;
 *   <li>Maximum chain depth computation;
 *   <li>Transitive dependent traversal for cascading failures.
 * </ul>
 */
public final class PrerequisiteGraph {

    private PrerequisiteGraph() {}

    /**
     * Checks if adding a prerequisite edge {@code dependent -> prerequisite} would create a cycle.
     *
     * @param dependent       the candidate that depends on {@code prerequisite}
     * @param prerequisite    the prerequisite candidate
     * @param prereqLookup    function to look up existing prerequisites of a candidate
     * @return {@code true} if a cycle would be formed
     */
    public static boolean wouldCreateCycle(
            String dependent,
            String prerequisite,
            Function<String, List<CandidatePrerequisite>> prereqLookup) {
        if (dependent.equals(prerequisite)) {
            return true;
        }

        // Check if prerequisite already reaches dependent
        Set<String> visited = new HashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        queue.add(prerequisite);
        visited.add(prerequisite);

        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (current.equals(dependent)) {
                return true;
            }
            List<CandidatePrerequisite> prereqs = prereqLookup.apply(current);
            for (CandidatePrerequisite edge : prereqs) {
                String next = edge.prerequisiteBugId();
                if (visited.add(next)) {
                    queue.add(next);
                }
            }
        }
        return false;
    }

    /**
     * Computes the maximum prerequisite chain depth from {@code root} to any reachable prerequisite leaf,
     * considering an additional edge {@code root -> additionalPrerequisite}.
     *
     * @param root                  the candidate
     * @param additionalPrerequisites additional prerequisite candidates for {@code root}
     * @param prereqLookup          function to look up existing prerequisites of a candidate
     * @return the maximum chain depth (number of edges to the farthest prerequisite)
     */
    public static int maxChainDepth(
            String root,
            Set<String> additionalPrerequisites,
            Function<String, List<CandidatePrerequisite>> prereqLookup) {
        Map<String, Integer> memo = new HashMap<>();
        Set<String> visiting = new HashSet<>();

        return computeDepth(root, additionalPrerequisites, prereqLookup, memo, visiting);
    }

    private static int computeDepth(
            String node,
            Set<String> additionalPrereqsForRoot,
            Function<String, List<CandidatePrerequisite>> prereqLookup,
            Map<String, Integer> memo,
            Set<String> visiting) {
        if (visiting.contains(node)) {
            return Integer.MAX_VALUE / 2; // cycle detected
        }
        if (memo.containsKey(node)) {
            return memo.get(node);
        }

        visiting.add(node);
        int maxChildDepth = 0;

        Set<String> nextPrereqs = new LinkedHashSet<>();
        for (CandidatePrerequisite edge : prereqLookup.apply(node)) {
            nextPrereqs.add(edge.prerequisiteBugId());
        }
        if (additionalPrereqsForRoot != null) {
            nextPrereqs.addAll(additionalPrereqsForRoot);
        }

        for (String child : nextPrereqs) {
            int childDepth = 1 + computeDepth(child, null, prereqLookup, memo, visiting);
            maxChildDepth = Math.max(maxChildDepth, childDepth);
        }

        visiting.remove(node);
        memo.put(node, maxChildDepth);
        return maxChildDepth;
    }

    /**
     * Collects all candidates that depend directly or transitively on {@code failedBugId},
     * in dependency order (direct dependents first, then their dependents).
     *
     * @param failedBugId     the failed candidate
     * @param dependentLookup function returning candidate edges where the candidate is a prerequisite
     * @return list of unique dependent bug IDs
     */
    public static List<String> collectTransitiveDependents(
            String failedBugId,
            Function<String, List<CandidatePrerequisite>> dependentLookup) {
        Set<String> visited = new LinkedHashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        queue.add(failedBugId);

        while (!queue.isEmpty()) {
            String current = queue.poll();
            List<CandidatePrerequisite> dependents = dependentLookup.apply(current);
            for (CandidatePrerequisite edge : dependents) {
                String depBugId = edge.bugId();
                if (visited.add(depBugId)) {
                    queue.add(depBugId);
                }
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(visited));
    }
}
