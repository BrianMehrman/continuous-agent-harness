import type { ProjectAttempt, ProjectDetail, ProjectPlan, ProjectPlanStep, ProjectReview } from './api';

export type ProjectStepView = { planVersion: number; step: ProjectPlanStep; attempts: ProjectAttempt[] };
export type ProjectAction = 'SPEC' | 'PLAN' | 'STEP' | 'HARD_STOP' | null;

export function projectPlans(detail: ProjectDetail): ProjectPlan[] {
  return detail.plans.map(version => JSON.parse(version.content) as ProjectPlan).sort((a, b) => a.version - b.version);
}

export function projectGraph(detail: ProjectDetail): ProjectStepView[] {
  return projectPlans(detail).flatMap(plan => plan.steps.map(step => ({
    planVersion: plan.version, step,
    attempts: detail.attempts.filter(attempt => attempt.planVersion === plan.version && attempt.stepId === step.id)
      .sort((a, b) => a.attempt - b.attempt),
  })));
}

export function projectAction(detail: ProjectDetail): ProjectAction {
  const status = detail.project.status;
  if (status === 'NEEDS_OPERATOR') return 'HARD_STOP';
  if (detail.project.mode !== 'HUMAN') return null;
  if (status === 'WAITING_FOR_SPEC_REVIEW') return 'SPEC';
  if (status === 'WAITING_FOR_PLAN_REVIEW') return 'PLAN';
  if (status === 'AWAITING_HUMAN_STEP_REVIEW') return 'STEP';
  return null;
}

export function pendingHumanAttempt(detail: ProjectDetail): ProjectAttempt | null {
  if (projectAction(detail) !== 'STEP') return null;
  return detail.attempts.find(attempt => attempt.status === 'AWAITING_HUMAN_REVIEW' &&
    attempt.planVersion === detail.project.planVersion && attempt.stepId === detail.projection.currentStepId) ?? null;
}

export function reviewForAttempt(detail: ProjectDetail, attempt: ProjectAttempt): ProjectReview | null {
  return detail.reviews.find(review => review.invocationId === attempt.reviewInvocationId) ?? null;
}

export function recurringFindings(detail: ProjectDetail): { criterion: string; explanation: string; count: number }[] {
  const counts = new Map<string, { criterion: string; explanation: string; count: number }>();
  for (const review of detail.reviews) {
    if (review.gate !== 'STEP' || review.decision !== 'REVISE') continue;
    for (const finding of review.verdict?.findings ?? []) {
      const key = `${finding.criterion}\u0000${finding.explanation}`;
      const previous = counts.get(key);
      counts.set(key, { criterion: finding.criterion, explanation: finding.explanation,
        count: (previous?.count ?? 0) + 1 });
    }
  }
  return [...counts.values()].filter(item => item.count > 1).sort((a, b) => b.count - a.count || a.criterion.localeCompare(b.criterion));
}

export function projectReadyMessage(detail: ProjectDetail): string | null {
  return detail.project.status === 'READY_FOR_REVIEW'
    ? 'Ready for your review. The candidate and approval chain are available; benchmark acceptance and application to the live repository are separate.'
    : null;
}
