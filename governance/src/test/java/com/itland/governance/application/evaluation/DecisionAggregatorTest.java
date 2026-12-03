package com.itland.governance.application.evaluation;

import com.itland.governance.application.evaluation.DecisionAggregator.ContractViolation;
import com.itland.governance.application.evaluation.DecisionAggregator.SuppliedGrant;
import com.itland.governance.domain.decision.EvaluationEvidence;
import com.itland.governance.infrastructure.opa.OpaDocuments;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * OPA decides; Governance only checks that the final result is coherent with detection and with the grants it
 * supplied. An incoherent result is a contract violation (recorded as a technical error), never an authorization.
 */
class DecisionAggregatorTest {

  static final List<String> BOTH = List.of("PRINCIPAL_EXCEPTION", "RESOURCE_LEGACY");

  static OpaDocuments.Finding finding(String key, String effect, List<String> kinds, String enforcement) {
    return new OpaDocuments.Finding(key, "POLICY_" + key.toUpperCase(), "1", "C", effect, kinds, "RESOURCE", "TOPIC:dev/" + key, "TOPIC", "dev/" + key,
        null, "/name", null, null, enforcement, null, "message " + key, Map.of("resourceName", key));
  }

  static OpaDocuments.Requirement requirement(String id, String... keys) {
    return new OpaDocuments.Requirement(id, 1, List.of("governance-approver"), 1, false, 3600, new OpaDocuments.Target("PLAN", "m", "p"), List.of(keys), "m");
  }

  static OpaDocuments.Detection detection(List<OpaDocuments.Finding> findings, List<OpaDocuments.Requirement> requirements) {
    return new OpaDocuments.Detection(3, true, List.of("core"), findings, requirements, List.of(), List.of());
  }

  static OpaDocuments.Final result(String outcome, List<OpaDocuments.Finding> blocking, List<OpaDocuments.Grant> exempted,
                                   List<OpaDocuments.Requirement> outstanding, List<OpaDocuments.Satisfied> satisfied,
                                   List<OpaDocuments.Finding> shadow, List<OpaDocuments.Deferred> deferred) {
    return new OpaDocuments.Final(3, true, List.of("core"), outcome, blocking, exempted, outstanding, satisfied, List.of(), shadow, List.of(), deferred, List.of());
  }

  static String dispositionOf(List<EvaluationEvidence.Finding> findings, String key) {
    return findings.stream().filter(f -> f.findingKey().equals(key)).findFirst().orElseThrow().disposition();
  }

  @Test
  void everyFindingGetsItsDisposition() {
    var blocked = finding("a", "DENY", BOTH, "enforce");
    var exempted = finding("b", "DENY", BOTH, "enforce");
    var shadow = finding("c", "DENY", BOTH, "shadow");
    var approval = finding("d", "REQUIRE_APPROVAL", List.of(), "enforce");
    var requirement = requirement("REQ", "d");
    var findings = DecisionAggregator.validate("ACTION_PLAN", detection(List.of(blocked, exempted, shadow, approval), List.of(requirement)),
        result("DENY", List.of(blocked), List.of(new OpaDocuments.Grant("b", "PRINCIPAL_EXCEPTION", "exc-1", 1L)), List.of(requirement), List.of(),
            List.of(shadow), List.of()), List.of(new SuppliedGrant("PRINCIPAL_EXCEPTION", "exc-1", 1)));
    assertThat(dispositionOf(findings, "a")).isEqualTo("BLOCKING");
    assertThat(dispositionOf(findings, "b")).isEqualTo("EXEMPTED");
    assertThat(dispositionOf(findings, "c")).isEqualTo("SHADOW");
    assertThat(dispositionOf(findings, "d")).isEqualTo("APPROVAL_PENDING");
    assertThat(findings).filteredOn(f -> f.findingKey().equals("b")).first()
        .satisfies(f -> assertThat(f.grantId()).isEqualTo("exc-1"))
        .satisfies(f -> assertThat(f.grantRevision()).isEqualTo(1L));
  }

  @Test
  void satisfiedRequirementNamesItsApprovalCase() {
    var approval = finding("d", "REQUIRE_APPROVAL", List.of(), "enforce");
    var findings = DecisionAggregator.validate("ACTION_PLAN", detection(List.of(approval), List.of(requirement("REQ", "d"))),
        result("ALLOW", List.of(), List.of(), List.of(), List.of(new OpaDocuments.Satisfied("REQ", "case-1")), List.of(), List.of()), List.of());
    assertThat(findings.get(0).disposition()).isEqualTo("APPROVAL_SATISFIED");
    assertThat(findings.get(0).approvalCaseId()).isEqualTo("case-1");
  }

  @Test
  void aFindingThatDisappearsFromTheFinalResultIsAViolation() {
    var denied = finding("a", "DENY", BOTH, "enforce");
    assertThatThrownBy(() -> DecisionAggregator.validate("ACTION_PLAN", detection(List.of(denied), List.of()),
        result("ALLOW", List.of(), List.of(), List.of(), List.of(), List.of(), List.of()), List.of()))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("missing from the final result");
  }

  @Test
  void admissionMayDeferAFindingToThePlanStage() {
    var denied = finding("a", "DENY", BOTH, "enforce");
    var deferred = List.of(new OpaDocuments.Deferred("POLICY_A", "legacy exemption candidate"));
    var findings = DecisionAggregator.validate("MANIFEST", detection(List.of(denied), List.of()),
        result("ALLOW", List.of(), List.of(), List.of(), List.of(), List.of(), deferred), List.of());
    assertThat(findings.get(0).disposition()).isEqualTo("DEFERRED");
    // The plan stage never defers.
    assertThatThrownBy(() -> DecisionAggregator.validate("ACTION_PLAN", detection(List.of(denied), List.of()),
        result("ALLOW", List.of(), List.of(), List.of(), List.of(), List.of(), deferred), List.of())).isInstanceOf(ContractViolation.class);
  }

  @Test
  void anExemptionMustNameAGrantGovernanceSuppliedAndAKindTheFindingAccepts() {
    var denied = finding("a", "DENY", List.of("PRINCIPAL_EXCEPTION"), "enforce");
    var hard = finding("h", "DENY", List.of(), "enforce");
    var supplied = List.of(new SuppliedGrant("PRINCIPAL_EXCEPTION", "exc-1", 1));
    assertThatThrownBy(() -> DecisionAggregator.validate("MANIFEST", detection(List.of(denied), List.of()),
        result("ALLOW", List.of(), List.of(new OpaDocuments.Grant("a", "PRINCIPAL_EXCEPTION", "exc-forged", 1L)), List.of(), List.of(), List.of(), List.of()), supplied))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("did not supply");
    assertThatThrownBy(() -> DecisionAggregator.validate("MANIFEST", detection(List.of(denied), List.of()),
        result("ALLOW", List.of(), List.of(new OpaDocuments.Grant("a", "PRINCIPAL_EXCEPTION", "exc-1", 2L)), List.of(), List.of(), List.of(), List.of()), supplied))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("did not supply");
    assertThatThrownBy(() -> DecisionAggregator.validate("MANIFEST", detection(List.of(denied), List.of()),
        result("ALLOW", List.of(), List.of(new OpaDocuments.Grant("a", "RESOURCE_LEGACY", "exc-1", 1L)), List.of(), List.of(), List.of(), List.of()), supplied))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("does not accept");
    assertThatThrownBy(() -> DecisionAggregator.validate("MANIFEST", detection(List.of(hard), List.of()),
        result("ALLOW", List.of(), List.of(new OpaDocuments.Grant("h", "PRINCIPAL_EXCEPTION", "exc-1", 1L)), List.of(), List.of(), List.of(), List.of()), supplied))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("does not accept");
  }

  @Test
  void theOutcomeMustMatchTheLists() {
    var denied = finding("a", "DENY", BOTH, "enforce");
    var approval = finding("d", "REQUIRE_APPROVAL", List.of(), "enforce");
    var requirement = requirement("REQ", "d");
    assertThatThrownBy(() -> DecisionAggregator.validate("ACTION_PLAN", detection(List.of(denied), List.of()),
        result("ALLOW", List.of(denied), List.of(), List.of(), List.of(), List.of(), List.of()), List.of()))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("contradicts");
    assertThatThrownBy(() -> DecisionAggregator.validate("ACTION_PLAN", detection(List.of(approval), List.of(requirement)),
        result("ALLOW", List.of(), List.of(), List.of(requirement), List.of(), List.of(), List.of()), List.of()))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("contradicts");
    assertThatThrownBy(() -> DecisionAggregator.validate("ACTION_PLAN", detection(List.of(), List.of()),
        result("DENY", List.of(), List.of(), List.of(), List.of(), List.of(), List.of()), List.of()))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("contradicts");
    assertThatThrownBy(() -> DecisionAggregator.validate("ACTION_PLAN", detection(List.of(), List.of()),
        result("MAYBE", List.of(), List.of(), List.of(), List.of(), List.of(), List.of()), List.of())).isInstanceOf(ContractViolation.class);
  }

  @Test
  void theFinalResultCannotIntroduceFindingsOrRequirements() {
    var unknown = finding("x", "DENY", BOTH, "enforce");
    assertThatThrownBy(() -> DecisionAggregator.validate("ACTION_PLAN", detection(List.of(), List.of()),
        result("DENY", List.of(unknown), List.of(), List.of(), List.of(), List.of(), List.of()), List.of()))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("did not report");
    assertThatThrownBy(() -> DecisionAggregator.validate("ACTION_PLAN", detection(List.of(), List.of()),
        result("REQUIRE_APPROVAL", List.of(), List.of(), List.of(requirement("REQ")), List.of(), List.of(), List.of()), List.of()))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("did not report");
  }

  @Test
  void duplicateFindingKeysAreRefused() {
    var a = finding("a", "DENY", BOTH, "enforce");
    assertThatThrownBy(() -> DecisionAggregator.validate("ACTION_PLAN", detection(List.of(a, a), List.of()),
        result("DENY", List.of(a), List.of(), List.of(), List.of(), List.of(), List.of()), List.of()))
        .isInstanceOf(ContractViolation.class).hasMessageContaining("not unique");
  }
}
