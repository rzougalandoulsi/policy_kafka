# ADR 0013: A plan action is a verb and a payload

Date: 2026-12-03. Status: accepted. Amends ADR 0012 (point 2 and the OPA contract) and ADR 0007.

## Context
ADR 0012 assumed that the backend would send, beside each executable action, the confirmed state of the resource
before the action and its effective state after it (`PlanFacts.actionFacts`). The real backend does not: an action is
a creation, an update or a deletion with a payload, and the payload names the resource type. The policies, the Avro
contract and the OPA input were built on the assumption.

## Decision
1. **Action shape.** `{actionId, operation CREATE|UPDATE|DELETE, payload, resourceKey, incarnationId, dependsOn}`. The
   payload is a map of strings: `resourceType` (mandatory) and what the action sets. An update payload is a patch.
   `PlannedAction.resourceType` stays in the Avro record, deprecated and empty by default, so records written earlier
   are still read. `actionType` keeps the Processor vocabulary.
2. **No per-action state.** `ActionFacts` and `PlanFacts.actionFacts` are removed. The remaining facts (ownership,
   principals, usage, resource owners, state token) are unchanged.
3. **OPA contract 4.0.** `facts.actionFacts` and `plan.actions[].resource.type` are removed,
   `plan.actions[].payload.resourceType` is required. All six bundles move in one release (ADR 0007).
4. **A plan with an action that names no resource type is refused** on reception (`PLAN_CONTRACT_VIOLATION`); if such
   an action reached OPA it would be missing context, never "nothing to check".

## Consequences
- **An update is judged on what it sets.** A rule sees the properties in the patch; a property the update does not
  touch is not checked again. Under ADR 0012 an update was judged on the whole effective state.
- **Legacy exemptions** compare the proposed value with the tolerated one only (`proposed <= tolerated` for a maximum
  bound). The former extra bound, the confirmed value, is gone: a resource changed outside the platform to a better
  value can come back up to the tolerated bound. The bound is still tightened on each confirmed improvement. A
  remediation is proposed only when the update sets the exempted property.
- **The per-plan partition limit** reads `facts.usage.TOPIC_PARTITIONS` (`executionPeak - before`). That usage fact is
  therefore needed in every plan, whatever the team's quotas.
- **Deployment.** Governance (input 4.0) and the contract 4.0 release of the bundles must reach an environment
  together: a 3.0 bundle reads facts this input no longer carries. Plans stored before the change are still evaluated
  (the type is taken from the old field, stored `actionFacts` are ignored).
- Confirmed by the user on 2026-12-03: `actionId`, `resourceKey`, `incarnationId` and `dependsOn` stay on the action;
  `Action.type` on `teams.changes` keeps `TOPIC_CREATE` and its siblings; an update payload is a patch; the payload key
  is `resourceType` with the values `TOPIC`, `IDENTITY_POOL` and `RBAC`.
