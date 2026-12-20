package com.brianmehrman.harness.project;

import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;

/** One host-owned state transition; effects and PostgreSQL writes stay outside workflow replay. */
@ActivityInterface
public interface ProjectActivities {
    @ActivityMethod String advance(String projectId);
    @ActivityMethod String fail(String projectId, String reason);
}
