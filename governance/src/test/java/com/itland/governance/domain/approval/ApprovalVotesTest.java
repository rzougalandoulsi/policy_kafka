package com.itland.governance.domain.approval;

import com.itland.governance.domain.decision.GovernanceStage;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ApprovalVotesTest {

  static final ApprovalCase.Requirement DELETE = new ApprovalCase.Requirement("PROD_TOPIC_DELETE", 1, List.of("platform-approvers", "governance-approver"), 2, false, 3600, Map.of(), List.of(), "");
  static final ApprovalCase.Requirement ROLE = new ApprovalCase.Requirement("SENSITIVE_PERMISSION", 1, List.of("security-approver"), 1, true, 3600, Map.of(), List.of(), "");

  static ApprovalCase approval(ApprovalCase.Requirement... requirements) {
    return new ApprovalCase("apr-1", "req-1", GovernanceStage.ACTION_PLAN, "plan-1", "dec-1", 1, "d", "m", "d", List.of(requirements), "rd", "rel", null, null, null,
        null, "apr-1", ApprovalStatus.PENDING, "dev-1", Instant.now().plusSeconds(60), Instant.now(), null, null, null, null, 0);
  }

  static ApprovalAction vote(String requirement, String actor, ApprovalVerdict verdict) {
    return new ApprovalAction("apa-" + requirement + actor, "apr-1", requirement, "task", Map.of("issuer", "iss", "subject", actor), "iss|" + actor, verdict, null,
        "k", "d", Map.of(), Instant.now());
  }

  @Test
  void eligibilityIsTheIntersectionOfTheActorsGroupsAndTheRequirements() {
    assertThat(ApprovalVotes.matchingGroups(DELETE, Set.of("governance-approver", "developer"))).containsExactly("governance-approver");
    assertThat(ApprovalVotes.matchingGroups(DELETE, Set.of("governance-approver", "platform-approvers"))).containsExactly("governance-approver", "platform-approvers");
    assertThat(ApprovalVotes.matchingGroups(ROLE, Set.of("governance-approver"))).isEmpty();
  }

  @Test
  void theRequesterVotesOnlyWhereTheRequirementAllowsIt() {
    assertThat(ApprovalVotes.mayVote(DELETE, "dev-1", "dev-1")).isFalse();
    assertThat(ApprovalVotes.mayVote(DELETE, "approver-1", "dev-1")).isTrue();
    assertThat(ApprovalVotes.mayVote(ROLE, "dev-1", "dev-1")).isTrue();
  }

  @Test
  void quorumCountsDistinctPrincipalsPerRequirement() {
    List<ApprovalAction> votes = List.of(vote("PROD_TOPIC_DELETE", "a", ApprovalVerdict.APPROVE), vote("PROD_TOPIC_DELETE", "a", ApprovalVerdict.APPROVE),
        vote("SENSITIVE_PERMISSION", "b", ApprovalVerdict.APPROVE));
    assertThat(ApprovalVotes.approvals(DELETE, votes)).isEqualTo(1);
    assertThat(ApprovalVotes.satisfied(DELETE, votes)).isFalse();
    assertThat(ApprovalVotes.satisfied(ROLE, votes)).isTrue();
    assertThat(ApprovalVotes.allSatisfied(approval(DELETE, ROLE), votes)).isFalse();

    List<ApprovalAction> enough = List.of(vote("PROD_TOPIC_DELETE", "a", ApprovalVerdict.APPROVE), vote("PROD_TOPIC_DELETE", "c", ApprovalVerdict.APPROVE),
        vote("SENSITIVE_PERMISSION", "b", ApprovalVerdict.APPROVE));
    assertThat(ApprovalVotes.allSatisfied(approval(DELETE, ROLE), enough)).isTrue();
  }

  @Test
  void aCaseWithoutRequirementsIsNeverSatisfiedAndOneRejectionIsEnough() {
    assertThat(ApprovalVotes.allSatisfied(approval(), List.of())).isFalse();
    assertThat(ApprovalVotes.rejected(List.of(vote("PROD_TOPIC_DELETE", "a", ApprovalVerdict.APPROVE)))).isFalse();
    assertThat(ApprovalVotes.rejected(List.of(vote("PROD_TOPIC_DELETE", "a", ApprovalVerdict.APPROVE), vote("PROD_TOPIC_DELETE", "b", ApprovalVerdict.REJECT)))).isTrue();
  }
}
