package jchaos.store;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;
import jchaos.model.CandidateStatus;
import jchaos.model.TriageVerdict;

/**
 * A row of {@code candidates} (architecture 14.1). Timestamps are stored as UTC ISO-8601 text with second precision
 * and are exposed as {@link Instant}.
 *
 * @param bugId              {@code JDK-<7 or more digits>}, the primary key
 * @param title              the upstream commit subject
 * @param upstreamCommit     the first {@code openjdk/jdk} commit of the bug, 40 hex characters
 * @param security           triage said {@code security: true} (the {@code cpu-security} label)
 * @param triageVerdict      {@code ACCEPT} or {@code EXCLUDE}, absent until triage is accepted
 * @param triageReason       the triage rationale
 * @param status             lifecycle status
 * @param issueNumber        the candidate's issue, one per bug
 * @param branch             {@code backport/JDK-<id>-<slug>}
 * @param prNumber           the backport PR
 * @param ciRetriggers       empty retrigger commits pushed so far (limit {@code limits.max-ci-retriggers})
 * @param prerequisiteEpoch  incremented when blocked prerequisites are merged, part of the T2 fingerprint
 * @param failureReason      for example {@code CI_UNAVAILABLE} or {@code PREREQUISITE_FAILED (JDK-1234567)}
 * @param mergeCommit        the squash commit on the base branch
 * @param createdAt          row creation time
 * @param updatedAt          last update time
 */
public record Candidate(
        String bugId,
        String title,
        String upstreamCommit,
        boolean security,
        Optional<TriageVerdict> triageVerdict,
        Optional<String> triageReason,
        CandidateStatus status,
        OptionalInt issueNumber,
        Optional<String> branch,
        OptionalInt prNumber,
        int ciRetriggers,
        int prerequisiteEpoch,
        Optional<String> failureReason,
        Optional<String> mergeCommit,
        Instant createdAt,
        Instant updatedAt) {}
