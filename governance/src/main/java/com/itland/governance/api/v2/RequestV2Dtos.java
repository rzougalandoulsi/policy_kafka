package com.itland.governance.api.v2;

import com.itland.governance.api.manifest.ManifestDtos;
import com.itland.governance.domain.decision.GovernanceDecision;
import com.itland.governance.domain.decision.PolicyViolation;
import com.itland.governance.domain.manifest.Manifest;
import com.itland.governance.domain.request.ManifestRequest;
import com.itland.governance.domain.request.ProposedPlan;
import com.itland.governance.domain.request.RequestMode;
import com.itland.governance.domain.request.RequestPlan;
import com.itland.governance.domain.request.RequestProjection;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.List;

/** Wire shapes of API v2. Persistence and domain records are never exposed directly. */
public final class RequestV2Dtos {

  private RequestV2Dtos() {}

  public record Source(String gitCommit) {}

  public record ManifestBody(@NotNull @Valid ManifestDtos.ResourcesBody resources) {}

  /** Submission wrapper: mode and provenance next to the manifest, whose resource shape is the one of API v1. */
  public record SubmissionBody(
      RequestMode mode,
      @NotBlank String teamId,
      @NotBlank String repositoryId,
      @NotBlank String environment,
      Source source,
      @NotNull @Valid ManifestBody manifest) {

    public Manifest toDomain() {
      return new ManifestDtos.ManifestRequestBody(teamId, repositoryId, environment, manifest.resources()).toDomain();
    }
  }

  public record Accepted(String requestId, String status, String statusUrl) {}

  public record PlanRef(String id, int attempt, String externalPlanId, String digest, String status, Instant validUntil) {
    static PlanRef of(RequestPlan p) {
      return new PlanRef(p.id(), p.attemptNumber(), p.externalPlanId(), p.planDigest(), p.status().name(), p.validUntil());
    }
  }

  public record RequestView(String requestId, String status, String statusReasonCode, String statusDetail, boolean terminal, String mode,
                            String teamId, String repositoryId, String environment, String manifestDigest, String sourceCommit,
                            PlanRef currentPlan, Instant createdAt, Instant updatedAt, Instant completedAt, String statusUrl) {
    static RequestView of(ManifestRequest r, RequestPlan plan) {
      RequestProjection p = RequestProjection.of(r);
      return new RequestView(r.id(), p.status().name(), p.reasonCode(), r.failureReason(), p.status().terminal(), r.mode().name(), r.teamId(),
          r.repositoryId(), r.environment(), r.manifestDigest(), r.sourceCommit(), plan == null ? null : PlanRef.of(plan),
          r.createdAt(), r.updatedAt(), r.completedAt(), RequestV2Dtos.statusUrl(r.id()));
    }
  }

  /** One line of the request list: no manifest, no plan detail. */
  public record RequestSummary(String requestId, String kind, String status, String statusReasonCode, boolean terminal, String mode, String teamId,
                               String repositoryId, String environment, String submittedBy, Instant createdAt, Instant updatedAt,
                               Instant completedAt, String statusUrl) {
    static RequestSummary of(com.itland.governance.infrastructure.persistence.ManifestRequestRepository.Summary s) {
      RequestProjection p = RequestProjection.of(s.status(), s.planId(), s.statusReasonCode());
      return new RequestSummary(s.id(), s.kind(), p.status().name(), p.reasonCode(), p.status().terminal(), s.mode(), s.teamId(), s.repositoryId(),
          s.environment(), s.principalId(), s.createdAt(), s.updatedAt(), s.completedAt(), RequestV2Dtos.statusUrl(s.id()));
    }
  }

  /** {@code nextCursor} is null on the last page; otherwise pass it as {@code cursor} for the next one. */
  public record RequestPage(List<RequestSummary> requests, String nextCursor) {}

  public record PlanAttempt(String id, int attempt, String externalPlanId, String digest, String manifestDigest, String status,
                            Instant validUntil, Instant createdAt, Instant updatedAt) {
    static PlanAttempt of(RequestPlan p) {
      return new PlanAttempt(p.id(), p.attemptNumber(), p.externalPlanId(), p.planDigest(), p.manifestDigest(), p.status().name(),
          p.validUntil(), p.createdAt(), p.updatedAt());
    }
  }

  public record CurrentPlan(PlanRef plan, long stateVersion, List<ProposedPlan.PlannedActionView> actions) {}

  public record Finding(String policyId, String effect, String disposition, String message, String resourceType, String resourceName,
                        String exceptionId) {
    static Finding of(PolicyViolation v) {
      // Decisions recorded before contract 3.0 carry no disposition: derive the three the API knew then.
      String disposition = v.disposition() != null ? v.disposition() : v.exempted() ? "EXEMPTED" : v.shadow() ? "WARNING" : "BLOCKING";
      return new Finding(v.policyId(), v.shadow() ? "WARN" : "DENY", disposition, v.message(), v.resourceType(), v.resourceName(), v.exceptionId());
    }
  }

  public record FindingsPage(String decisionId, String stage, String outcome, int page, int size, int total, List<Finding> findings) {
    static FindingsPage of(GovernanceDecision d, List<Finding> all, int page, int size) {
      int from = Math.min(page * size, all.size());
      return new FindingsPage(d.id(), d.stage().name(), d.type().name(), page, size, all.size(), all.subList(from, Math.min(from + size, all.size())));
    }
  }

  public record CancelBody(String reason) {}

  static String statusUrl(String requestId) {
    return "/api/v2/requests/" + requestId;
  }
}
