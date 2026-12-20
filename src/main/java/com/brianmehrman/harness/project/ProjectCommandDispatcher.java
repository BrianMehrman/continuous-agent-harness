package com.brianmehrman.harness.project;

import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.ObjectProvider;

/** Applies accepted Project commands after acceptance commits; safe to redeliver by command ID. */
@Component
public class ProjectCommandDispatcher {
    private final ProjectCommandService commands;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<ProjectWake> wakes;

    public ProjectCommandDispatcher(ProjectCommandService commands, JdbcTemplate jdbc,
            ObjectProvider<ProjectWake> wakes) {
        this.commands = Objects.requireNonNull(commands);
        this.jdbc = Objects.requireNonNull(jdbc);
        this.wakes = Objects.requireNonNull(wakes);
    }

    public ProjectStore.Detail deliver(String commandId) {
        ProjectStore.Detail result = commands.deliverAccepted(commandId);
        wake(result.projectId());
        return result;
    }

    public void wake(String projectId) {
        try { wakes.ifAvailable(wake -> wake.wake(projectId)); }
        catch (RuntimeException unavailable) { /* The parent also has a bounded fallback timer. */ }
    }

    @Scheduled(fixedDelayString = "${harness.project.dispatch-delay-ms:1000}")
    public int dispatchPending() {
        var pending = jdbc.queryForList("select command_id from project_command " +
                        "where delivered_at is null and kind<>'CHILD_RESUME' and next_attempt_at<=now() " +
                        "order by accepted_at,command_id limit 20", String.class);
        int delivered = 0;
        for (String id : pending) {
            try {
                deliver(id);
                delivered++;
            } catch (RuntimeException failure) {
                jdbc.update("update project_command set attempt_count=attempt_count+1," +
                                "next_attempt_at=now()+interval '5 seconds' " +
                                "where command_id=? and delivered_at is null", id);
            }
        }
        return delivered;
    }
}
