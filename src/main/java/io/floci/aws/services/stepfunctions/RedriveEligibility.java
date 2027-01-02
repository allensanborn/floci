package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.ExecutionCheckpoint;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** Whether an execution can be redriven, by the guide's "Redrive eligibility for unsuccessful executions". */
final class RedriveEligibility {

    /** "The execution event history count is less than 24,999." */
    private static final int HISTORY_LIMIT = 24_999;
    /** "The workflow execution hasn't exceeded the redrivable period of 14 days", from the day it ended. */
    private static final Duration REDRIVABLE_PERIOD = Duration.ofDays(14);
    /** "The workflow execution hasn't exceeded the maximum open time of one year." */
    private static final Duration MAX_OPEN_TIME = Duration.ofDays(365);

    private RedriveEligibility() {
    }

    /** Why {@code execution} cannot be redriven at {@code nowMillis}, or empty when it can as far as it alone tells. */
    static Optional<String> problem(Execution execution, long nowMillis) {
        return problem(execution.getStatus(), execution.getHistory().size(), execution.getStartDate() * 1000,
                execution.getStopDate() == null ? null : execution.getStopDate() * 1000, nowMillis);
    }

    /** As {@link #problem(Execution, long)}, for a Standard child of a Map Run that did not succeed. */
    static Optional<String> problem(ExecutionCheckpoint.ChildRun child, long nowMillis) {
        return problem("FAILED", child.eventCount(), child.startedAt(),
                child.endedAt() == 0 ? null : (double) child.endedAt(), nowMillis);
    }

    private static Optional<String> problem(String status, int eventCount, double startMillis, Double stopMillis,
                                            long nowMillis) {
        if (List.of("RUNNING", "SUCCEEDED").contains(status)) {
            return Optional.of("Execution is " + status + " and cannot be redriven");
        }
        if (eventCount >= HISTORY_LIMIT) {
            return Optional.of("Execution has exceeded the maximum history event limit");
        }
        if (nowMillis - startMillis > MAX_OPEN_TIME.toMillis()) {
            return Optional.of("Execution has exceeded the max execution time");
        }
        if (stopMillis != null && nowMillis - stopMillis > REDRIVABLE_PERIOD.toMillis()) {
            return Optional.of("Execution redrivable period exceeded");
        }
        return Optional.empty();
    }

    /** The {@code redriveStatus} of an execution with that {@link #problem}, null for none. */
    static String status(String problem) {
        return problem == null ? "REDRIVABLE" : "NOT_REDRIVABLE";
    }
}
