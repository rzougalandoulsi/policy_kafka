package com.itland.governance.infrastructure.opa;

/** Any failure to obtain a trustworthy decision from OPA. Callers must fail closed. */
public class OpaException extends RuntimeException {
  private final boolean transientFailure;
  private final String code;

  public OpaException(String message, Throwable cause, boolean transientFailure) {
    this("OPA_UNAVAILABLE", message, cause, transientFailure);
  }

  public OpaException(String code, String message, Throwable cause, boolean transientFailure) {
    super(message, cause);
    this.transientFailure = transientFailure;
    this.code = code;
  }

  /** Error code recorded with the failed evaluation attempt. */
  public String code() {
    return code;
  }

  public OpaException(String message, boolean transientFailure) {
    this(message, null, transientFailure);
  }

  public boolean transientFailure() {
    return transientFailure;
  }
}
