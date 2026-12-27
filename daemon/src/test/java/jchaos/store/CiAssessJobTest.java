package jchaos.store;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Queueing a {@code ci-assess} job (architecture 5.2 T15, 14.2) and reading its target back. */
class CiAssessJobTest {

    private static final String SHA = "a".repeat(40);
    private static final String SHA2 = "b".repeat(40);
    private static final String BUG = "JDK-8212345";
    private static final CiAssessJob.Target TARGET = new CiAssessJob.Target(12, SHA, 987654321L);

    @TempDir
    Path dir;

    private SqliteStateStore store;

    @BeforeEach
    void open() {
        store = SqliteStateStore.open(
                dir.resolve("state.db"), Clock.fixed(Instant.parse("2027-01-19T02:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void close() {
        store.close();
    }

    private InsertJobResult enqueue(String jobId, CiAssessJob.Target target) {
        return store.write(Durability.FULL, w -> CiAssessJob.enqueue(w, jobId, BUG, target));
    }

    @Test
    void theFingerprintIsPrHeadAndRun() {
        assertThat(TARGET.fingerprint()).isEqualTo("12:" + SHA + ":987654321");
    }

    @Test
    void aTargetNeedsAPrAHeadAndARun() {
        assertThatThrownBy(() -> new CiAssessJob.Target(0, SHA, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CiAssessJob.Target(1, SHA, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CiAssessJob.Target(1, "abc", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CiAssessJob.Target(1, SHA.toUpperCase(), 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enqueueInsertsAQueuedJobAndItsEvent() throws IOException {
        assertThat(enqueue("J1", TARGET)).isEqualTo(InsertJobResult.INSERTED);

        Job job = store.job("J1").orElseThrow();
        assertThat(job.kind()).isEqualTo(JobKind.CI_ASSESS);
        assertThat(job.state()).isEqualTo(JobState.QUEUED);
        assertThat(job.bugId()).isEqualTo(BUG);
        assertThat(job.attempt()).isEqualTo(1);
        assertThat(job.triggerFingerprint()).isEqualTo(TARGET.fingerprint());

        List<Event> queued = store.eventsByType(EventTypes.JOB_QUEUED, 0, 10);
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).bugId()).contains(BUG);
        assertThat(queued.get(0).jobId()).contains("J1");
        JsonNode detail = new ObjectMapper().readTree(queued.get(0).detailJson().orElseThrow());
        assertThat(detail.get("kind").asText()).isEqualTo("ci-assess");
        assertThat(detail.get("attempt").asInt()).isEqualTo(1);
        assertThat(detail.get("reason").asText()).isEqualTo(CiAssessJob.QUEUED_REASON);
        assertThat(detail.get("pr_number").asInt()).isEqualTo(12);
        assertThat(detail.get("head_sha").asText()).isEqualTo(SHA);
        assertThat(detail.get("ci_run_id").asLong()).isEqualTo(987654321L);
    }

    @Test
    void enqueueIsIdempotentForTheSameHeadAndRun() {
        assertThat(enqueue("J1", TARGET)).isEqualTo(InsertJobResult.INSERTED);
        assertThat(enqueue("J2", TARGET)).isEqualTo(InsertJobResult.DUPLICATE_TRIGGER);

        assertThat(store.countJobs(BUG, JobKind.CI_ASSESS)).isEqualTo(1);
        assertThat(store.eventsByType(EventTypes.JOB_QUEUED, 0, 10)).hasSize(1);
    }

    @Test
    void anotherRunWaitsForTheActiveJobAndWritesNoEvent() {
        assertThat(enqueue("J1", TARGET)).isEqualTo(InsertJobResult.INSERTED);
        assertThat(enqueue("J2", new CiAssessJob.Target(12, SHA2, 5))).isEqualTo(InsertJobResult.ACTIVE_JOB_EXISTS);

        assertThat(store.eventsByType(EventTypes.JOB_QUEUED, 0, 10)).hasSize(1);
    }

    @Test
    void targetOfReadsTheFingerprintBack() {
        enqueue("J1", TARGET);

        assertThat(CiAssessJob.targetOf(store.job("J1").orElseThrow())).contains(TARGET);
    }

    @Test
    void targetOfIsEmptyForAnotherKindOrAForeignFingerprint() {
        store.run(Durability.NORMAL, w -> {
            w.insertJob(new NewJob("J2", BUG, JobKind.FIX, TARGET.fingerprint()));
            w.insertJob(new NewJob("J3", BUG, JobKind.CI_ASSESS, "pr12" + SHA + "run9"));
            w.insertJob(new NewJob("J4", "JDK-8000002", JobKind.CI_ASSESS, "12:" + "A".repeat(40) + ":9"));
            w.insertJob(new NewJob("J5", "JDK-8000003", JobKind.CI_ASSESS, "0:" + SHA + ":9"));
        });

        for (String id : List.of("J2", "J3", "J4", "J5")) {
            assertThat(CiAssessJob.targetOf(store.job(id).orElseThrow())).as(id).isEmpty();
        }
    }
}
