package com.itland.governance.application.approvals.workflow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Once at startup: pending approval cases that no process instance owns (rows carried over from the implementation
 * that preceded the workflow engine) are given one, so every open case has a deadline timer and a task. With several
 * replicas the case row lock makes sure one of them starts the process.
 */
@Component
public class ApprovalAdoptionRunner {

  private static final Logger log = LoggerFactory.getLogger(ApprovalAdoptionRunner.class);

  private final ApprovalWorkflowService approvals;

  public ApprovalAdoptionRunner(ApprovalWorkflowService approvals) {
    this.approvals = approvals;
  }

  @EventListener(ApplicationReadyEvent.class)
  public void adopt() {
    try {
      int adopted = approvals.adoptCasesWithoutProcess();
      if (adopted > 0) log.info("Started a workflow process for {} pending approval case(s) that had none", adopted);
    } catch (RuntimeException e) {
      log.error("Could not adopt pending approval cases without a process; they stay undecidable until the next start", e);
    }
  }
}
