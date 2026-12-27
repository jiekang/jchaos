package jchaos.release.bump;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.git.MirrorManager;
import jchaos.github.Created;
import jchaos.github.GitHubGateway;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.release.BumpState;
import jchaos.release.ReleaseBumpRecord;
import jchaos.release.Schedule;
import jchaos.release.ScheduledRelease;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.watch.triggers.T13VersionBumpTrigger;
import org.jboss.logging.Logger;

/**
 * Manages version-bump PR creation and maintenance (architecture 5.4.2).
 */
@ApplicationScoped
public class VersionBumpService {

    private static final Logger LOG = Logger.getLogger(VersionBumpService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final StateStore store;
    private final GitHubGateway gateway;
    private final MirrorManager mirror;
    private final JchaosConfig config;
    private final Clock clock;

    @Inject
    public VersionBumpService(
            StateStore store,
            GitHubGateway gateway,
            MirrorManager mirror,
            JchaosConfig config,
            Clock clock) {
        this.store = store;
        this.gateway = gateway;
        this.mirror = mirror;
        this.config = config;
        this.clock = clock;
    }

    /**
     * Executes one check/processing pass for Trigger T13.
     */
    public void processVersionBump() {
        if (config.mode() != Mode.PRODUCTION) {
            return;
        }

        Instant now = clock.instant();
        String originBaseSha = mirror.resolve(mirror.originBase()).orElse("");
        if (originBaseSha.isBlank()) {
            return;
        }

        Optional<String> versionNumbersContent = mirror.showFile(originBaseSha, VersionNumbers.PATH);
        if (versionNumbersContent.isEmpty()) {
            return;
        }

        Schedule schedule = Schedule.of(
                config.release().schedule(),
                config.repo().tagPrefix().orElse(""),
                config.scan().since()
        );

        int bumpDays = config.release().versionBumpDays();

        T13VersionBumpTrigger.Decision decision = T13VersionBumpTrigger.evaluate(
                now,
                bumpDays,
                schedule,
                this::isReleaseRecorded,
                this::readBumpRecord,
                versionNumbersContent
        );

        if (decision.action() == T13VersionBumpTrigger.Action.OPEN_BUMP_PR ||
                decision.action() == T13VersionBumpTrigger.Action.REOPEN_AFTER_CONFLICT) {
            executeBump(decision, originBaseSha);
        }
    }

    private void executeBump(T13VersionBumpTrigger.Decision decision, String originBaseSha) {
        var rel = decision.release().orElseThrow();
        String branch = decision.branchName().orElseThrow();
        String newContent = decision.newContent().orElseThrow();
        String msg = decision.commitMessage().orElseThrow();
        String title = decision.prTitle().orElseThrow();

        OpContext ctx = OpContext.bug(rel.tag());

        try {
            String commitSha = mirror.createFileEditCommit(
                    originBaseSha,
                    Map.of(VersionNumbers.PATH, newContent),
                    msg
            );

            gateway.pushBranch(ctx, branch, commitSha, false);
            openBumpPr(rel, branch, title, originBaseSha, ctx);
        } catch (Exception e) {
            LOG.error("Failed to execute version bump for release " + rel.tag(), e);
        }
    }

    /** Opens (or adopts) the version-bump PR of a pushed branch and records it: {@code release_bump:<tag>}. */
    private void openBumpPr(ScheduledRelease rel, String branch, String title, String originBaseSha, OpContext ctx)
            throws JsonProcessingException {
        Markers.ReleaseMarker marker = new Markers.ReleaseMarker(rel.tag(), Markers.Role.BUMP);
        String body = Markers.render(marker) + "\n\nRelease prep for " + rel.version() + " scheduled on " + rel.date();

        Created<PullSnapshot> pr = gateway.ensurePull(ctx, marker, branch, title, body);
        int prNumber = pr.value().number();

        String json = JSON.writeValueAsString(new ReleaseBumpRecord(BumpState.OPENED, branch, prNumber, originBaseSha));
        store.run(Durability.NORMAL, writer -> {
            writer.putSyncState("release_bump:" + rel.tag(), json);
            writer.appendEvent(NewEvent.of(EventTypes.RELEASE_BUMP_OPENED)
                    .bug(rel.tag())
                    .with("tag", rel.tag())
                    .with("pr", prNumber));
        });

        LOG.info("Opened version-bump PR #" + prNumber + " on branch " + branch + " for release " + rel.tag());
    }

    /**
     * Completes a version bump that a crash interrupted, from the commit {@code sha} the {@code push_branch} intent
     * named (3.4.4 rows 16 to 18): pushes the branch if it is absent, then opens or adopts the PR and records it.
     *
     * @return whether the bump is recorded; false if the branch holds another commit, or if the commit is lost and the
     *     T13 trigger has to recompute the edit
     */
    public boolean completeBump(String tag, String branch, String sha) {
        Optional<ScheduledRelease> rel = Schedule.of(
                        config.release().schedule(), config.repo().tagPrefix().orElse(""), config.scan().since())
                .entries().stream().filter(e -> e.tag().equals(tag)).findFirst();
        if (rel.isEmpty() || readBumpRecord(tag).isPresent()) {
            return false;
        }
        OpContext ctx = OpContext.bug(tag);
        try {
            Optional<String> remote = gateway.remoteBranch(branch);
            if (remote.isEmpty()) {
                if (!mirror.exists(sha)) {
                    return false;
                }
                gateway.pushBranch(ctx, branch, sha, false);
            } else if (!remote.get().equals(sha)) {
                return false;
            }
            openBumpPr(rel.get(), branch, "Release prep: " + rel.get().version(), mirror.resolve(mirror.originBase()).orElse(""), ctx);
            return true;
        } catch (JsonProcessingException e) {
            LOG.error("Failed to complete version bump for release " + tag, e);
            return false;
        }
    }

    public boolean isReleaseRecorded(String tag) {
        return store.syncState("release:" + tag).isPresent();
    }

    public Optional<ReleaseBumpRecord> readBumpRecord(String tag) {
        Optional<String> jsonOpt = store.syncState("release_bump:" + tag);
        if (jsonOpt.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(JSON.readValue(jsonOpt.get(), ReleaseBumpRecord.class));
        } catch (JsonProcessingException e) {
            LOG.error("Failed to parse release_bump record for " + tag, e);
            return Optional.empty();
        }
    }

    public void updateBumpRecord(String tag, ReleaseBumpRecord record) {
        try {
            String json = JSON.writeValueAsString(record);
            store.run(Durability.NORMAL, writer -> {
                writer.putSyncState("release_bump:" + tag, json);
            });
        } catch (JsonProcessingException e) {
            LOG.error("Failed to serialize release_bump record for " + tag, e);
        }
    }
}
