package com.itland.governance.application.work;

import com.itland.governance.application.evaluation.EvaluationErrors;
import com.itland.governance.configuration.Blocking;
import com.itland.governance.domain.request.WorkItem;
import com.itland.governance.infrastructure.persistence.WorkItemRepository;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.scheduler.Schedulers;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A failure another attempt cannot change gives up at the first attempt; any other failure is retried. */
class GovernanceWorkRunnerTest {

  final WorkItemRepository work = mock(WorkItemRepository.class);
  final List<String> exhausted = new ArrayList<>();

  GovernanceWorkRunner runner(RuntimeException failure) {
    WorkItem item = mock(WorkItem.class);
    when(item.id()).thenReturn("work-1");
    when(item.type()).thenReturn(WorkItem.Type.EVALUATE_MANIFEST);
    when(item.attemptCount()).thenReturn(1);
    when(work.claim(any(), anyInt(), any(), any())).thenReturn(List.of(item), List.of());
    WorkHandler handler = new WorkHandler() {
      @Override
      public WorkItem.Type type() {
        return WorkItem.Type.EVALUATE_MANIFEST;
      }

      @Override
      public void handle(WorkItem i) {
        throw failure;
      }

      @Override
      public void exhausted(WorkItem i, String code, String error) {
        exhausted.add(code + ": " + error);
      }
    };
    Blocking blocking = new Blocking(Schedulers.immediate(), new TransactionTemplate(mock(PlatformTransactionManager.class)));
    return new GovernanceWorkRunner(work, List.of(handler), blocking, mock(ExecutorService.class), Clock.systemUTC(), 20, 8, Duration.ofMinutes(2), Duration.ofSeconds(5));
  }

  @Test
  void aSizeLimitErrorGivesUpAtTheFirstAttempt() {
    runner(new WorkHandler.PermanentWorkException("EVALUATION_INPUT_TOO_LARGE", "input of 5 MB over the 4 MB limit")).drain();

    assertThat(exhausted).containsExactly("EVALUATION_INPUT_TOO_LARGE: input of 5 MB over the 4 MB limit");
    verify(work).block(eq("work-1"), eq("EVALUATION_INPUT_TOO_LARGE"), any(), any());
    verify(work, never()).retry(any(), any(), any(), any(), any());
  }

  @Test
  void anUnavailablePolicyEngineIsRetried() {
    runner(new WorkHandler.RetryableWorkException(EvaluationErrors.UNAVAILABLE, "connection refused")).drain();

    assertThat(exhausted).isEmpty();
    verify(work).retry(eq("work-1"), any(), eq(EvaluationErrors.UNAVAILABLE), any(), any());
    verify(work, never()).block(any(), any(), any(), any());
  }

  @Test
  void onlySizeLimitsArePermanentAndTheyKeepTheirCodeAsTheReason() {
    assertThat(EvaluationErrors.permanent("FINDINGS_LIMIT_EXCEEDED")).isTrue();
    assertThat(EvaluationErrors.permanent("OPA_RESULT_TOO_LARGE")).isTrue();
    assertThat(EvaluationErrors.permanent("OPA_UNAVAILABLE")).isFalse();
    assertThat(EvaluationErrors.permanent(null)).isFalse();
    assertThat(EvaluationErrors.reasonCode("EVALUATION_INPUT_TOO_LARGE")).isEqualTo("EVALUATION_INPUT_TOO_LARGE");
    assertThat(EvaluationErrors.reasonCode("UNEXPECTED")).isEqualTo("POLICY_EVALUATION_UNAVAILABLE");
  }
}
