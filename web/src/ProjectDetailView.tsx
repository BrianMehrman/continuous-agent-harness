import { useEffect, useState } from 'react';
import { api, type ProjectAttempt, type ProjectDetail, type ProjectEvent } from './api';
import { pendingHumanAttempt, projectAction, projectGraph, projectReadyMessage, recurringFindings, reviewForAttempt } from './project-detail';
import { dollarsToMicros } from './run-detail';

const short = (value: string | null) => value ? value.slice(0, 12) : 'pending';
const label = (value: string) => value.replaceAll('_', ' ').toLowerCase();

function AttemptEvidence({ detail, attempt }: { detail: ProjectDetail; attempt: ProjectAttempt }) {
  const review = reviewForAttempt(detail, attempt);
  return <li className="project-attempt">
    <div className="attempt-heading"><strong>Attempt {attempt.attempt}</strong><span className="status-pill">{label(attempt.status)}</span></div>
    <dl><dt>Child run</dt><dd>{attempt.runId ?? 'not started'}</dd><dt>Seed</dt><dd title={attempt.seedSha256}>{short(attempt.seedSha256)}</dd><dt>Candidate</dt><dd title={attempt.candidateSha256 ?? ''}>{short(attempt.candidateSha256)}</dd></dl>
    {attempt.diffBlobId && <a href={api.projectDiffUrl(detail.project.projectId, attempt.diffBlobId)} className="project-link">Download diff ↗</a>}
    {attempt.checkInvocationId && <div className="receipt"><strong>Host check</strong> · {attempt.checkOperation ?? 'check'} · {attempt.checkStatus ?? 'result pending'} · receipt {attempt.checkInvocationId}{attempt.checkResult?.exitCode !== undefined ? ` · exit ${attempt.checkResult.exitCode}` : ''}{attempt.checkUncertain ? ' · uncertain' : ''}{attempt.checkSnapshotSha256 && <> · snapshot <code title={attempt.checkSnapshotSha256}>{short(attempt.checkSnapshotSha256)}</code></>}</div>}
    {review && <div className="receipt"><strong>Independent review</strong> · {review.profileRevision} · {review.decision ? label(review.decision) : label(review.status)}
      {(review.verdict?.findings ?? []).length > 0 && <ul className="finding-list">{review.verdict!.findings.map((finding, index) => <li key={`${review.invocationId}-${index}`}><strong>{finding.criterion}</strong> · {finding.explanation} <code title={finding.evidenceSha256}>{short(finding.evidenceSha256)}</code></li>)}</ul>}
    </div>}
  </li>;
}

export default function ProjectDetailView({ detail, events, busy, onCommand, onClose }: {
  detail: ProjectDetail; events: ProjectEvent[]; busy: boolean;
  onCommand: (route: string, body: Record<string, unknown>) => Promise<boolean>;
  onClose: () => void;
}) {
  const project = detail.project;
  const action = projectAction(detail);
  const graph = projectGraph(detail);
  const pending = pendingHumanAttempt(detail);
  const activeChild = detail.attempts.some(attempt => ['STARTING','STARTED','STOPPING'].includes(attempt.status));
  const canRevise = project.status === 'DRAFT' || action === 'HARD_STOP' && !activeChild &&
    !['PARENT_ACTIVITY_FAILED'].includes(detail.projection.needsOperatorReason ?? '') &&
    !(detail.projection.needsOperatorReason ?? '').startsWith('STOP_CHILD_');
  const [reason, setReason] = useState('');
  const [specEdit, setSpecEdit] = useState(detail.specs.at(-1)?.content ?? '');
  const [planEdit, setPlanEdit] = useState(detail.plans.at(-1)?.content ?? '');
  const [guidance, setGuidance] = useState('');
  const [maxAttempts, setMaxAttempts] = useState(1);
  const [resume, setResume] = useState({ turns: 20, tools: 50, minutes: 15, cost: '', hint: '' });
  useEffect(() => setSpecEdit(detail.specs.at(-1)?.content ?? ''), [project.projectId, project.specVersion]);
  useEffect(() => setPlanEdit(detail.plans.at(-1)?.content ?? ''), [project.projectId, project.planVersion]);

  const decide = async (decision: 'APPROVE' | 'REVISE') => {
    if (decision === 'REVISE' && !reason.trim()) return;
    if (action === 'SPEC' || action === 'PLAN') {
      await onCommand('document-decision', { gate: action, digest: action === 'SPEC' ? project.specSha256 : project.planSha256,
        decision, ...(decision === 'REVISE' ? { reason: reason.trim() } : {}) });
    } else if (action === 'STEP' && pending?.candidateSha256) {
      await onCommand('step-decision', { planVersion: pending.planVersion, stepId: pending.stepId,
        attempt: pending.attempt, candidateSha256: pending.candidateSha256, decision,
        ...(decision === 'REVISE' ? { reason: reason.trim() } : {}) });
    }
  };
  const reviseSpec = async () => { if (await onCommand('spec', { specMarkdown: specEdit })) setReason(''); };
  const revisePlan = async () => {
    let plan: unknown;
    try { plan = JSON.parse(planEdit); }
    catch { return; }
    if (await onCommand('plan', { plan })) setReason('');
  };
  const paused = project.status === 'PAUSED' ? detail.attempts.find(attempt => attempt.runId && attempt.runVersion !== null && attempt.status === 'STARTED') : null;
  const resumeChild = async () => {
    if (!paused?.runId || paused.runVersion === null) return;
    const cost = resume.cost.trim();
    const extraCostMicros = cost ? dollarsToMicros(cost) : undefined;
    if (cost && extraCostMicros === null) return;
    await onCommand('resume-child', { runId: paused.runId, expectedRunVersion: paused.runVersion,
      extraTurns: resume.turns, extraToolCalls: resume.tools, extraMinutes: resume.minutes,
      ...(extraCostMicros !== undefined ? { extraCostMicros } : {}), ...(resume.hint.trim() ? { hint: resume.hint.trim() } : {}) });
  };

  return <section className="project-view" aria-label="Project detail">
    <div className="project-top"><button className="secondary project-back" onClick={onClose}>← Work queue</button><span className="eyebrow">PROJECT / {project.projectId}</span></div>
    <div className="project-heading"><div><h1>{project.goal}</h1><p>Durable Project · {project.mode === 'AGENT' ? 'Independent agent review' : 'Human review'}</p></div><span className="status-pill">{label(project.status)}</span></div>
    {action && <div className="alert project-notice" role="status"><strong>Operator action required.</strong> {action === 'HARD_STOP' ? `The Project is paused: ${label(detail.projection.needsOperatorReason ?? 'investigation required')}.` : `Review the exact ${action.toLowerCase()} candidate below.`}</div>}
    {project.status === 'PAUSED' && <div className="alert project-notice" role="status"><strong>Operator action required.</strong> The developer child is paused; review its limits and resume or stop the Project.</div>}
    {projectReadyMessage(detail) && <div className="project-ready" role="status">{projectReadyMessage(detail)}</div>}
    <a className="project-final-link" href={api.projectFinalDiffUrl(project.projectId)}>{project.status === 'READY_FOR_REVIEW' ? 'Download final diff ↗' : 'Download current accepted diff ↗'}</a>
    <div className="project-metadata panel"><dl><dt>Spec digest</dt><dd title={project.specSha256}>{project.specSha256}</dd><dt>Plan digest</dt><dd title={project.planSha256}>{project.planSha256}</dd><dt>Plan version</dt><dd>{project.planVersion}</dd><dt>Base commit</dt><dd>{project.baseCommit}</dd><dt>Accepted snapshot</dt><dd title={detail.projection.acceptedSha256}>{detail.projection.acceptedSha256}</dd><dt>Current step</dt><dd>{detail.projection.currentStepId ?? 'none'}{detail.projection.currentAttempt ? ` · attempt ${detail.projection.currentAttempt}` : ''}</dd><dt>Parent start</dt><dd>{detail.projection.parentStarted ? 'acknowledged' : 'pending'}</dd><dt>Reviewer profile</dt><dd>{project.terms?.reviewer.profileRevision ?? 'terms not frozen'}</dd></dl></div>
    <div className="project-columns"><div className="project-main">
      <section className="panel"><div className="panel-heading"><h2>Plan and attempts</h2><span>{graph.length} STEPS</span></div>
        <ol className="project-steps">{graph.map(({ planVersion, step, attempts }) => <li key={`${planVersion}:${step.id}`} className="project-step">
          <div className="project-step-heading"><strong>{step.id} · {step.goal}</strong><span>plan v{planVersion}</span></div>
          <p className="instructions">Criteria: {step.criteria.join(' · ')}</p><p className="instructions">Allowed paths: {step.allowedPaths.join(', ')} · required host check: {step.requiredCheck}</p>
          {attempts.length ? <ol className="project-attempts">{attempts.map(attempt => <AttemptEvidence key={attempt.attempt} detail={detail} attempt={attempt} />)}</ol> : <p className="empty">No developer attempt yet.</p>}
        </li>)}</ol>
      </section>
      <section className="panel"><div className="panel-heading"><h2>Review decisions</h2><span>{detail.reviews.length} AGENT RECORDS</span></div>
        {detail.reviews.length ? <ol className="project-reviews">{detail.reviews.map(review => <li key={review.invocationId}><strong>{review.gate.toLowerCase()} · {review.decision ? label(review.decision) : label(review.status)}</strong><p>Reviewer {review.profileRevision} · request <code title={review.inputSha256}>{short(review.inputSha256)}</code>{review.stepId ? ` · ${review.stepId} attempt ${review.developerAttempt}` : ''}</p>{(review.verdict?.findings ?? []).map((finding, index) => <p key={index}>{finding.criterion}: {finding.explanation}</p>)}</li>)}</ol> : <p className="empty">No independent reviewer decision recorded yet.</p>}
        {events.length > 0 && <><h4>Durable activity</h4><ol className="events">{events.map(event => <li key={event.sequence}><span>{event.sequence}</span>{label(event.type)}</li>)}</ol></>}
      </section>
    </div><aside className="project-actions">
      {action === 'HARD_STOP' && <section className="panel"><div className="panel-heading"><h2>Investigate hard stop</h2><span>HUMAN</span></div>
        <p className="instructions">Original requirements</p><pre className="project-document">{detail.specs[0]?.content ?? 'Unavailable'}</pre>
        <p className="instructions">Review all attempts, diffs, host check receipts, and reviewer findings before continuing.</p>
        {recurringFindings(detail).length > 0 && <><h4>Recurring reviewer findings</h4><ul className="finding-list">{recurringFindings(detail).map(item => <li key={`${item.criterion}:${item.explanation}`}>{item.criterion}: {item.explanation} · {item.count} times</li>)}</ul></>}
        <p className="instructions">{detail.projection.needsOperatorReason === 'THREE_REJECTED_ATTEMPTS' ? 'Recommendation: compare repeated findings with the original criteria. Revise the plan or authorize a small, guided continuation.' : 'Recommendation: investigate the child or reviewer outcome. Stop the Project if its state cannot be reconciled.'}</p>
        {detail.projection.needsOperatorReason === 'THREE_REJECTED_ATTEMPTS' && <form onSubmit={event => { event.preventDefault(); void onCommand('continue', { guidance: guidance.trim(), maxAttempts }); }}><label>Guidance for the next attempt<textarea required maxLength={4000} value={guidance} onChange={event => setGuidance(event.target.value)} /></label><label>Additional attempts (1–3)<input type="number" min={1} max={3} value={maxAttempts} onChange={event => setMaxAttempts(Number(event.target.value))} /></label><button className="primary" disabled={busy || !guidance.trim()}>Authorize bounded continuation</button></form>}
      </section>}
      {(action === 'SPEC' || action === 'PLAN' || action === 'STEP') && <section className="panel"><div className="panel-heading"><h2>Human review</h2><span>EXACT DIGEST</span></div>
        <p className="instructions">{action === 'STEP' ? `Candidate ${pending?.candidateSha256 ?? 'unavailable'}` : `${action} ${action === 'SPEC' ? project.specSha256 : project.planSha256}`}</p>
        {action === 'SPEC' && <pre className="project-document">{detail.specs.at(-1)?.content}</pre>}
        {action === 'PLAN' && <pre className="project-document">{detail.plans.at(-1)?.content}</pre>}
        <label>Rejection reason<textarea maxLength={4000} value={reason} onChange={event => setReason(event.target.value)} placeholder="Required when requesting revision" /></label>
        <div className="project-buttons"><button className="primary" disabled={busy || action === 'STEP' && !pending?.candidateSha256} onClick={() => void decide('APPROVE')}>Approve exact candidate</button><button className="secondary" disabled={busy || !reason.trim() || action === 'STEP' && !pending?.candidateSha256} onClick={() => void decide('REVISE')}>Request revision</button></div>
      </section>}
      {project.status === 'PAUSED' && paused && <section className="panel"><div className="panel-heading"><h2>Paused child</h2><span>OPERATOR</span></div><p className="instructions">{paused.runId} · child version {paused.runVersion}</p><form onSubmit={event => { event.preventDefault(); void resumeChild(); }}><label>Extra turns<input type="number" min={0} max={40} value={resume.turns} onChange={event => setResume({ ...resume, turns: Number(event.target.value) })} /></label><label>Extra tool calls<input type="number" min={0} max={100} value={resume.tools} onChange={event => setResume({ ...resume, tools: Number(event.target.value) })} /></label><label>Extra minutes<input type="number" min={0} max={30} value={resume.minutes} onChange={event => setResume({ ...resume, minutes: Number(event.target.value) })} /></label><label>Extra budget ($)<input value={resume.cost} onChange={event => setResume({ ...resume, cost: event.target.value })} placeholder="optional" /></label><label>Hint<textarea maxLength={2000} value={resume.hint} onChange={event => setResume({ ...resume, hint: event.target.value })} /></label><button className="primary" disabled={busy}>Resume child</button></form></section>}
      {canRevise && <section className="panel"><div className="panel-heading"><h2>Revise documents</h2><span>VERSIONED</span></div><p className="instructions">Changing the spec or plan creates a new version. Set the plan's next version and current spec digest before submitting.</p><label>Spec Markdown<textarea rows={7} value={specEdit} onChange={event => setSpecEdit(event.target.value)} /></label><button className="secondary" disabled={busy || !specEdit.trim()} onClick={() => void reviseSpec()}>Save new spec version</button><label>Canonical plan JSON<textarea rows={7} value={planEdit} onChange={event => setPlanEdit(event.target.value)} /></label><button className="secondary" disabled={busy || !planEdit.trim()} onClick={() => void revisePlan()}>Save new plan version</button></section>}
      {!['STOPPED','READY_FOR_REVIEW'].includes(project.status) && <section className="panel"><button className="secondary" disabled={busy} onClick={() => { if (window.confirm('Stop this Project and its active child?')) void onCommand('stop', {}); }}>Stop Project</button></section>}
    </aside></div>
  </section>;
}
