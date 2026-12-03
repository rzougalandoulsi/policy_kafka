package com.itland.governance.domain.approval;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure rules on the votes of one case: who may vote on a requirement and when a requirement has its quorum. The same
 * rules are applied again by the policies on the evidence (governance.core.approvals); this copy only decides when the
 * workflow may leave its waiting state, it never authorizes anything.
 */
public final class ApprovalVotes {

  private ApprovalVotes() {}

  /** Groups of the requirement the actor holds; empty when the actor is not an eligible approver. */
  public static List<String> matchingGroups(ApprovalCase.Requirement requirement, Set<String> actorGroups) {
    return requirement.eligibleGroups().stream().filter(actorGroups::contains).sorted().toList();
  }

  /** Separation of duties: the requester votes only where the requirement says so. */
  public static boolean mayVote(ApprovalCase.Requirement requirement, String actorSubject, String requesterSubject) {
    return requirement.requesterMayApprove() || !actorSubject.equals(requesterSubject);
  }

  /** Distinct principals that approved the requirement. */
  public static int approvals(ApprovalCase.Requirement requirement, List<ApprovalAction> actions) {
    Set<String> voters = new LinkedHashSet<>();
    for (ApprovalAction a : actions) {
      if (a.action() == ApprovalVerdict.APPROVE && a.requirementId().equals(requirement.requirementId())) voters.add(a.actorKey());
    }
    return voters.size();
  }

  public static boolean satisfied(ApprovalCase.Requirement requirement, List<ApprovalAction> actions) {
    return approvals(requirement, actions) >= requirement.quorum();
  }

  public static boolean allSatisfied(ApprovalCase approval, List<ApprovalAction> actions) {
    return !approval.requirements().isEmpty() && approval.requirements().stream().allMatch(r -> satisfied(r, actions));
  }

  public static boolean rejected(List<ApprovalAction> actions) {
    return actions.stream().anyMatch(a -> a.action() == ApprovalVerdict.REJECT);
  }
}
