package com.itland.governance.application.submission;

import com.itland.governance.domain.decision.GovernanceDecision;

import java.util.List;

public final class SubmissionExceptions {
  private SubmissionExceptions() {}

  public static class ManifestValidationException extends RuntimeException {
    private final List<String> errors;
    public ManifestValidationException(List<String> errors) {
      super("Manifest validation failed: " + errors);
      this.errors = errors;
    }
    public List<String> errors() { return errors; }
  }

  /** The manifest is larger than governance.limits.max-manifest-size; it is refused whole. */
  public static class ManifestTooLargeException extends RuntimeException {
    private final long size;
    private final long limit;

    public ManifestTooLargeException(long size, long limit) {
      super("The manifest is " + size + " bytes; the limit is " + limit + " bytes");
      this.size = size;
      this.limit = limit;
    }

    public long size() {
      return size;
    }

    public long limit() {
      return limit;
    }
  }

  public static class IdempotencyConflictException extends RuntimeException {
    private final String requestId;
    public IdempotencyConflictException(String requestId) {
      super("Idempotency-Key was already used with a different manifest (request " + requestId + ")");
      this.requestId = requestId;
    }
    public String requestId() { return requestId; }
  }

  /** API v2 requires the client to choose the key that makes its retries safe. */
  public static class MissingIdempotencyKeyException extends RuntimeException {
    public MissingIdempotencyKeyException() {
      super("The Idempotency-Key header is required");
    }
  }

  /** The request was persisted but the policy engine could not produce a trustworthy decision. */
  public static class EvaluationUnavailableException extends RuntimeException {
    private final GovernanceDecision decision;
    public EvaluationUnavailableException(GovernanceDecision decision) {
      super("Policy evaluation unavailable: " + decision.errorMessage());
      this.decision = decision;
    }
    public GovernanceDecision decision() { return decision; }
  }

  /** The evaluation went past a size limit: the request ended as FAILED and another attempt would end the same way. */
  public static class EvaluationRefusedException extends RuntimeException {
    private final GovernanceDecision decision;
    private final String code;
    public EvaluationRefusedException(GovernanceDecision decision, String code) {
      super(decision.errorMessage());
      this.decision = decision;
      this.code = code;
    }
    public GovernanceDecision decision() { return decision; }
    public String code() { return code; }
  }
}
