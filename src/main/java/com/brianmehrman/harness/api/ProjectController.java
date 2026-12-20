package com.brianmehrman.harness.api;

import com.brianmehrman.harness.execution.ResumeCommand;
import com.brianmehrman.harness.project.ProjectCommandService;
import com.brianmehrman.harness.project.ProjectDetailQuery;
import com.brianmehrman.harness.project.ProjectParentStarter;
import com.brianmehrman.harness.project.ProjectPlan;
import com.brianmehrman.harness.project.ProjectPlanCodec;
import com.brianmehrman.harness.project.ProjectStore;
import com.brianmehrman.harness.project.ReviewRequest;
import com.brianmehrman.harness.project.ReviewVerdict;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** Loopback operator commands for durable Projects. */
@RestController
@Profile("api")
public class ProjectController {
    private final ProjectStore store;
    private final ProjectCommandService commands;
    private final ProjectDetailQuery queries;
    private final ProjectParentStarter starter;
    private final ProjectPlanCodec plans = new ProjectPlanCodec();
    private final JsonMapper json = JsonMapper.builder().build();

    public ProjectController(ProjectStore store, ProjectCommandService commands,
            ProjectDetailQuery queries, ProjectParentStarter starter) {
        this.store = store;
        this.commands = commands;
        this.queries = queries;
        this.starter = starter;
    }

    @PostMapping(value = "/api/projects", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> create(@RequestBody String body) {
        Map<String,Object> data = RunController.object(body,
                Set.of("projectId","commandId","goal","specMarkdown","plan"), Set.of("mode"));
        String projectId = RunController.string(data,"projectId");
        ProjectPlan plan = plan(data);
        ProjectStore.Mode mode = data.containsKey("mode")
                ? enumValue(ProjectStore.Mode.class, RunController.string(data,"mode")) : null;
        return result(() -> store.createDraft(new ProjectStore.CreateDraft(projectId,
                RunController.string(data,"commandId"), RunController.string(data,"goal"),
                RunController.string(data,"specMarkdown"), plan, mode)), 201);
    }

    @GetMapping("/api/projects/{projectId}")
    public Object detail(@PathVariable String projectId) {
        try { return queries.detail(projectId); }
        catch (IllegalArgumentException invalid) { throw classify(invalid); }
    }

    @GetMapping("/api/projects")
    public Object list() { return queries.list(); }

    @GetMapping("/api/projects/{projectId}/events")
    public Object events(@PathVariable String projectId, @RequestParam(defaultValue = "0") long after) {
        try { return store.events(projectId, after); }
        catch (IllegalArgumentException invalid) { throw classify(invalid); }
    }

    @GetMapping("/api/projects/{projectId}/diffs/{digest}")
    public ResponseEntity<byte[]> diff(@PathVariable String projectId, @PathVariable String digest) {
        try {
            return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "text/x-diff; charset=utf-8")
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + digest + ".diff\"")
                    .body(queries.diff(projectId,digest));
        } catch (IllegalArgumentException invalid) { throw classify(invalid); }
    }

    @GetMapping("/api/projects/{projectId}/final-diff")
    public ResponseEntity<String> finalDiff(@PathVariable String projectId) {
        try {
            return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "text/x-diff; charset=utf-8")
                    .header("X-Content-Type-Options", "nosniff")
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"project-final.diff\"")
                    .body(queries.finalDiff(projectId));
        } catch (IllegalArgumentException invalid) { throw classify(invalid); }
    }

    @PostMapping(value = "/api/projects/{projectId}/freeze", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> freeze(@PathVariable String projectId, @RequestBody String body) {
        Map<String,Object> data = RunController.object(body, Set.of("commandId","expectedVersion","terms"));
        ProjectStore.ProjectTerms terms = decode(data,"terms",ProjectStore.ProjectTerms.class);
        ResponseEntity<?> response = result(() -> commands.freeze(new ProjectCommandService.Freeze(
                RunController.string(data,"commandId"),projectId,RunController.version(data),terms)), 202);
        try { starter.start(projectId); }
        catch (RuntimeException unavailable) { /* Scheduled reconciliation retries frozen Projects. */ }
        return response;
    }

    @PostMapping(value = "/api/projects/{projectId}/spec", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> reviseSpec(@PathVariable String projectId, @RequestBody String body) {
        Map<String,Object> data = RunController.object(body,
                Set.of("commandId","expectedVersion","specMarkdown"));
        return result(() -> commands.reviseSpec(new ProjectCommandService.SpecRevision(
                RunController.string(data,"commandId"),projectId,RunController.version(data),
                RunController.string(data,"specMarkdown"))), 200);
    }

    @PostMapping(value = "/api/projects/{projectId}/plan", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> revisePlan(@PathVariable String projectId, @RequestBody String body) {
        Map<String,Object> data = RunController.object(body,
                Set.of("commandId","expectedVersion","plan"));
        ProjectPlan plan = plan(data);
        return result(() -> commands.revisePlan(new ProjectCommandService.PlanRevision(
                RunController.string(data,"commandId"),projectId,RunController.version(data),plan)), 200);
    }

    @PostMapping(value = "/api/projects/{projectId}/document-decision",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> decideDocument(@PathVariable String projectId, @RequestBody String body) {
        Map<String,Object> data = RunController.object(body,
                Set.of("commandId","expectedVersion","gate","digest","decision"),Set.of("reason"));
        return result(() -> commands.decideDocument(new ProjectCommandService.DocumentDecision(
                RunController.string(data,"commandId"),projectId,RunController.version(data),
                enumValue(ReviewRequest.Gate.class,RunController.string(data,"gate")),
                RunController.string(data,"digest"),
                enumValue(ReviewVerdict.Decision.class,RunController.string(data,"decision")),
                RunController.optionalString(data,"reason"))), 200);
    }

    @PostMapping(value = "/api/projects/{projectId}/step-decision",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> decideStep(@PathVariable String projectId, @RequestBody String body) {
        Map<String,Object> data = RunController.object(body,
                Set.of("commandId","expectedVersion","planVersion","stepId","attempt",
                        "candidateSha256","decision"), Set.of("reason"));
        return result(() -> commands.decideStep(new ProjectCommandService.StepDecision(
                RunController.string(data,"commandId"),projectId,RunController.version(data),
                integer(data,"planVersion"),RunController.string(data,"stepId"),integer(data,"attempt"),
                RunController.string(data,"candidateSha256"),
                enumValue(ReviewVerdict.Decision.class,RunController.string(data,"decision")),
                RunController.optionalString(data,"reason"))), 200);
    }

    @PostMapping(value = "/api/projects/{projectId}/continue", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> continueBounded(@PathVariable String projectId, @RequestBody String body) {
        Map<String,Object> data = RunController.object(body,
                Set.of("commandId","expectedVersion","guidance","maxAttempts"));
        return result(() -> commands.continueBounded(new ProjectCommandService.Continuation(
                RunController.string(data,"commandId"),projectId,RunController.version(data),
                RunController.string(data,"guidance"),integer(data,"maxAttempts"))), 200);
    }

    @PostMapping(value = "/api/projects/{projectId}/stop", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> stop(@PathVariable String projectId, @RequestBody String body) {
        Map<String,Object> data = RunController.object(body,Set.of("commandId","expectedVersion"));
        return result(() -> commands.stop(new ProjectCommandService.Stop(
                RunController.string(data,"commandId"),projectId,RunController.version(data))), 200);
    }

    @PostMapping(value = "/api/projects/{projectId}/resume-child",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> resumeChild(@PathVariable String projectId, @RequestBody String body) {
        Map<String,Object> data = RunController.object(body,
                Set.of("commandId","expectedVersion","runId","expectedRunVersion"),
                Set.of("extraTurns","extraToolCalls","extraMinutes","extraCostMicros","hint"));
        return result(() -> commands.resumeChild(new ProjectCommandService.ChildResume(
                projectId,RunController.version(data),RunController.string(data,"runId"),
                new ResumeCommand(RunController.string(data,"commandId"),
                        positiveVersion(data,"expectedRunVersion"),RunController.count(data,"extraTurns"),
                        RunController.count(data,"extraToolCalls"),RunController.count(data,"extraMinutes"),
                        RunController.optionalString(data,"hint"),
                        data.containsKey("extraCostMicros") ?
                                RunController.optionalLong(data,"extraCostMicros") : 0L))), 202);
    }

    private ProjectPlan plan(Map<String,Object> data) {
        try { return plans.decode(json.writeValueAsString(data.get("plan"))); }
        catch (RuntimeException invalid) { throw new RunController.BadInput("Invalid plan"); }
    }

    private <T> T decode(Map<String,Object> data, String field, Class<T> type) {
        try { return json.readValue(json.writeValueAsString(data.get(field)),type); }
        catch (RuntimeException invalid) { throw new RunController.BadInput("Invalid " + field); }
    }

    private static int integer(Map<String,Object> data,String field) {
        if (!(data.get(field) instanceof Integer value)) throw new RunController.BadInput("Invalid " + field);
        return value;
    }

    private static long positiveVersion(Map<String,Object> data,String field) {
        Object raw = data.get(field);
        if (!(raw instanceof Integer || raw instanceof Long) || ((Number)raw).longValue() < 1)
            throw new RunController.BadInput("Invalid " + field);
        return ((Number)raw).longValue();
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type,String value) {
        try { return Enum.valueOf(type,value); }
        catch (IllegalArgumentException invalid) { throw new RunController.BadInput("Invalid " + type.getSimpleName()); }
    }

    private ResponseEntity<?> result(Supplier<ProjectStore.Detail> command,int status) {
        try { return ResponseEntity.status(status).body(command.get()); }
        catch (IllegalArgumentException invalid) { throw classify(invalid); }
    }

    private static RuntimeException classify(IllegalArgumentException invalid) {
        String message = invalid.getMessage() == null ? "Invalid Project request" : invalid.getMessage();
        if (message.startsWith("Unknown Project")) return new RunController.Missing(message);
        if (message.contains("stale") || message.contains("reused with different input") ||
                message.contains("ineligible") || message.contains("not awaiting") ||
                message.startsWith("Bounded continuation requires") ||
                message.startsWith("Unresolved child stop") ||
                message.startsWith("Active Project child"))
            return new RunController.Conflict(message);
        return new RunController.BadInput(message);
    }
}
