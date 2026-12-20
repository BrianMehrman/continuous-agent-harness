package com.brianmehrman.harness.api;

import static org.junit.jupiter.api.Assertions.*;

import com.brianmehrman.harness.execution.Limits;
import com.brianmehrman.harness.model.OllamaProfile;
import com.brianmehrman.harness.model.ProfileRevisionStore;
import com.brianmehrman.harness.project.ProjectParentStarter;
import com.brianmehrman.harness.project.ProjectPlan;
import com.brianmehrman.harness.runs.BlobStore;
import com.brianmehrman.harness.workspace.SnapshotHasher;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.type.TypeReference;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "harness.api.dispatch-enabled=false")
@ActiveProfiles("api")
class ProjectApiIT {
    @LocalServerPort int port;
    @Autowired ProfileRevisionStore profiles;
    @Autowired JdbcTemplate jdbc;
    @Autowired BlobStore blobs;
    @MockitoBean ProjectParentStarter starter;
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test void defaultModeFreezeAndReloadExposeDurableProject() throws Exception {
        String id = id();
        String profile = profile();
        String create = createBody(id, null);
        var created = request("POST", "/api/projects", create);
        assertEquals(201, created.statusCode());
        JsonNode draft = json.readTree(created.body());
        assertEquals("AGENT", draft.path("mode").asText());
        assertEquals("DRAFT", draft.path("status").asText());
        JsonNode listed = json.readTree(request("GET", "/api/projects", null).body());
        assertTrue(listed.findValues("projectId").stream().anyMatch(value -> id.equals(value.asText())));
        assertEquals(201, request("POST", "/api/projects", create).statusCode());
        assertEquals(409, request("POST", "/api/projects",
                create.replace("Change README", "Change another file")).statusCode());
        String freeze = json.writeValueAsString(Map.of("commandId", "freeze-" + id,
                "expectedVersion", draft.path("version").asLong(), "terms", terms(profile)));
        assertEquals(202, request("POST", "/api/projects/" + id + "/freeze", freeze).statusCode());
        JsonNode detail = json.readTree(request("GET", "/api/projects/" + id, null).body());
        assertEquals(409, request("POST", "/api/projects/" + id + "/resume-child",
                json.writeValueAsString(Map.of("commandId","resume-" + id,
                        "expectedVersion",detail.path("project").path("version").asLong(),
                        "runId","run-unknown","expectedRunVersion",1,
                        "extraTurns",1))).statusCode());
        assertEquals("WAITING_FOR_SPEC_REVIEW", detail.path("project").path("status").asText());
        assertEquals("AGENT", detail.path("project").path("mode").asText());
        assertEquals(profile, detail.path("project").path("terms").path("reviewer")
                .path("profileRevision").asText());
        assertEquals(1, detail.path("specs").size());
        assertEquals(1, detail.path("plans").size());
        assertEquals(0, detail.path("reviews").size());
        assertTrue(detail.path("projection").path("acceptedSha256").asText().matches("[0-9a-f]{64}"));
        assertFalse(detail.path("projection").path("parentStarted").asBoolean());
        assertEquals(2, json.readTree(request("GET", "/api/projects/" + id +
                "/events?after=0", null).body()).size());
        assertEquals(202, request("POST", "/api/projects/" + id + "/freeze", freeze).statusCode());
    }

    @Test void humanDecisionsRevisionStaleConflictAndStop() throws Exception {
        String id = id();
        String profile = profile();
        JsonNode draft = json.readTree(request("POST", "/api/projects", createBody(id, "HUMAN")).body());
        JsonNode frozen = json.readTree(request("POST", "/api/projects/" + id + "/freeze",
                json.writeValueAsString(Map.of("commandId", "freeze-" + id,
                        "expectedVersion", draft.path("version").asLong(), "terms", terms(profile)))).body());
        String spec = frozen.path("specSha256").asText();
        JsonNode approvedSpec = json.readTree(request("POST", "/api/projects/" + id + "/document-decision",
                decision(id,"spec-" + id,frozen.path("version").asLong(),"SPEC",spec,"APPROVE",null)).body());
        String rejected = decision(id,"plan-reject-" + id,approvedSpec.path("version").asLong(),
                "PLAN",approvedSpec.path("planSha256").asText(),"REVISE","Missing detail");
        JsonNode stopped = json.readTree(request("POST", "/api/projects/" + id +
                "/document-decision", rejected).body());
        assertEquals("NEEDS_OPERATOR", stopped.path("status").asText());
        assertEquals(409, request("POST", "/api/projects/" + id + "/continue",
                json.writeValueAsString(Map.of("commandId","continue-" + id,
                        "expectedVersion",stopped.path("version").asLong(),
                        "guidance","Try again","maxAttempts",1))).statusCode());
        ProjectPlan revised = plan(id,2,spec);
        String revision = json.writeValueAsString(Map.of("commandId","revise-" + id,
                "expectedVersion",stopped.path("version").asLong(),"plan",revised));
        JsonNode next = json.readTree(request("POST", "/api/projects/" + id + "/plan", revision).body());
        assertEquals("WAITING_FOR_PLAN_REVIEW", next.path("status").asText());
        assertEquals(2, next.path("planVersion").asInt());
        assertEquals(409, request("POST", "/api/projects/" + id + "/plan",
                revision.replace("revise-" + id,"stale-" + id)).statusCode());
        assertEquals(2, json.readTree(request("GET", "/api/projects/" + id, null).body())
                .path("plans").size());
        JsonNode stoppedProject = json.readTree(request("POST", "/api/projects/" + id + "/stop",
                json.writeValueAsString(Map.of("commandId","stop-" + id,
                        "expectedVersion",next.path("version").asLong()))).body());
        assertEquals("STOP_REQUESTED", stoppedProject.path("status").asText());
        assertEquals(404, request("GET", "/api/projects/missing-project", null).statusCode());
    }

    @Test void diffDownloadIsProjectScoped() throws Exception {
        String id = id();
        JsonNode draft = json.readTree(request("POST", "/api/projects", createBody(id, null)).body());
        byte[] content = "diff --git a/README.md b/README.md\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String digest = blobs.put("text/x-diff; charset=utf-8", content);
        jdbc.update("insert into project_step_attempt(project_id,plan_version,step_id,attempt," +
                        "input_sha256,seed_sha256,status,diff_blob_id) values (?,1,'first',1,?,?,?,?)",
                id, "b".repeat(64), draft.path("seedSha256").asText(), "REVISE", digest);
        JsonNode detail = json.readTree(request("GET", "/api/projects/" + id,null).body());
        assertEquals(digest,detail.path("attempts").get(0).path("diffBlobId").asText());
        Map<String,String> source = json.readValue(jdbc.queryForObject(
                "select files_json::text from workspace_snapshot where sha256=?", String.class,
                draft.path("seedSha256").asText()), new TypeReference<>() {});
        Map<String,String> changed = new HashMap<>(source);
        changed.put("README.md", "# Changed by Project\n");
        String accepted = SnapshotHasher.snapshot(changed);
        jdbc.update("insert into workspace_snapshot(sha256,files_json,byte_count,file_count) " +
                        "values (?,?::jsonb,?,?) on conflict do nothing", accepted,
                json.writeValueAsString(changed), changed.values().stream().mapToInt(String::length).sum(),
                changed.size());
        jdbc.update("update project_record set accepted_sha256=? where project_id=?", accepted,id);
        assertTrue(request("GET", "/api/projects/" + id + "/final-diff",null)
                .body().contains("diff --git a/README.md b/README.md"));
        assertEquals(new String(content,java.nio.charset.StandardCharsets.UTF_8),
                request("GET", "/api/projects/" + id + "/diffs/" + digest,null).body());
        assertEquals(404, request("GET", "/api/projects/" + id + "/diffs/" + "f".repeat(64),null).statusCode());
        String other = id();
        request("POST", "/api/projects", createBody(other,null));
        assertEquals(404, request("GET", "/api/projects/" + other + "/diffs/" + digest,null).statusCode());
    }

    @Test void boundedHardStopResolutionRequiresExactVersion() throws Exception {
        String id = id();
        String profile = profile();
        JsonNode draft = json.readTree(request("POST", "/api/projects", createBody(id,null)).body());
        JsonNode frozen = json.readTree(request("POST", "/api/projects/" + id + "/freeze",
                json.writeValueAsString(Map.of("commandId","freeze-" + id,
                        "expectedVersion",draft.path("version").asLong(),
                        "terms",terms(profile)))).body());
        jdbc.update("update project_projection set status='NEEDS_OPERATOR'," +
                "needs_operator_reason='THREE_REJECTED_ATTEMPTS',current_step_id='first'," +
                "current_attempt=3 where project_id=?",id);
        String stale = json.writeValueAsString(Map.of("commandId","stale-" + id,
                "expectedVersion",frozen.path("version").asLong()-1,
                "guidance","Check the failed criterion","maxAttempts",2));
        assertEquals(409,request("POST","/api/projects/" + id + "/continue",stale).statusCode());
        String valid = json.writeValueAsString(Map.of("commandId","continue-" + id,
                "expectedVersion",frozen.path("version").asLong(),
                "guidance","Check the failed criterion","maxAttempts",2));
        JsonNode resumed = json.readTree(request("POST","/api/projects/" + id +
                "/continue",valid).body());
        assertEquals("RESUME_REQUESTED",resumed.path("status").asText());
        assertEquals(200,request("POST","/api/projects/" + id + "/continue",valid).statusCode());
        assertEquals("5",jdbc.queryForObject("select payload_json->>'throughAttempt' from project_event " +
                "where project_id=? and type='CONTINUATION_AUTHORIZED'",String.class,id));
    }

    @Test void olderHumanGateRemainsInActionListAfterOneHundredNewerProjects() throws Exception {
        String id = id();
        String profile = profile();
        JsonNode draft = json.readTree(request("POST", "/api/projects", createBody(id,"HUMAN")).body());
        request("POST", "/api/projects/" + id + "/freeze", json.writeValueAsString(Map.of(
                "commandId","freeze-" + id,"expectedVersion",draft.path("version").asLong(),
                "terms",terms(profile))));
        jdbc.update("update project_projection set updated_at=now()-interval '2 days' where project_id=?",id);
        String prefix = "recent-list-" + UUID.randomUUID() + "-";
        try {
            jdbc.update("insert into project_record(project_id,creation_command_id,creation_sha256," +
                            "goal,base_commit,seed_sha256,mode,accepted_sha256) " +
                            "select ? || n, ? || n,p.creation_sha256,p.goal,p.base_commit,p.seed_sha256," +
                            "'AGENT',p.accepted_sha256 from project_record p " +
                            "cross join generate_series(1,101) n where p.project_id=?",prefix,
                    "create-" + prefix,id);
            jdbc.update("insert into project_projection(project_id,status) " +
                    "select project_id,'DRAFT' from project_record where project_id like ?",prefix + "%");
            JsonNode listed = json.readTree(request("GET", "/api/projects",null).body());
            assertTrue(listed.findValues("projectId").stream().anyMatch(value -> id.equals(value.asText())));
        } finally {
            jdbc.update("delete from project_projection where project_id like ?",prefix + "%");
            jdbc.update("delete from project_record where project_id like ?",prefix + "%");
        }
    }

    private String id() { return "api-project-" + UUID.randomUUID(); }

    private String profile() {
        String id = "api-profile-" + UUID.randomUUID();
        profiles.save(new OllamaProfile(id,"ollama","http://127.0.0.1:11434","fixture-local",
                "a".repeat(64),8192,1024,0,true,null));
        return id;
    }

    private Map<String,Object> terms(String profile) {
        Map<String,Object> role = Map.of("profileRevision",profile,"allowRemote",false,
                "costBufferPercent",10);
        return Map.of("developer",role,"reviewer",role);
    }

    private ProjectPlan plan(String id,int version,String specSha) {
        return new ProjectPlan(1,id,version,specSha,List.of(new ProjectPlan.Step("first",
                "Change README",List.of("README changed"),5,List.of("README.md"),
                ProjectPlan.Check.TEST,Limits.codingDefaults(),
                new ProjectPlan.ModelOptions(null,false,null,10))));
    }

    private String createBody(String id,String mode) {
        String spec = "# Project spec\n";
        var body = new java.util.LinkedHashMap<String,Object>();
        body.put("projectId",id);
        body.put("commandId","create-" + id);
        body.put("goal","Change README");
        body.put("specMarkdown",spec);
        body.put("plan",plan(id,1,SnapshotHasher.content(spec)));
        if (mode != null) body.put("mode",mode);
        return json.writeValueAsString(body);
    }

    private String decision(String id,String commandId,long version,String gate,String digest,
            String choice,String reason) {
        var body = new java.util.LinkedHashMap<String,Object>();
        body.put("commandId",commandId);
        body.put("expectedVersion",version);
        body.put("gate",gate);
        body.put("digest",digest);
        body.put("decision",choice);
        if (reason != null) body.put("reason",reason);
        return json.writeValueAsString(body);
    }

    private HttpResponse<String> request(String method,String path,String body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (body == null) builder.GET();
        else builder.header("Content-Type","application/json")
                .method(method,HttpRequest.BodyPublishers.ofString(body));
        return http.send(builder.build(),HttpResponse.BodyHandlers.ofString());
    }
}
