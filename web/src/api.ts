export type WorkSummary = { workId: string; title: string; baseCommit: string; profileRevision: string; status: string; version: number; deliveryStatus: string; createdAt: string; updatedAt: string; startedAt: string | null; position: number };
export type Cost = { spentMicros: number; estimatedMicros: number; effectiveLimitMicros: number | null; limitMicros: number | null; bufferPercent: number };
export type Pause = { reason: string; signal?: string | null; sinceTurn?: number | null; evidence: string[]; note?: string | null; turnsUsed: number; turnsGranted: number; toolCallsUsed?: number; toolCallsGranted?: number; activeMillisUsed?: number; activeMillisGranted?: number; cost?: (Cost & { nextCallWorstCaseMicros: number }) | null; waitUntil?: string | null; summary: string };
export type Resume = { commandId: string; extraTurns: number; extraToolCalls: number; extraMinutes: number; extraCostMicros?: number; hint: string | null; summary: string };
export type WorkList = { active: WorkSummary | null; benchmarkActive: { runId: string; status: string; startedAt: string; updatedAt: string } | null; queue: WorkSummary[]; history: WorkSummary[]; paused: WorkSummary[]; pausedRuns: { runId: string; status: string; updatedAt: string }[] };
export type WorkDetail = { workId: string; title: string; instructions: string; baseCommit: string; seedSnapshotSha256: string; finalSnapshotSha256: string | null; profileRevision: string; role: string | null; model: string | null; cost: Cost | null; status: string; version: number; stale: boolean; lastSequence: number; reviewBlobId: string | null; modelSummary: string | null; deliveryStatus: 'ACCEPTED' | 'DELIVERED'; cancellations: {commandId: string; deliveryStatus: string; applicationOutcome: string}[]; checks: {invocationId: string; operation: string; snapshotSha256: string; status: string; exitCode: number | null; uncertain: boolean; logBlobId: string | null; forFinalSnapshot: boolean}[]; pause: Pause | null; resumes: Resume[]; nudges: number; label: 'assisted' | 'extended' | null };
export type RunDetail = { projection: { runId: string; version: number; status: string; snapshotSha256: string; lastSequence: number; stale: boolean; updatedAt: string; terminalResultBlobId: string | null }; role: string | null; model: string | null; cost: Cost | null; commands: { commandId: string; kind: string; deliveryStatus: string; applicationOutcome: unknown; lastErrorCode: string | null }[]; pause: Pause | null; resumes: Resume[]; nudges: number; label: 'assisted' | 'extended' | null };
export type ResumeBody = { commandId: string; expectedVersion: number; extraTurns: number; extraToolCalls: number; extraMinutes: number; extraCostMicros?: number; hint?: string };
export type WorkEvent = { sequence: number; type: string; stage: string; summary: string; artifactDigest: string | null };
export type Profile = { id: string; modelTag: string | null; fullDigest: string | null; modelName: string; remote: boolean; boundToDeveloper: boolean; toolRoundTripVerified: boolean };
export type ProjectMode = 'AGENT' | 'HUMAN';
export type ProjectSummary = { projectId: string; goal: string; mode: ProjectMode; status: string; version: number; planVersion: number; currentStepId: string | null; currentAttempt: number | null; needsOperatorReason: string | null; updatedAt: string };
export type ProjectDocument = { version: number; sha256: string; content: string };
export type ProjectFinding = { criterion: string; evidenceSha256: string; explanation: string };
export type ProjectReview = { invocationId: string; gate: 'SPEC' | 'PLAN' | 'STEP'; planVersion: number | null; stepId: string | null; developerAttempt: number | null; retry: number; inputSha256: string; profileRevision: string; status: string; requestBlobId: string; responseBlobId: string | null; decision: 'APPROVE' | 'REVISE' | null; verdict: { findings: ProjectFinding[] } | null };
export type ProjectAttempt = { planVersion: number; stepId: string; attempt: number; runId: string | null; runVersion: number | null; status: string; seedSha256: string; candidateSha256: string | null; checkInvocationId: string | null; checkOperation: string | null; checkSnapshotSha256: string | null; checkStatus: string | null; checkUncertain: boolean; checkResult: { status?: string; exitCode?: number; uncertain?: boolean; logBlobId?: string } | null; diffBlobId: string | null; reviewInvocationId: string | null };
export type ProjectPlanStep = { id: string; goal: string; criteria: string[]; allowedPaths: string[]; requiredCheck: 'BUILD' | 'TEST' };
export type ProjectPlan = { schemaVersion: number; projectId: string; version: number; specSha256: string; steps: ProjectPlanStep[] };
export type ProjectDetail = { project: { projectId: string; goal: string; baseCommit: string; seedSha256: string; mode: ProjectMode; version: number; specVersion: number; planVersion: number; specSha256: string; planSha256: string; planEligible: boolean; frozen: boolean; terms: { developer: {profileRevision: string}; reviewer: {profileRevision: string} } | null; status: string }; projection: { status: string; currentStepId: string | null; currentAttempt: number | null; needsOperatorReason: string | null; acceptedSha256: string; parentStarted: boolean }; specs: ProjectDocument[]; plans: ProjectDocument[]; attempts: ProjectAttempt[]; reviews: ProjectReview[] };
export type ProjectEvent = { sequence: number; type: string; payloadJson: string };

export class ApiError extends Error { constructor(message: string, readonly status: number) { super(message); } }

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(path, { ...init, headers: { 'Content-Type': 'application/json', ...init?.headers } });
  if (!response.ok) {
    let message = `${response.status} ${response.statusText}`;
    try { const body = await response.json(); message = body.error ?? body.message ?? body.detail ?? message; } catch { /* no JSON body */ }
    throw new ApiError(message, response.status);
  }
  return response.json() as Promise<T>;
}

export const api = {
  list: () => request<WorkList>('/api/work'),
  base: () => request<{commitSha: string; snapshotSha256: string}>('/api/work/base'),
  detail: (id: string) => request<WorkDetail>(`/api/work/${encodeURIComponent(id)}`),
  profiles: () => request<Profile[]>('/api/profiles'),
  probe: (modelTag: string) => request<Profile>('/api/profiles/probe', { method: 'POST', body: JSON.stringify({ modelTag }) }),
  create: (body: { commandId: string; title: string; instructions: string; role: string; profileRevision?: string; allowRemote?: boolean; costLimitMicros?: number; costBufferPercent?: number }) => request<{workId: string}>('/api/work', { method: 'POST', body: JSON.stringify(body) }),
  cancel: (id: string, commandId: string, expectedVersion: number) => request<unknown>(`/api/work/${encodeURIComponent(id)}/cancel`, { method: 'POST', body: JSON.stringify({ commandId, expectedVersion }) }),
  resume: (id: string, body: ResumeBody) => request<unknown>(`/api/work/${encodeURIComponent(id)}/resume`, { method: 'POST', body: JSON.stringify(body) }),
  stop: (id: string, commandId: string, expectedVersion: number) => request<unknown>(`/api/work/${encodeURIComponent(id)}/stop`, { method: 'POST', body: JSON.stringify({ commandId, expectedVersion }) }),
  run: (id: string) => request<RunDetail>(`/api/runs/${encodeURIComponent(id)}`),
  resumeRun: (id: string, body: ResumeBody) => request<unknown>(`/api/runs/${encodeURIComponent(id)}/resume`, { method: 'POST', body: JSON.stringify(body) }),
  stopRun: (id: string, commandId: string, expectedVersion: number) => request<unknown>(`/api/runs/${encodeURIComponent(id)}/stop`, { method: 'POST', body: JSON.stringify({ commandId, expectedVersion }) }),
  events: (id: string, after: number) => request<WorkEvent[]>(`/api/work/${encodeURIComponent(id)}/events?after=${after}`),
  projects: () => request<ProjectSummary[]>('/api/projects'),
  project: (id: string) => request<ProjectDetail>(`/api/projects/${encodeURIComponent(id)}`),
  projectEvents: (id: string, after: number) => request<ProjectEvent[]>(`/api/projects/${encodeURIComponent(id)}/events?after=${after}`),
  projectCommand: (id: string, route: string, body: object) => request<unknown>(`/api/projects/${encodeURIComponent(id)}/${route}`, { method: 'POST', body: JSON.stringify(body) }),
  projectDiffUrl: (id: string, digest: string) => `/api/projects/${encodeURIComponent(id)}/diffs/${encodeURIComponent(digest)}`,
  projectFinalDiffUrl: (id: string) => `/api/projects/${encodeURIComponent(id)}/final-diff`,
};
