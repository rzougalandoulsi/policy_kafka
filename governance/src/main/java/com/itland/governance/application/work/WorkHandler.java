package com.itland.governance.application.work;

import com.itland.governance.domain.request.WorkItem;

/** Executes one kind of durable work. Implementations must be safe to run again for the same item. */
public interface WorkHandler {

  WorkItem.Type type();

  /** Throw {@link RetryableWorkException} for a transient failure; any other exception is retried the same way. */
  void handle(WorkItem item);

  /** Called once when the retry budget is spent, before the item is blocked. */
  default void exhausted(WorkItem item, String error) {}

  /** Transient failure with a stable code for operators. */
  class RetryableWorkException extends RuntimeException {
    private final String code;

    public RetryableWorkException(String code, String message) {
      super(message);
      this.code = code;
    }

    public String code() {
      return code;
    }
  }
}
