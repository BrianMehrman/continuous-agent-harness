package com.brianmehrman.harness.runs;

import com.brianmehrman.harness.execution.CancelCommand;
import com.brianmehrman.harness.execution.CommandResult;
import com.brianmehrman.harness.execution.ResumeCommand;
import com.brianmehrman.harness.execution.RunSpec;
import com.brianmehrman.harness.execution.StopCommand;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** Leased outbox delivery. No database transaction spans a gateway call. */
public class CommandDispatcher {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final WorkflowGateway gateway;
    private final JsonMapper json = JsonMapper.builder().build();

    public CommandDispatcher(JdbcTemplate jdbc, PlatformTransactionManager manager, WorkflowGateway gateway) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transactions = new TransactionTemplate(Objects.requireNonNull(manager));
        this.transactions.setTimeout(10);
        this.gateway = Objects.requireNonNull(gateway);
    }

    /** Returns false when no command can currently be claimed. */
    public boolean dispatchOnce() {
        return dispatchOnce(null);
    }

    /** The scoped form supports targeted recovery without claiming another run's outbox row. */
    public boolean dispatchOnce(String runId) {
        if (runId != null && runId.isBlank()) throw new IllegalArgumentException("Invalid run ID");
        Claim claim = transactions.execute(status -> claim(runId));
        if (claim == null) return false;
        try {
            String outcome = switch (claim.kind()) {
                case "START" -> deliverStart(claim);
                case "CANCEL" -> deliver(claim, json.readValue(claim.payloadJson(), CancelCommand.class),
                        command -> gateway.cancel(claim.runId(), command));
                case "RESUME" -> deliver(claim, json.readValue(claim.payloadJson(), ResumeCommand.class),
                        command -> gateway.resume(claim.runId(), command));
                case "STOP" -> deliver(claim, json.readValue(claim.payloadJson(), StopCommand.class),
                        command -> gateway.stop(claim.runId(), command));
                default -> throw new IllegalStateException("Unknown outbox command kind");
            };
            Integer acknowledged = transactions.execute(status -> jdbc.update(
                    "update run_command set delivered_at=now(),outcome_json=?::jsonb," +
                            "lease_owner=null,lease_until=null,last_error_code=null " +
                            "where command_id=? and lease_owner=? and delivered_at is null",
                    outcome, claim.commandId(), claim.owner()));
            if (acknowledged == null || acknowledged != 1)
                throw new IllegalStateException("Command delivery lease was lost before acknowledgment");
            return true;
        } catch (RuntimeException error) {
            transactions.executeWithoutResult(status -> jdbc.update(
                    "update run_command set lease_owner=null,lease_until=null," +
                            "next_attempt_at=now()+(? * interval '1 second'),last_error_code=? " +
                            "where command_id=? and lease_owner=? and delivered_at is null",
                    backoffSeconds(claim.attempt()),
                    error instanceof UnknownStartOutcomeException ? "START_OUTCOME_UNKNOWN" : "DISPATCH_FAILED",
                    claim.commandId(), claim.owner()));
            throw new ClaimedDeliveryException(error);
        }
    }

    private Claim claim(String runId) {
        String scope = runId == null ? "" : "and c.run_id=? ";
        var ready = jdbc.query("select c.command_id,c.run_id,c.kind,c.payload_json::text,c.attempt_count " +
                        "from run_command c where c.delivered_at is null and c.next_attempt_at<=now() " +
                        "and (c.lease_until is null or c.lease_until<now()) " +
                        scope +
                        "and (c.kind='START' or exists (select 1 from run_command s where s.run_id=c.run_id " +
                        "and s.kind='START' and s.delivered_at is not null)) " +
                        "and not (c.kind='START' and exists (select 1 from repository_work_item w " +
                        "where w.run_id=c.run_id and w.cancelled_at is not null)) " +
                        "and not (c.kind='START' and exists (select 1 from project_step_attempt p " +
                        "where p.run_id=c.run_id)) " +
                        "order by c.accepted_at,c.command_id for update skip locked limit 1",
                (rs, row) -> new Claim(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getInt(5) + 1, UUID.randomUUID().toString()),
                runId == null ? new Object[0] : new Object[]{runId});
        if (ready.isEmpty()) return null;
        Claim claim = ready.getFirst();
        jdbc.update("update run_command set lease_owner=?,lease_until=now()+interval '30 seconds'," +
                        "attempt_count=attempt_count+1 where command_id=?",
                claim.owner(), claim.commandId());
        return claim;
    }

    private String deliverStart(Claim claim) {
        String specJson = jdbc.queryForObject("select spec_json::text from run_request where run_id=?",
                String.class, claim.runId());
        RunSpec spec = json.readValue(specJson, RunSpec.class);
        if (claim.attempt() > 1) {
            var existing = gateway.identity(spec.runId());
            if (existing == null)
                throw new UnknownStartOutcomeException();
            if (!spec.inputSha256().equals(existing.inputSha256()))
                throw new IllegalStateException("Existing workflow input identity mismatch");
        }
        WorkflowGateway.StartReceipt receipt = gateway.start(spec);
        if (receipt == null || !spec.inputSha256().equals(receipt.inputSha256()))
            throw new IllegalStateException("Workflow start identity mismatch");
        if (receipt.outcome() == WorkflowGateway.StartOutcome.ALREADY_EXISTS) {
            var described = gateway.identity(spec.runId());
            if (described == null || !spec.inputSha256().equals(described.inputSha256()))
                throw new IllegalStateException("Existing workflow input identity mismatch");
        }
        return json.writeValueAsString(receipt);
    }

    private <T> String deliver(Claim claim, T command, java.util.function.Function<T, CommandResult> send) {
        CommandResult result = send.apply(command);
        if (result == null || !claim.runId().equals(result.runId()) ||
                !claim.commandId().equals(result.commandId()))
            throw new IllegalStateException("Workflow command identity mismatch");
        return json.writeValueAsString(result);
    }

    private static int backoffSeconds(int attempt) {
        return Math.min(60, 1 << Math.min(attempt, 6));
    }

    private record Claim(String commandId, String runId, String kind, String payloadJson,
            int attempt, String owner) {}

    private static final class UnknownStartOutcomeException extends IllegalStateException {
        private UnknownStartOutcomeException() { super("Prior workflow start has an unknown outcome"); }
    }

    /** A claimed command was durably backed off, so the pump may try another ready row. */
    public static final class ClaimedDeliveryException extends IllegalStateException {
        public ClaimedDeliveryException(RuntimeException cause) { super(cause); }
    }
}
