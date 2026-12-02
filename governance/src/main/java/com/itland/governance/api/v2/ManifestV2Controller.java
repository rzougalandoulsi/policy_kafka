package com.itland.governance.api.v2;

import com.itland.governance.api.Callers;
import com.itland.governance.application.submission.ManifestSubmissionService;
import com.itland.governance.application.work.GovernanceWorkRunner;
import com.itland.governance.domain.request.RequestProjection;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api/v2/manifests")
@Tag(name = "Manifests v2", description = "Asynchronous submission of complete desired-state manifests")
public class ManifestV2Controller {

  private final ManifestSubmissionService submission;
  private final GovernanceWorkRunner work;
  private final Callers callers;

  public ManifestV2Controller(ManifestSubmissionService submission, GovernanceWorkRunner work, Callers callers) {
    this.submission = submission;
    this.work = work;
    this.callers = callers;
  }

  @PostMapping
  @Operation(summary = "Submit a manifest (APPLY or DRY_RUN)", description = "Stores the submission durably and returns. 202 means receipt, not approval: "
      + "the policy outcome is read from the request. 200 when the Idempotency-Key was already used with the same content, 409 when it was used with "
      + "another manifest or mode, 400 when the key is missing or the manifest is malformed.")
  public Mono<ResponseEntity<RequestV2Dtos.Accepted>> submit(Authentication authentication,
                                                            @Parameter(description = "Client-chosen key making retries safe; required") @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                                            @Valid @RequestBody RequestV2Dtos.SubmissionBody body) {
    String commit = body.source() == null ? null : body.source().gitCommit();
    return submission.submitAsync(callers.of(authentication), body.toDomain(), idempotencyKey, body.mode(), commit)
        .map(accepted -> {
          if (!accepted.replayed()) work.signal();
          var r = accepted.request();
          String url = RequestV2Dtos.statusUrl(r.id());
          return ResponseEntity.status(accepted.replayed() ? HttpStatus.OK : HttpStatus.ACCEPTED).header("Location", url)
              .body(new RequestV2Dtos.Accepted(r.id(), RequestProjection.of(r).status().name(), url));
        });
  }
}
