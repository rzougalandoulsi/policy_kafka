package com.itland.governance.application.approvals;

/** Refusals of an approval decision that the caller can understand and, sometimes, correct. Answered as 409. */
public final class ApprovalExceptions {

  private ApprovalExceptions() {}

  public static class ApprovalRuleException extends RuntimeException {
    private final String code;

    public ApprovalRuleException(String message) {
      this("APPROVAL_RULE", message);
    }

    public ApprovalRuleException(String code, String message) {
      super(message);
      this.code = code;
    }

    public String code() {
      return code;
    }
  }
}
