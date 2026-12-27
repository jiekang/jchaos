package jchaos.store;

import jchaos.model.JobKind;

/**
 * A job to insert as {@code QUEUED}. Insertion is idempotent through the unique key
 * {@code (bug_id, kind, trigger_fingerprint)} and the one-active-job index, see {@link InsertJobResult}.
 *
 * @param jobId              a fresh ULID ({@link jchaos.model.Ulid})
 * @param bugId              the candidate's bug id, or the release tag name for a {@code release} job
 * @param kind               job kind
 * @param triggerFingerprint the value of the trigger table (architecture 5.2), for example {@code bug_id + upstream_commit}
 * @param attempt            the attempt number the row starts with, 1 for a first trigger
 */
public record NewJob(String jobId, String bugId, JobKind kind, String triggerFingerprint, int attempt) {

    public NewJob(String jobId, String bugId, JobKind kind, String triggerFingerprint) {
        this(jobId, bugId, kind, triggerFingerprint, 1);
    }
}
