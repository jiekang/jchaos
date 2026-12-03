package jchaos.dispatch;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.git.WorktreeBase;
import jchaos.model.JobKind;
import jchaos.result.JobInput;
import jchaos.store.Candidate;
import jchaos.store.Job;
import jchaos.supervisor.LaunchRequest;

/**
 * Plans the {@code triage} job, the only kind of stage mode (architecture 3.5.4): a fresh workspace on the base branch
 * tip and a {@code job.json} with the candidate's upstream commit. Every other kind is not planned here (WP4.5 and
 * phase 5 own their inputs), so such a job stays {@code QUEUED}.
 */
@ApplicationScoped
public class DefaultLaunchPlanner implements LaunchPlanner {

    private final JchaosConfig config;
    private final int hostCores;

    @Inject
    public DefaultLaunchPlanner(JchaosConfig config) {
        this(config, Runtime.getRuntime().availableProcessors());
    }

    DefaultLaunchPlanner(JchaosConfig config, int hostCores) {
        this.config = config;
        this.hostCores = hostCores;
    }

    @Override
    public Optional<LaunchRequest> plan(Job job, Optional<Candidate> candidate) {
        if (job.kind() != JobKind.TRIAGE || candidate.isEmpty()) {
            return Optional.empty();
        }
        int timeoutMin = (int) JchaosConfig.timeoutOf(config.timeout(), job.kind()).toMinutes();
        JobInput input = JobInput.of(
                job.jobId(),
                job.kind(),
                job.bugId(),
                job.attempt(),
                JchaosConfig.effectiveBuildJobs(config.limits(), hostCores),
                timeoutMin,
                candidate.get().upstreamCommit());
        return Optional.of(LaunchRequest.agent(input, new WorktreeBase.BaseTip()));
    }
}
