package jchaos.dispatch;

import java.util.Optional;
import jchaos.store.Candidate;
import jchaos.store.Job;
import jchaos.supervisor.LaunchRequest;

/**
 * Builds the {@link LaunchRequest} of a job the dispatcher decided to start: the {@code job.json} content, where the
 * workspace starts and the feedback files (architecture 7.2). The daemon's implementation is
 * {@link ProductionLaunchPlanner}.
 */
public interface LaunchPlanner {

    /**
     * @param job       the {@code QUEUED} job
     * @param candidate the job's candidate, absent for a {@code release} job
     * @return the request, or empty if the job cannot be planned yet: it then stays {@code QUEUED}
     */
    Optional<LaunchRequest> plan(Job job, Optional<Candidate> candidate);
}
