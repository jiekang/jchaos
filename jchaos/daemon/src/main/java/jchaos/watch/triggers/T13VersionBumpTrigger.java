package jchaos.watch.triggers;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import jchaos.release.BumpState;
import jchaos.release.ReleaseBumpRecord;
import jchaos.release.Schedule;
import jchaos.release.ScheduledRelease;
import jchaos.release.bump.VersionNumbers;

/**
 * Trigger T13: Version-bump PR for upcoming scheduled release (architecture 5.4.2).
 */
public final class T13VersionBumpTrigger {

    public enum Action {
        NO_ACTION,
        OPEN_BUMP_PR,
        REOPEN_AFTER_CONFLICT
    }

    public record Decision(
            Action action,
            Optional<ScheduledRelease> release,
            Optional<String> branchName,
            Optional<String> newContent,
            Optional<String> commitMessage,
            Optional<String> prTitle
    ) {
        public static Decision noAction() {
            return new Decision(Action.NO_ACTION, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty());
        }

        public static Decision openBumpPr(ScheduledRelease rel, String branch, String content, String msg, String title) {
            return new Decision(Action.OPEN_BUMP_PR, Optional.of(rel), Optional.of(branch), Optional.of(content), Optional.of(msg), Optional.of(title));
        }

        public static Decision reopenAfterConflict(ScheduledRelease rel, String branch, String content, String msg, String title) {
            return new Decision(Action.REOPEN_AFTER_CONFLICT, Optional.of(rel), Optional.of(branch), Optional.of(content), Optional.of(msg), Optional.of(title));
        }
    }

    private T13VersionBumpTrigger() {}

    /**
     * Evaluates whether a version-bump PR should be opened or recreated.
     *
     * @param now                   current time
     * @param bumpDays              days before scheduled release date to bump version
     * @param schedule              the release schedule
     * @param isReleaseRecorded     whether release:<tag> already exists in sync_state
     * @param bumpRecordProvider    lookup for release_bump:<tag>
     * @param versionNumbersContent current content of make/autoconf/version-numbers at master tip
     * @return Decision
     */
    public static Decision evaluate(
            Instant now,
            int bumpDays,
            Schedule schedule,
            Predicate<String> isReleaseRecorded,
            Function<String, Optional<ReleaseBumpRecord>> bumpRecordProvider,
            Optional<String> versionNumbersContent) {

        if (versionNumbersContent.isEmpty()) {
            return Decision.noAction();
        }

        LocalDate today = now.atZone(ZoneOffset.UTC).toLocalDate();

        // Find the next unreleased schedule entry
        Optional<ScheduledRelease> nextReleaseOpt = schedule.entries().stream()
                .filter(entry -> !isReleaseRecorded.test(entry.tag()))
                .filter(entry -> !entry.date().isBefore(today))
                .findFirst();

        if (nextReleaseOpt.isEmpty()) {
            return Decision.noAction();
        }

        ScheduledRelease nextRelease = nextReleaseOpt.get();
        LocalDate bumpStartDate = nextRelease.date().minusDays(bumpDays);

        // Check if we are within the bump window (on or after bumpStartDate)
        if (today.isBefore(bumpStartDate)) {
            return Decision.noAction();
        }

        String targetUpdate = VersionNumbers.extractUpdate(nextRelease.version());
        String targetDate = nextRelease.date().toString();

        // Check if master tree already carries the version and date
        if (VersionNumbers.matches(versionNumbersContent.get(), targetUpdate, targetDate)) {
            return Decision.noAction();
        }

        Optional<ReleaseBumpRecord> existingBump = bumpRecordProvider.apply(nextRelease.tag());
        String branch = "release-prep/" + nextRelease.version();
        String commitMsg = "Update version to " + nextRelease.version() + "\n\nAssisted-by: IBM Bob";
        String prTitle = "Release prep: " + nextRelease.version();
        String updatedContent = VersionNumbers.updateContent(versionNumbersContent.get(), targetUpdate, targetDate);

        if (existingBump.isEmpty()) {
            return Decision.openBumpPr(nextRelease, branch, updatedContent, commitMsg, prTitle);
        }

        ReleaseBumpRecord bump = existingBump.get();
        if (bump.state() == BumpState.CLOSED) {
            // Re-open fallback on -2 branch after conflict/close
            String fallbackBranch = branch + "-2";
            if (!fallbackBranch.equals(bump.bumpBranch())) {
                return Decision.reopenAfterConflict(nextRelease, fallbackBranch, updatedContent, commitMsg, prTitle);
            }
        }

        return Decision.noAction();
    }
}
