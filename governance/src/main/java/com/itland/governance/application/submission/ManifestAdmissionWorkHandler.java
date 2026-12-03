package com.itland.governance.application.submission;

import com.itland.governance.application.work.WorkHandler;
import com.itland.governance.domain.decision.DecisionType;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.request.WorkItem;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/** Stage 1 for requests accepted asynchronously: evaluate the stored manifest and apply the decision. */
@Component
public class ManifestAdmissionWorkHandler implements WorkHandler {

  private final ManifestSubmissionService submission;

  public ManifestAdmissionWorkHandler(ManifestSubmissionService submission) {
    this.submission = submission;
  }

  @Override
  public WorkItem.Type type() {
    return WorkItem.Type.EVALUATE_MANIFEST;
  }

  @Override
  public void handle(WorkItem item) {
    Set<String> roles = new LinkedHashSet<>();
    if (item.subject().get("roles") instanceof Collection<?> c) c.forEach(r -> roles.add(String.valueOf(r)));
    String actor = String.valueOf(item.subject().getOrDefault("actor", "system"));
    GovernanceDecision decision = submission.admit(item.requestId(), actor, roles);
    if (decision != null && decision.type() == DecisionType.ERROR) {
      // The ERROR decision is recorded; a technical failure is retried, never turned into a denial or an approval.
      throw com.itland.governance.application.evaluation.EvaluationErrors.workFailure(decision);
    }
  }

  @Override
  public void exhausted(WorkItem item, String code, String error) {
    submission.admissionExhausted(item.requestId(), code, error);
  }
}
