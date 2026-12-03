package com.itland.governance.api;

import com.itland.governance.application.approvals.ApprovalExceptions;
import com.itland.governance.application.policy.NotFoundException;
import com.itland.governance.application.submission.SubmissionExceptions;
import com.itland.governance.infrastructure.opa.OpaException;
import com.itland.governance.infrastructure.security.AccessDeniedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.support.WebExchangeBindException;
import org.springframework.web.server.ServerWebInputException;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

  @ExceptionHandler(SubmissionExceptions.ManifestValidationException.class)
  public ResponseEntity<ApiError> validation(SubmissionExceptions.ManifestValidationException e) {
    return ResponseEntity.badRequest().body(new ApiError("MANIFEST_INVALID", "Manifest failed structural validation", Instant.now(), e.errors(), Map.of()));
  }

  @ExceptionHandler(SubmissionExceptions.ManifestTooLargeException.class)
  public ResponseEntity<ApiError> manifestTooLarge(SubmissionExceptions.ManifestTooLargeException e) {
    return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
        .body(new ApiError("MANIFEST_TOO_LARGE", e.getMessage(), Instant.now(), List.of(), Map.of("size", e.size(), "limit", e.limit())));
  }

  /** A body larger than the buffer limit (spring.codec.max-in-memory-size), whatever the endpoint. */
  @ExceptionHandler(org.springframework.core.io.buffer.DataBufferLimitException.class)
  public ResponseEntity<ApiError> bodyTooLarge(org.springframework.core.io.buffer.DataBufferLimitException e) {
    return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(ApiError.of("PAYLOAD_TOO_LARGE", "The request body exceeds the size limit"));
  }

  @ExceptionHandler({WebExchangeBindException.class, ServerWebInputException.class, IllegalArgumentException.class})
  public ResponseEntity<ApiError> badRequest(Exception e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof org.springframework.core.io.buffer.DataBufferLimitException limit) return bodyTooLarge(limit);
    }
    List<String> errors = e instanceof WebExchangeBindException b
        ? b.getFieldErrors().stream().map(f -> f.getField() + ": " + f.getDefaultMessage()).toList()
        : List.of(e.getMessage() == null ? "invalid request" : e.getMessage());
    return ResponseEntity.badRequest().body(new ApiError("BAD_REQUEST", "Invalid request", Instant.now(), errors, Map.of()));
  }

  @ExceptionHandler(AccessDeniedException.class)
  public ResponseEntity<ApiError> forbidden(AccessDeniedException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiError.of("FORBIDDEN", e.getMessage()));
  }

  @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
  public ResponseEntity<ApiError> springForbidden(org.springframework.security.access.AccessDeniedException e) {
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiError.of("FORBIDDEN", "Insufficient role"));
  }

  @ExceptionHandler(NotFoundException.class)
  public ResponseEntity<ApiError> notFound(NotFoundException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiError.of("NOT_FOUND", e.getMessage()));
  }

  @ExceptionHandler(SubmissionExceptions.IdempotencyConflictException.class)
  public ResponseEntity<ApiError> idempotency(SubmissionExceptions.IdempotencyConflictException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(new ApiError("IDEMPOTENCY_CONFLICT", e.getMessage(), Instant.now(), List.of(), Map.of("requestId", e.requestId())));
  }

  @ExceptionHandler(SubmissionExceptions.MissingIdempotencyKeyException.class)
  public ResponseEntity<ApiError> missingIdempotencyKey(SubmissionExceptions.MissingIdempotencyKeyException e) {
    return ResponseEntity.badRequest().body(ApiError.of("IDEMPOTENCY_KEY_REQUIRED", e.getMessage()));
  }

  @ExceptionHandler(com.itland.governance.application.lifecycle.RequestCancellationService.NotCancellableException.class)
  public ResponseEntity<ApiError> notCancellable(com.itland.governance.application.lifecycle.RequestCancellationService.NotCancellableException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(e.code(), e.getMessage()));
  }

  @ExceptionHandler(ApprovalExceptions.ApprovalRuleException.class)
  public ResponseEntity<ApiError> approvalRule(ApprovalExceptions.ApprovalRuleException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of(e.code(), e.getMessage()));
  }

  @ExceptionHandler(SubmissionExceptions.EvaluationRefusedException.class)
  public ResponseEntity<ApiError> evaluationRefused(SubmissionExceptions.EvaluationRefusedException e) {
    return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
        .body(new ApiError(e.code(), e.getMessage(), Instant.now(), List.of(), Map.of("requestId", e.decision().requestId(), "decisionId", e.decision().id())));
  }

  @ExceptionHandler(SubmissionExceptions.EvaluationUnavailableException.class)
  public ResponseEntity<ApiError> evaluationUnavailable(SubmissionExceptions.EvaluationUnavailableException e) {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "10")
        .body(new ApiError("POLICY_EVALUATION_UNAVAILABLE", "The policy engine could not evaluate the request; it was recorded and can be retried with the same Idempotency-Key",
            Instant.now(), List.of(), Map.of("requestId", e.decision().requestId(), "decisionId", e.decision().id())));
  }

  @ExceptionHandler(OpaException.class)
  public ResponseEntity<ApiError> policyEngine(OpaException e) {
    log.warn("Policy engine unavailable: {}", e.getMessage());
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "10")
        .body(ApiError.of("POLICY_ENGINE_UNAVAILABLE", "The policy engine could not answer: " + e.getMessage()));
  }

  @ExceptionHandler(com.itland.governance.application.teams.TeamConfigurationService.ExternallyManagedException.class)
  public ResponseEntity<ApiError> externallyManaged(com.itland.governance.application.teams.TeamConfigurationService.ExternallyManagedException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of("TEAM_CONFIGURATION_EXTERNAL", e.getMessage()));
  }

  @ExceptionHandler(com.itland.governance.application.teams.TeamGovernanceService.RevisionMismatchException.class)
  public ResponseEntity<ApiError> revisionMismatch(com.itland.governance.application.teams.TeamGovernanceService.RevisionMismatchException e) {
    return ResponseEntity.status(HttpStatus.PRECONDITION_FAILED).eTag("\"" + e.current() + "\"").body(ApiError.of("REVISION_MISMATCH", e.getMessage()));
  }

  @ExceptionHandler(com.itland.governance.application.teams.TeamGovernanceService.RevisionRequiredException.class)
  public ResponseEntity<ApiError> revisionRequired(com.itland.governance.application.teams.TeamGovernanceService.RevisionRequiredException e) {
    return ResponseEntity.status(HttpStatus.PRECONDITION_REQUIRED).body(ApiError.of("REVISION_REQUIRED", e.getMessage()));
  }

  @ExceptionHandler(com.itland.governance.application.teams.TeamGovernanceService.TeamNotActiveException.class)
  public ResponseEntity<ApiError> teamNotActive(com.itland.governance.application.teams.TeamGovernanceService.TeamNotActiveException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of("TEAM_NOT_ACTIVE", e.getMessage()));
  }

  @ExceptionHandler(com.itland.governance.application.policy.PolicySourceIsGitException.class)
  public ResponseEntity<ApiError> policySourceIsGit(com.itland.governance.application.policy.PolicySourceIsGitException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of("POLICY_SOURCE_IS_GIT", e.getMessage()));
  }

  /** Two decisions raced on the same workflow step; the row lock makes this rare, the client simply retries. */
  @ExceptionHandler(org.flowable.common.engine.api.FlowableOptimisticLockingException.class)
  public ResponseEntity<ApiError> workflowRace(org.flowable.common.engine.api.FlowableOptimisticLockingException e) {
    log.warn("Workflow optimistic locking conflict: {}", e.getMessage());
    return ResponseEntity.status(HttpStatus.CONFLICT).header("Retry-After", "1")
        .body(ApiError.of("APPROVAL_CONFLICT", "The approval was modified concurrently; retry the decision"));
  }

  /** The process or task behind an approval is gone (never exposes engine identifiers). */
  @ExceptionHandler(org.flowable.common.engine.api.FlowableObjectNotFoundException.class)
  public ResponseEntity<ApiError> workflowMissing(org.flowable.common.engine.api.FlowableObjectNotFoundException e) {
    log.warn("Workflow object missing: {}", e.getMessage());
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of("STATE_CONFLICT", "The approval workflow is not in a state that accepts this decision"));
  }

  @ExceptionHandler(IllegalStateException.class)
  public ResponseEntity<ApiError> conflict(IllegalStateException e) {
    log.warn("State conflict: {}", e.getMessage());
    return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiError.of("STATE_CONFLICT", e.getMessage()));
  }

  /** Framework refusals that carry their own status (method not allowed, unsupported media type, no such path) keep it. */
  @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
  public ResponseEntity<ApiError> frameworkStatus(org.springframework.web.server.ResponseStatusException e) {
    HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
    String code = status == null ? "REQUEST_REFUSED" : status.name();
    return ResponseEntity.status(e.getStatusCode()).headers(e.getHeaders()).body(ApiError.of(code, e.getReason() == null ? code : e.getReason()));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ApiError> unexpected(Exception e) {
    log.error("Unhandled API error", e);
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiError.of("INTERNAL_ERROR", "Unexpected error"));
  }
}
