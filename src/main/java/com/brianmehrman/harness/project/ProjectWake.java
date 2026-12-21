package com.brianmehrman.harness.project;

/** Signals the durable parent after an operator command commits. */
public interface ProjectWake {
    void wake(String projectId);
}
