package com.itland.governance.application.exceptions;

import com.itland.governance.application.audit.AuditService;
import com.itland.governance.application.policy.NotFoundException;
import com.itland.governance.application.teams.TeamGovernanceService.RevisionMismatchException;
import com.itland.governance.application.teams.TeamGovernanceService.RevisionRequiredException;
import com.itland.governance.domain.exception.ResourceExemption;
import com.itland.governance.domain.team.TeamGovernance;
import com.itland.governance.infrastructure.persistence.ResourceExemptionRepository;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * Inspection and revocation of resource exemptions. Enrolling existing resources is a separate, later procedure, so
 * nothing here creates an exemption; tightening and retirement follow confirmed execution results, not this service.
 */
@Service
public class ResourceExemptionAdminService {

  private final ResourceExemptionRepository repository;
  private final AuditService audit;
  private final Clock clock;

  public ResourceExemptionAdminService(ResourceExemptionRepository repository, AuditService audit, Clock clock) {
    this.repository = repository;
    this.audit = audit;
    this.clock = clock;
  }

  public List<ResourceExemption> list(String teamId, String status) {
    return repository.list(teamId, status);
  }

  public ResourceExemption get(String id) {
    return repository.findById(id).orElseThrow(() -> new NotFoundException("Resource exemption " + id + " not found"));
  }

  /** Revokes the exemption and its active rules; the expected revision is required. Repeating a revocation changes nothing. */
  public ResourceExemption revoke(String id, Long expectedRevision, String reason, String actor) {
    if (reason == null || reason.isBlank()) throw new IllegalArgumentException("reason is required");
    long current = repository.lockRevision(id).orElseThrow(() -> new NotFoundException("Resource exemption " + id + " not found"));
    ResourceExemption existing = get(id);
    if (!"ACTIVE".equals(existing.status())) return existing;
    if (expectedRevision == null) throw new RevisionRequiredException("resource exemption " + id);
    if (expectedRevision != current) throw new RevisionMismatchException("Resource exemption " + id, expectedRevision, current);
    repository.revoke(id, TeamGovernance.actor(actor), reason, clock.instant());
    audit.record(actor, "RESOURCE_EXEMPTION_REVOKED", "resource_exemption", id, Map.of("teamId", existing.teamId(), "resourceType", existing.resourceType(),
        "resourceKey", existing.resourceKey(), "incarnationId", existing.incarnationId(), "reason", reason, "revision", current + 1));
    return get(id);
  }
}
