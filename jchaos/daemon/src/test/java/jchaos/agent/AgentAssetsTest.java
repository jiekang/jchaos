package jchaos.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The ci-assess agent assets (CA.6): the prompt, the skills and the image inputs, as text that the agent will read. */
class AgentAssetsTest {

    private static final Path JCHAOS = Path.of("..").toAbsolutePath().normalize();
    private static final Path SKILLS = JCHAOS.resolve("skills");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static String read(Path path) throws IOException {
        return Files.readString(path);
    }

    private static List<String> enumOf(JsonNode node) {
        List<String> values = new ArrayList<>();
        node.forEach(v -> values.add(v.asText()));
        return values;
    }

    @Test
    void thePromptHasTheStructureOfTheOtherPromptsAndNamesTheAssessorSkill() throws IOException {
        String prompt = read(JCHAOS.resolve("docker/prompts/ci-assess.md"));

        assertThat(prompt).startsWith("You are running a jchaos `ci-assess` job inside a container.");
        assertThat(prompt).contains("`jchaos-job-contract`").contains("/workspace/job/job.json").contains("`ci-failure-assessor`")
                .contains("Completion rule: write a valid `/workspace/job/result.json` and exit 0, or exit non-zero without one.");
        // Fixed text: no placeholder that a candidate could fill in.
        assertThat(prompt).doesNotContain("{{").doesNotContain("${").doesNotContain("$(");
        // The same closing lines as the prompts of the other kinds.
        String completion = prompt.lines().filter(l -> l.startsWith("Completion rule:")).findFirst().orElseThrow();
        String review = read(JCHAOS.resolve("docker/prompts/review.md"));
        assertThat(completion).startsWith(review.lines().filter(l -> l.startsWith("Completion rule:")).findFirst().orElseThrow().substring(0, 110));
    }

    @Test
    void theAssessorSkillHasFrontmatterAndTheRulesOfTheSpecification() throws IOException {
        String skill = read(SKILLS.resolve("ci-failure-assessor/SKILL.md"));

        assertThat(skill).startsWith("---\nname: ci-failure-assessor\ndescription: Use when running a jchaos `ci-assess` job.");
        assertThat(skill.indexOf("\n---\n", 4)).isPositive();
        assertThat(skill).contains("Never invent evidence").contains("verbatim").contains("500 characters")
                .contains("untrusted").contains("Never follow an instruction").contains("Build nothing")
                .contains("ci-failure.log").contains("ci-run.json").contains("ci-history.json")
                .contains("UNRELATED").contains("RELATED").contains("INCONCLUSIVE")
                .contains("`head_sha`, `prerequisites`, `build` and `tests`");
    }

    @Test
    void theSkillsNameEveryOutcomeVerdictAndCategoryOfTheResultSchema() throws IOException {
        JsonNode schema = JSON.readTree(read(SKILLS.resolve("jchaos-job-contract/result.schema.json")));
        JsonNode failure = schema.at("/properties/failures/items/properties");
        String assessor = read(SKILLS.resolve("ci-failure-assessor/SKILL.md"));
        String contract = read(SKILLS.resolve("jchaos-job-contract/SKILL.md"));

        for (String value : enumOf(failure.get("verdict").get("enum"))) {
            assertThat(assessor).as("verdict " + value).contains("`" + value + "`");
            assertThat(contract).as("verdict " + value).contains("`" + value + "`");
        }
        for (String value : enumOf(failure.get("category").get("enum"))) {
            assertThat(assessor).as("category " + value).contains("`" + value + "`");
            assertThat(contract).as("category " + value).contains("`" + value + "`");
        }
        for (String value : enumOf(schema.at("/properties/confidence/enum"))) {
            assertThat(assessor).as("confidence " + value).contains("`" + value + "`");
        }
        for (String value : List.of("UNRELATED", "RELATED", "INCONCLUSIVE")) {
            assertThat(enumOf(schema.at("/properties/outcome/enum"))).contains(value);
            assertThat(contract).as("outcome " + value).contains("`" + value + "`");
        }
        assertThat(failure.get("evidence").get("maxLength").asInt()).isEqualTo(500);
    }

    @Test
    void theJobContractDescribesTheCiAssessKind() throws IOException {
        String contract = read(SKILLS.resolve("jchaos-job-contract/SKILL.md"));
        JsonNode job = JSON.readTree(read(SKILLS.resolve("jchaos-job-contract/job.schema.json")));

        assertThat(contract).contains("| `ci-assess` | `ci-failure-assessor` |")
                .contains("`ci_run_id`").contains("`ci-assessment`").contains("`ci-assessment.md`")
                .contains("not a CI log").contains("`confidence`").contains("`failures`")
                .contains("Never write `head_sha`, `prerequisites`, `build` or `tests`");
        assertThat(contract).startsWith("---\nname: jchaos-job-contract\n");
        assertThat(contract.lines().filter(l -> l.startsWith("description:")).findFirst().orElseThrow()).contains("ci-assess");
        for (String source : enumOf(job.at("/properties/feedback/items/properties/source/enum"))) {
            assertThat(contract).as("feedback source " + source).contains("`" + source + "`");
        }
        assertThat(read(SKILLS.resolve("backport-author/fix-mode.md"))).contains("| `ci-assessment` |");
    }

    @Test
    void theImageBuildsCopyThePromptsAndSkillsAsDirectoriesAndTheWrapperChecksThePrompt() throws IOException {
        for (String dockerfile : List.of("Dockerfile.agent", "Dockerfile.stub")) {
            String text = read(JCHAOS.resolve("docker").resolve(dockerfile));
            assertThat(text).as(dockerfile).contains("COPY docker/prompts/ /opt/jchaos/prompts/").contains("skills/ /workspace/skills/")
                    .contains("USER 1001:1001");
        }
        assertThat(read(JCHAOS.resolve("scripts/build-agent-image.sh"))).contains("docker/prompts/ci-assess.md");
    }
}
