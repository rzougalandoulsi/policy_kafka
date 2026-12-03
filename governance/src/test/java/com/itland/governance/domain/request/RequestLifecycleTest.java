package com.itland.governance.domain.request;

import org.junit.jupiter.api.Test;

import static com.itland.governance.domain.request.RequestStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestLifecycleTest {

  @Test
  void happyPath() {
    assertThat(RequestLifecycle.canTransition(RECEIVED, SUBMITTED)).isTrue();
    assertThat(RequestLifecycle.canTransition(SUBMITTED, PLAN_PROPOSED)).isTrue();
    assertThat(RequestLifecycle.canTransition(PLAN_PROPOSED, PLAN_AUTHORIZED)).isTrue();
    assertThat(RequestLifecycle.canTransition(PLAN_AUTHORIZED, COMPLETED)).isTrue();
  }

  @Test
  void terminalStatesAcceptNothing() {
    for (RequestStatus s : RequestStatus.values()) {
      if (s.terminal()) {
        for (RequestStatus t : RequestStatus.values()) {
          assertThat(RequestLifecycle.canTransition(s, t)).as(s + " -> " + t).isFalse();
        }
      }
    }
  }

  @Test
  void outOfOrderEventsAreRejected() {
    assertThat(RequestLifecycle.canTransition(SUBMITTED, COMPLETED)).isFalse();   // completion before a plan
    assertThat(RequestLifecycle.canTransition(RECEIVED, PLAN_PROPOSED)).isFalse(); // plan before submission
    assertThat(RequestLifecycle.canTransition(PLAN_AUTHORIZED, PLAN_PROPOSED)).isFalse(); // replayed proposal
    assertThatThrownBy(() -> RequestLifecycle.transition(COMPLETED, FAILED)).isInstanceOf(RequestLifecycle.IllegalTransitionException.class);
  }

  @Test
  void approvalsAndErrorsHaveRecoveryPaths() {
    assertThat(RequestLifecycle.canTransition(PENDING_APPROVAL_STAGE2, PLAN_AUTHORIZED)).isTrue();
    assertThat(RequestLifecycle.canTransition(PENDING_APPROVAL_STAGE2, STALE_PLAN)).isTrue();
    assertThat(RequestLifecycle.canTransition(PENDING_APPROVAL_STAGE1, APPROVAL_EXPIRED)).isTrue();
    assertThat(RequestLifecycle.canTransition(EVALUATION_ERROR, SUBMITTED)).isTrue();
    assertThat(RequestLifecycle.canTransition(EVALUATION_ERROR, PLAN_AUTHORIZED)).isTrue();
  }

  @Test
  void dryRunEndsWithItsReportAtEitherStage() {
    assertThat(RequestLifecycle.canTransition(RECEIVED, DRY_RUN_COMPLETED)).isTrue();
    assertThat(RequestLifecycle.canTransition(PLAN_PROPOSED, DRY_RUN_COMPLETED)).isTrue();
    assertThat(RequestLifecycle.canTransition(PLAN_AUTHORIZED, DRY_RUN_COMPLETED)).isFalse();
    assertThat(RequestLifecycle.canTransition(PLAN_AUTHORIZED, SUBMITTED)).as("replanning after a stale plan").isTrue();
    assertThat(DRY_RUN_COMPLETED.terminal()).isTrue();
  }

  @Test
  void cancellationIsPossibleOnlyBeforeAnExecutionCommandExists() {
    for (RequestStatus s : new RequestStatus[] {RECEIVED, EVALUATION_ERROR, PENDING_APPROVAL_STAGE1, SUBMITTED, PLAN_PROPOSED, PENDING_APPROVAL_STAGE2}) {
      assertThat(RequestLifecycle.canTransition(s, CANCELLED)).as(s.name()).isTrue();
    }
    assertThat(RequestLifecycle.canTransition(PLAN_AUTHORIZED, CANCELLED)).isFalse();
    assertThat(CANCELLED.terminal()).isTrue();
  }

  @Test
  void projectionCoversEveryInternalStatus() {
    for (RequestStatus s : RequestStatus.values()) {
      ManifestRequest r = new ManifestRequest("req-1", "p", "k", "team-a", "repo-1", "development", null, "d", s, null, null, null, null, 0,
          java.time.Instant.EPOCH, java.time.Instant.EPOCH, null, RequestMode.APPLY, null, null, null);
      RequestProjection p = RequestProjection.of(r);
      assertThat(p.status().terminal()).as(s.name()).isEqualTo(s.terminal());
    }
  }

  @Test
  void evaluationRetryIsAQualifierOfTheStageBeingValidated() {
    ManifestRequest admission = new ManifestRequest("req-1", "p", "k", "team-a", "repo-1", "development", null, "d", EVALUATION_ERROR, null, null, null, null, 0,
        java.time.Instant.EPOCH, java.time.Instant.EPOCH, null, RequestMode.APPLY, null, null, null);
    assertThat(RequestProjection.of(admission)).isEqualTo(new RequestProjection(RequestProjection.Status.VALIDATING_MANIFEST, "POLICY_EVALUATION_RETRY"));
    ManifestRequest plan = new ManifestRequest("req-1", "p", "k", "team-a", "repo-1", "development", null, "d", EVALUATION_ERROR, "plan-1", "pd", 1L, null, 0,
        java.time.Instant.EPOCH, java.time.Instant.EPOCH, null, RequestMode.APPLY, null, null, null);
    assertThat(RequestProjection.of(plan).status()).isEqualTo(RequestProjection.Status.VALIDATING_PLAN);
  }
  @Test
  void teamRegistrationHasItsOwnTransitions() {
    assertThat(RequestLifecycle.canTransitionRegistration(RECEIVED, SUBMITTED)).isTrue();
    assertThat(RequestLifecycle.canTransitionRegistration(SUBMITTED, COMPLETED)).isTrue();
    assertThat(RequestLifecycle.canTransitionRegistration(SUBMITTED, FAILED)).isTrue();
    assertThat(RequestLifecycle.canTransitionRegistration(COMPLETED, FAILED)).isFalse();
    // A manifest request still cannot complete without an authorized plan.
    assertThat(RequestLifecycle.canTransition(SUBMITTED, COMPLETED)).isFalse();
  }

}
