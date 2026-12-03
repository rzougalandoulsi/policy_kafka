import type { ApprovalDecisionView, ApprovalRequirementView } from '@/api/types';

/**
 * Requirements the caller may vote on: those naming one of the caller's roles as an eligible group
 * (ApprovalVotes.matchingGroups). The API checks again, and also applies separation of duties.
 */
export function decidableRequirements(
  requirements: ApprovalRequirementView[],
  roles: readonly string[],
): ApprovalRequirementView[] {
  return requirements.filter((r) => r.eligibleGroups.some((g) => roles.includes(g)));
}

export function votesFor(decisions: ApprovalDecisionView[], requirementId: string): ApprovalDecisionView[] {
  return decisions.filter((d) => d.requirementId === requirementId);
}

/** "1 of 2 approvals" */
export function quorumText(r: Pick<ApprovalRequirementView, 'approvals' | 'quorum'>): string {
  return `${r.approvals} of ${r.quorum} approval${r.quorum === 1 ? '' : 's'}`;
}
