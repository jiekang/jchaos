package jchaos.watch.prereq;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jchaos.store.CandidatePrerequisite;
import org.junit.jupiter.api.Test;

class PrerequisiteGraphTest {

    @Test
    void directCycleDetected() {
        // A depends on B
        Map<String, List<CandidatePrerequisite>> graph = new HashMap<>();
        graph.put("JDK-8000001", List.of(new CandidatePrerequisite("JDK-8000001", "JDK-8000002", "sha2")));

        // Attempting to add JDK-8000002 depends on JDK-8000001 creates a cycle
        boolean cycle = PrerequisiteGraph.wouldCreateCycle("JDK-8000002", "JDK-8000001", bugId -> graph.getOrDefault(bugId, List.of()));
        assertThat(cycle).isTrue();
    }

    @Test
    void transitiveCycleDetected() {
        // A -> B -> C
        Map<String, List<CandidatePrerequisite>> graph = new HashMap<>();
        graph.put("JDK-8000001", List.of(new CandidatePrerequisite("JDK-8000001", "JDK-8000002", "sha2")));
        graph.put("JDK-8000002", List.of(new CandidatePrerequisite("JDK-8000002", "JDK-8000003", "sha3")));

        // Adding C -> A creates a cycle
        boolean cycle = PrerequisiteGraph.wouldCreateCycle("JDK-8000003", "JDK-8000001", bugId -> graph.getOrDefault(bugId, List.of()));
        assertThat(cycle).isTrue();
    }

    @Test
    void selfCycleDetected() {
        boolean cycle = PrerequisiteGraph.wouldCreateCycle("JDK-8000001", "JDK-8000001", bugId -> List.of());
        assertThat(cycle).isTrue();
    }

    @Test
    void diamondGraphIsAcyclic() {
        // A -> B -> D, A -> C -> D
        Map<String, List<CandidatePrerequisite>> graph = new HashMap<>();
        graph.put("JDK-8000001", List.of(
                new CandidatePrerequisite("JDK-8000001", "JDK-8000002", "sha2"),
                new CandidatePrerequisite("JDK-8000001", "JDK-8000003", "sha3")));
        graph.put("JDK-8000002", List.of(new CandidatePrerequisite("JDK-8000002", "JDK-8000004", "sha4")));

        // Adding C -> D
        boolean cycle = PrerequisiteGraph.wouldCreateCycle("JDK-8000003", "JDK-8000004", bugId -> graph.getOrDefault(bugId, List.of()));
        assertThat(cycle).isFalse();
    }

    @Test
    void maxChainDepthCalculated() {
        // Linear chain: A -> B -> C -> D (3 edges)
        Map<String, List<CandidatePrerequisite>> graph = new HashMap<>();
        graph.put("JDK-8000002", List.of(new CandidatePrerequisite("JDK-8000002", "JDK-8000003", "sha3")));
        graph.put("JDK-8000003", List.of(new CandidatePrerequisite("JDK-8000003", "JDK-8000004", "sha4")));

        int depth = PrerequisiteGraph.maxChainDepth("JDK-8000001", Set.of("JDK-8000002"), bugId -> graph.getOrDefault(bugId, List.of()));
        assertThat(depth).isEqualTo(3);
    }

    @Test
    void collectTransitiveDependents() {
        // D is prerequisite of B and C; B and C are prerequisites of A
        // So dependents of D are B and C; dependents of B is A; dependents of C is A
        Map<String, List<CandidatePrerequisite>> deps = new HashMap<>();
        deps.put("JDK-8000004", List.of(
                new CandidatePrerequisite("JDK-8000002", "JDK-8000004", "sha4"),
                new CandidatePrerequisite("JDK-8000003", "JDK-8000004", "sha4")));
        deps.put("JDK-8000002", List.of(new CandidatePrerequisite("JDK-8000001", "JDK-8000002", "sha2")));
        deps.put("JDK-8000003", List.of(new CandidatePrerequisite("JDK-8000001", "JDK-8000003", "sha3")));

        List<String> result = PrerequisiteGraph.collectTransitiveDependents("JDK-8000004", bugId -> deps.getOrDefault(bugId, List.of()));
        assertThat(result).containsExactly("JDK-8000002", "JDK-8000003", "JDK-8000001");
    }
}
