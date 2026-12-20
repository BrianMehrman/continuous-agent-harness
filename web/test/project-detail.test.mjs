import test from 'node:test';
import assert from 'node:assert/strict';
import { pendingHumanAttempt, projectAction, projectGraph, projectReadyMessage, recurringFindings } from '../src/project-detail.ts';

const sha = value => value.repeat(64);
const step = (id, criteria = [`${id} changed`]) => ({ id, goal: `Change ${id}`, criteria,
  allowedPaths: [`${id}.md`], requiredCheck: 'TEST' });
const plan = (version, steps) => ({ schemaVersion: 1, projectId: 'project-1', version,
  specSha256: sha('a'), steps });

function detail({ mode = 'AGENT', status = 'RUNNING', plans = [plan(1, [step('first'), step('second')])],
  attempts = [], reviews = [], currentStepId = 'first', currentAttempt = 1,
  needsOperatorReason = null } = {}) {
  return {
    project: { projectId: 'project-1', goal: 'Change files', mode, status,
      planVersion: plans.at(-1).version, specSha256: sha('a'), planSha256: sha('b'), version: 8 },
    projection: { currentStepId, currentAttempt, needsOperatorReason, acceptedSha256: sha('c') },
    specs: [{ version: 1, sha256: sha('a'), content: '# Original requirements' }],
    plans: plans.map(item => ({ version: item.version, sha256: sha('b'), content: JSON.stringify(item) })),
    attempts, reviews,
  };
}

const attempt = (stepId, number, status = 'REVISE', planVersion = 1) => ({ planVersion,
  stepId, attempt: number, status, candidateSha256: sha('d'), reviewInvocationId: `review-${stepId}-${number}` });

test('agent mode never offers routine document or step approval', () => {
  for (const status of ['WAITING_FOR_SPEC_REVIEW', 'WAITING_FOR_PLAN_REVIEW', 'AWAITING_HUMAN_STEP_REVIEW'])
    assert.equal(projectAction(detail({ status })), null);
  assert.equal(projectAction(detail({ status: 'NEEDS_OPERATOR' })), 'HARD_STOP');
});

test('human mode binds controls to the active gate and exact candidate', () => {
  assert.equal(projectAction(detail({ mode: 'HUMAN', status: 'WAITING_FOR_SPEC_REVIEW' })), 'SPEC');
  assert.equal(projectAction(detail({ mode: 'HUMAN', status: 'WAITING_FOR_PLAN_REVIEW' })), 'PLAN');
  const waiting = detail({ mode: 'HUMAN', status: 'AWAITING_HUMAN_STEP_REVIEW',
    attempts: [attempt('first', 1, 'AWAITING_HUMAN_REVIEW')], currentStepId: 'first' });
  assert.equal(projectAction(waiting), 'STEP');
  assert.equal(pendingHumanAttempt(waiting).candidateSha256, sha('d'));
  assert.equal(pendingHumanAttempt(detail({ mode: 'HUMAN', status: 'AWAITING_HUMAN_STEP_REVIEW',
    currentStepId: 'first', attempts: [attempt('second', 1, 'AWAITING_HUMAN_REVIEW')] })), null);
});

test('graph orders plan revisions, steps, and correction attempts after reload', () => {
  const original = detail({ plans: [plan(1, [step('first'), step('second')]),
    plan(2, [step('third')])], attempts: [attempt('second', 1), attempt('first', 2),
    attempt('first', 1), attempt('third', 1, 'APPROVED', 2)] });
  const reloaded = JSON.parse(JSON.stringify(original));
  assert.deepEqual(projectGraph(reloaded).map(item => [item.planVersion, item.step.id,
    item.attempts.map(value => value.attempt)]), [
    [1, 'first', [1, 2]], [1, 'second', [1]], [2, 'third', [1]],
  ]);
});

test('hard stop retains recurring findings and ready wording stays distinct', () => {
  const finding = { criterion: 'README changed', explanation: 'The requirement is still missing', evidenceSha256: sha('d') };
  const stopped = detail({ status: 'NEEDS_OPERATOR', needsOperatorReason: 'THREE_REJECTED_ATTEMPTS',
    reviews: [1, 2, 3].map(number => ({ invocationId: `review-first-${number}`, gate: 'STEP',
      decision: 'REVISE', verdict: { findings: [finding] } })) });
  assert.deepEqual(recurringFindings(stopped), [{ criterion: finding.criterion,
    explanation: finding.explanation, count: 3 }]);
  assert.equal(projectReadyMessage(stopped), null);
  const ready = projectReadyMessage(detail({ status: 'READY_FOR_REVIEW' }));
  assert.match(ready, /candidate and approval chain/);
  assert.match(ready, /benchmark acceptance and application.*separate/);
});
