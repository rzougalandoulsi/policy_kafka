# Libre Service — Governance Architecture and Sequence Diagrams

**Status:** Target architecture / implementation reference — revision 1.1, 2026-12-01  
**Scope:** Normal team registration, governance configuration, policy lifecycle, repository manifest processing, approvals, execution and recovery.  
**Companion:** `libre-service-governance-data-model.md` — Governance Data Model and Implementation Specification.

All diagrams use Mermaid and can be rendered in GitHub Markdown. Message discriminators and endpoint names below are proposed logical contracts aligned with the companion document; map them to the actual Avro schemas and APIs during implementation. Migration campaigns, legacy exemption enrollment/import and repository splitting are deliberately excluded. Runtime use and retirement of existing exemptions are included.

**Execution-plan contract:** Orchestrator calculates the diff internally and returns the executable CREATE, UPDATE and DELETE actions plus separate factual context. Governance evaluates the exact plan and never generates, filters or modifies its actions. Processor receives those same authorized semantic actions. `SUBMIT_MANIFEST` (logical PLAN) and `AUTHORIZE_PLAN` (logical EXECUTE) are proposed names on the existing topics.

## 1. System context (C4 Level 1)

```mermaid
flowchart LR
    DEV[Application team] -->|Pull request and apply| GH[GitHub client workflows]
    ADMIN[Platform administrator] -->|Team onboarding and entitlements| AW[Platform admin workflow or UI]
    REVIEWER[Authorized approver] -->|Review and decide| AW
    GH -->|OAuth2 REST - complete manifest and status| LS[Libre Service platform]
    AW -->|OAuth2 REST - administration and approvals| LS
    IDP[Enterprise identity provider] -->|Trusted identity and token claims| GH
    IDP -->|Trusted identity and token claims| AW
    LS -->|Validate issuer, audience and signatures| IDP
    LS -->|Manage Confluent resources| CC[Confluent Cloud]
    PA[Policy maintainers] -->|Review Rego changes| PR[GitHub policy repository]
    PR -->|CI validation, build, publication and promotion| ART[Artifactory]
    LS -->|Download approved policy bundles| ART
```

**Boundary:** Clients are HTTP clients, not Kafka clients. Governance is the only public entry point. Internal Kafka state and processor topics are not exposed to them. The platform team controls team registration, prefixes, quotas and exceptions. Policy maintainers publish Rego code through GitHub/Artifactory.

## 2. System containers and Kafka topology (C4 Level 2)

```mermaid
flowchart TB
    CLIENT[GitHub workflows and Admin UI] -->|HTTPS REST| G
    subgraph POD[Governance OpenShift Pod - replicated]
        G[Governance - Spring Boot 4 / Java 21]
        F[Embedded Flowable BPMN engine]
        A[OPA sidecar - six bundles]
        G <-->|In-process Java API| F
        G <-->|Local HTTP Data API| A
    end
    G <-->|Governance records| DB[(PostgreSQL governance schema)]
    F <-->|Tasks, timers and history| FB[(PostgreSQL Flowable schema)]
    ART[Artifactory] -->|HTTPS bundle downloads| A
    subgraph K[Kafka - existing logical topics]
        REQ[requests.manifest]
        RES[response.manifest]
        PREQ[processor.request]
        PRES[processor.response]
        T[(teams)]
        R[(teams.repositories.manifest)]
        I[(resources.principals)]
        S[(teams.store)]
    end
    G -->|Produce commands| REQ
    REQ --> O[Orchestrator - Kafka Streams]
    O -->|Proposed actions, factual context and outcomes| RES
    RES --> G
    T <-->|Team state| O
    R <-->|Repository state| O
    I <-->|Principal state access| O
    S <-->|Aggregated team state| O
    O --> PREQ --> P[Processor]
    P --> PRES --> O
    P <-->|Resource operations| CC[Confluent Cloud APIs]
```

The state-topic arrows denote backend access, not a proposal to change existing producers. Confirm actual ownership, state semantics and physical topic names against the repository. No extra application-level Governance–Orchestrator topics are required; existing Kafka Streams internal changelog/repartition topics are unaffected. PostgreSQL may be one instance with separate schema ownership. Governance does not subscribe to these four compacted topics in the initial design.

## 3. Deployment view — OpenShift and OPA sidecar

```mermaid
flowchart TB
    C[Authorized HTTPS clients] --> RT[OpenShift Route]
    RT --> SV[Governance Service - application port only]
    subgraph OS[OpenShift namespace]
        SV --> G1
        SV --> G2
        subgraph P1[Governance replica 1]
            G1[Spring Boot plus Flowable] <-->|127.0.0.1:8181| A1[OPA sidecar]
        end
        subgraph P2[Governance replica 2]
            G2[Spring Boot plus Flowable] <-->|127.0.0.1:8181| A2[OPA sidecar]
        end
        CM[ConfigMaps and Secret references] --> P1
        CM --> P2
    end
    G1 <-->|Shared durable state| DB[(PostgreSQL)]
    G2 <-->|Shared durable state| DB
    G1 <-->|Native Kafka clients| K[Kafka and Schema Registry]
    G2 <-->|Native Kafka clients| K
    A1 -->|Poll bundles| AR[Artifactory]
    A2 -->|Poll bundles| AR
    CI[GitHub Actions] -->|Build image and deploy rollout| OS
```

No OPA Route or public Service. Each application replica checks its own sidecar's active bundle set. Bind OPA to loopback; use application-level readiness checks or compatible exec probes rather than assuming a Pod-IP HTTP probe can reach a loopback-only port. Liveness is separate from readiness. OpenShift restricted SCC, secure credentials, resource limits and actual probe/image compatibility must be verified. Flowable runs inside the Governance JVM, not as a third container.

## 4. Governance components and data ownership

```mermaid
flowchart TB
    API[REST controllers and security] --> RC[Request coordinator]
    API --> ADM[Entitlement administration]
    RC --> CTX[Policy context builder]
    RC --> KA[Kafka command and event adapters]
    RC --> SLOT[Team execution coordinator]
    RC --> APP[Approval coordinator]
    CTX --> EV[Policy evaluation service]
    EV <-->|Detection and final decision| OPA[OPA]
    EV --> EX[Exception and resource exemption resolver]
    APP <-->|Start or complete tasks| FLOW[Flowable]
    ADM --> D[(Governance PostgreSQL)]
    RC --> D
    CTX --> D
    EX --> D
    SLOT --> D
    KA <-->|Inbox and outbox| D
    FLOW --> FD[(Flowable schema)]
    KA <-->|Only requests.manifest and response.manifest| ORCH[Orchestrator]
    ORCH <-->|Authoritative state| STATE[(Four compacted topics)]
```

| Data | Owner |
|---|---|
| Team identity, metadata, repository configuration, principals and aggregated resource state | Existing Kafka backend |
| Prefix grants, effective quotas, ordinary exceptions, resource-specific exemptions | Governance PostgreSQL |
| Request, plan attempts, immutable evaluation evidence, findings, execution authorization, inbox/outbox | Governance PostgreSQL |
| Human tasks, timers and workflow instance state | Flowable |
| Rego and static policy data | GitHub, Artifactory, active OPA bundle set |

Governance stores request-specific snapshots only, never a second live resource inventory. The Orchestrator owns resource facts and generic execution preconditions; it does not evaluate policies or receive exemption and quota configuration.

## 5. End-to-end — normal APPLY (happy path)

```mermaid
sequenceDiagram
    participant C as GitHub workflow
    participant G as Governance
    participant D as PostgreSQL
    participant A as OPA sidecar
    participant K as Kafka
    participant O as Orchestrator
    participant S as Backend state stores
    participant P as Processor
    participant CC as Confluent Cloud
    C->>G: POST /api/v1/manifests (APPLY, idempotency key)
    G->>G: Authenticate and validate submission scope and structure
    G->>D: TX - request, manifest artifact, audit, durable work
    D-->>G: Commit
    G-->>C: 202 Accepted + requestId
    G->>A: Stage 1 - detect violations on the manifest
    A-->>G: Findings and provenance
    G->>D: Bulk-select matching exceptions and approval evidence
    G->>A: Stage 1 - final evaluation with selected grants
    A-->>G: ALLOW planning - record any deferred checks
    G->>D: TX - acquire team slot, planning outbox
    G->>K: requests.manifest - SUBMIT_MANIFEST
    K->>O: Deliver plan command
    O->>S: Resolve team, ownership, resources and principals
    O->>O: Calculate diff internally
    O->>O: Generate and persist exact actions, dependencies and state token
    O->>K: response.manifest - PLAN_PROPOSED
    K->>G: Deliver executable action plan and separate factual context
    G->>D: TX - inbox, plan artifact, evaluation work
    G->>A: Stage 2 - detect violations
    A-->>G: Findings and provenance
    G->>D: Bulk-select matching exceptions and exemptions
    G->>A: Stage 2 - final evaluation with selected grants
    A-->>G: ALLOW + findings and provenance
    G->>D: TX - verify revisions, store decision, authorization and outbox
    G->>K: requests.manifest - AUTHORIZE_PLAN
    K->>O: Deliver execute command
    O->>O: Verify digest, freshness, expiry, fencing and deduplication
    O->>K: response.manifest - execution started
    O->>K: processor.request - approved actions
    K->>P: Deliver actions
    P->>CC: Execute resource operations
    CC-->>P: Actual results
    P->>K: processor.response - action outcomes
    K->>O: Deliver outcomes
    O->>S: Update confirmed resource state
    O->>K: response.manifest - MANIFEST_COMPLETED
    K->>G: Deliver confirmed outcome
    G->>D: TX - reconcile exemptions, complete request and safely release slot
    C->>G: GET /api/v1/requests/{requestId}
    G->>D: Read authorized request projection
    G-->>C: COMPLETED + results and findings
```

Each stage is one evaluation made of two OPA calls: a detection pass (`/violations`), then a final pass (`/decision`) with the grants and approval evidence selected for the detected findings. The happy path therefore makes four OPA calls. All Kafka publishes from Governance are from committed outbox records. The inbox handoff is durable before committing consumer offsets. A `202` means receipt, not approval. Ownership verification must complete before execution or disclosure of sensitive plan data.

## 6. Stage 1 — admission and deferred context

```mermaid
sequenceDiagram
    participant C as Workflow client
    participant G as Governance
    participant D as PostgreSQL
    participant A as OPA
    participant O as Orchestrator via Kafka
    C->>G: Submit complete repository manifest
    G->>G: Verify token, API scope and structure
    alt Invalid or unauthorized API request
        G-->>C: HTTP 400, 401 or 403
    else Valid API submission
        G->>D: Persist request, immutable artifact and work item
        G-->>C: 202 + requestId
        G->>D: Read active team profile and policy release
        opt Mandatory identity or ownership fact needed before planning
            G->>O: requests.manifest - GET_CONTEXT
            O-->>G: response.manifest - CONTEXT_RESULT
            G->>D: Persist factual context and correlation
        end
        G->>A: Detect violations with trusted available facts
        A-->>G: Findings and provenance
        G->>D: Bulk-select matching exceptions and approval evidence
        G->>A: Final evaluation with selected grants
        A-->>G: ALLOW, DENY, REQUIRE_APPROVAL or error
        alt ALLOW admission
            G->>D: Schedule planning - preserve deferred checks
        else REQUIRE_APPROVAL
            G->>D: Start manifest-bound Flowable approval
        else DENY
            G->>D: Persist REJECTED and findings
        else Technical error
            G->>D: Persist error and bounded retry work
        end
    end
```

Use the same two OPA decision documents with a `stage` discriminator. At admission, a potentially legacy name is not proof of a new resource violation. Defer checks that need authoritative before/after state. If caller-to-team binding is required before planning and cannot be established locally, fetch factual context first. Never trust the body `teamId` as identity proof.

## 7. On-demand planning and factual context (no resource replica)

```mermaid
sequenceDiagram
    participant G as Governance
    participant O as Orchestrator
    participant T as teams store
    participant R as repositories store
    participant I as principals store
    participant S as teams.store
    G->>O: requests.manifest - SUBMIT_MANIFEST with complete desired state
    O->>T: Resolve selected team and trusted metadata
    T-->>O: Team identity and metadata
    O->>R: Resolve repository, ownership and relevant current declarations
    R-->>O: Repository context
    O->>I: Resolve referenced principals and relationships
    I-->>O: Relevant principal facts
    O->>S: Read confirmed aggregate and current resource facts
    S-->>O: Resource state and consumption
    O->>O: Calculate diff internally
    O->>O: Generate CREATE UPDATE DELETE actions with dependencies
    O->>O: Derive before and effective after facts plus projected usage
    O->>O: Persist exact plan, digest and state token
    O-->>G: response.manifest - PLAN_PROPOSED with actions and separate facts
    Note over G: Store immutable plan evidence, not a live inventory
```

The four store lookups are conceptual and can run in parallel if consistent. Actual Kafka Streams store routing, key/partition alignment and snapshot completeness must be validated. `PLAN_PROPOSED` includes `requestId`, `planId`, manifest/plan digests, `stateToken`, ownership and principal facts, the executable `actions[]` (action ID, operation, resource, exact payload and dependencies), separate `facts.actionFacts` keyed by action ID with confirmed before and effective after values, usage before/after and safe execution peak, and completeness indicators. Missing facts are errors, not empty state. No policy configuration is sent to Orchestrator. Where facts are needed outside manifest processing, use `GET_CONTEXT`/`CONTEXT_RESULT` on the same two topics.

### Execution plan versus factual context

```mermaid
flowchart TD
    DS[Complete desired-state manifest] --> DIFF[Orchestrator internal diff engine]
    CS[Confirmed resource state] --> DIFF
    DIFF --> ACT[Immutable executable actions - CREATE UPDATE DELETE]
    DIFF --> FACT[Bounded factual context - before and effective after, ownership, usage]
    ACT --> STORE[Orchestrator retained exact plan and digest]
    ACT --> RESP[PLAN_PROPOSED on response.manifest]
    FACT --> RESP
    RESP --> G[Governance and OPA evaluate the whole plan]
    G --> DEC{Final decision}
    DEC -->|DENY| STOP[Reject entire plan]
    DEC -->|REQUIRE_APPROVAL| F[Flowable and revalidation]
    F --> G
    DEC -->|ALLOW and APPLY| CMD[AUTHORIZE_PLAN on requests.manifest]
    DEC -->|ALLOW and DRY_RUN| DR[Report only]
    CMD --> CHECK[Orchestrator verifies exact digest and state]
    STORE --> CHECK
    CHECK --> P[Processor receives exact authorized actions]
```

The factual context is evidence, not another execution plan. `UPDATE` can contain a patch: the Orchestrator supplies the full effective values necessary to evaluate policy. `CREATE` cannot inherit a legacy exemption. For unchanged resources, include only facts needed by full-state, ownership, aggregate or dependency policies. A zero-action plan still requires all applicable policy checks. Findings can identify an action ID or an aggregate subject. Governance never authorizes a subset of a denied plan.

## 8. OPA — two-pass evaluation and targeted exemption lookup

```mermaid
sequenceDiagram
    participant G as Policy evaluation service
    participant D as Governance DB
    participant A as OPA sidecar
    G->>D: Read configuration revisions and selected policy release
    G->>D: Persist evaluation attempt and immutable base context
    G->>A: POST /v1/data/governance/core/evaluation/violations
    Note over G,A: Exact plan actions + base facts + stage + trusted parameters - no grant inventory
    A-->>G: Raw findings, approval obligations and bundle provenance
    G->>G: Validate output and expected release
    alt Valid finding set
        opt Exemptable findings exist
            G->>D: Bulk lookup by team, policy, resource identity and property
            D-->>G: Selected valid candidate grants and revisions
        end
        G->>A: POST /v1/data/governance/core/evaluation/decision
        Note over G,A: Same base context + selected grants + verified approval evidence
        A-->>G: Final outcome, findings and bundle provenance
        alt Same approved policy set and complete output
            G->>D: Persist evaluation result, findings and evidence
        else Unexpected revision or invalid output
            G->>D: Mark attempt failed or superseded - retry coherently
        end
    else Missing result, error or unexpected policy release
        G->>D: Record ERROR - schedule bounded recovery
    end
```

Use `provenance=true` and strict built-in error handling on both calls. A defined, schema-valid empty finding set differs from a missing result. The final document reevaluates the policies; OPA retains no session between calls. Never assume finding detection alone implies ALLOW. Exemption lookup is a bulk indexed query using exact resource identity/incarnation and policy/property, plus scoped ordinary grants; OPA makes the final decision. Do not send all team exemptions. Bundle activation between calls invalidates the attempt if provenance differs.

## 9. Runtime legacy exemption — progressive compliance

```mermaid
sequenceDiagram
    participant G as Governance
    participant O as Orchestrator via Kafka
    participant D as PostgreSQL
    participant A as OPA
    G->>O: Request plan
    O-->>G: UPDATE action with retention payload 20 days and factual before 30 days
    G->>A: Detect violations (limit 7 days)
    A-->>G: Retention finding for exact existing resource
    G->>D: Find active exemption for incarnation and policy/property
    D-->>G: Matching exemption and permitted boundary
    G->>A: Evaluate before/after plus exemption
    A-->>G: ALLOW - violation decreases, subject to all other policies
    G->>D: Commit execution authorization and outbox after freshness checks
    G->>O: Execute exact plan
    O-->>G: Confirmed action outcome, retention now 20 days
    G->>D: Tighten exemption to confirmed 20-day boundary
    Note over G,D: Do not tighten on approval or unconfirmed execution
    G->>O: Later manifest - request new plan
    O-->>G: UPDATE action with retention payload 25 days and factual before 20 days
    G->>A: Detect and evaluate with current applicable exemption
    A-->>G: DENY - violation worsens
    G->>D: Persist rejection - no execution authorization
```

The same principle permits preserving an invalid name or updating another compliant property. New violations, noncompliant creations, and delete/recreate using an old name cannot inherit a legacy exemption. When confirmed compliance or deletion occurs, retire the applicable exemption. An exemption is tied to the team and resource incarnation, not to a submitting user; original repository is historical evidence if within-team transfers are permitted. The exact incarnation mechanism still requires backend confirmation.

## 10. Stage 2 — decision routing

```mermaid
flowchart TB
    P[Immutable executable actions and separate factual context] --> E[Two-pass OPA evaluation]
    E --> Q{Final outcome}
    Q -->|DENY| D[Persist findings and REJECTED]
    Q -->|ERROR| ER[Persist technical error and bounded retry]
    Q -->|REQUIRE_APPROVAL| A{Request mode}
    A -->|DRY_RUN| DR[Return approval requirements - no approval task]
    A -->|APPLY| F[Start Flowable case bound to plan digest]
    F --> RE[Revalidate on approved outcome]
    RE --> E
    Q -->|ALLOW| M{Request mode}
    M -->|DRY_RUN| DR2[DRY_RUN_COMPLETED]
    M -->|APPLY| V{Fresh plan, grants, release and team slot?}
    V -->|Yes| X[Commit authorization and execution outbox]
    V -->|No| RP[Refresh or replan and reevaluate]
    RP --> E
    D --> END[No execution]
    DR --> END
    DR2 --> END
    X --> O[Orchestrator executes exact plan]
```

`REQUIRE_APPROVAL` remains unsatisfied unless verified evidence matches the current obligation and target. A hard denial cannot be overridden by approval. A technical error is not a business denial. Release a pre-execution slot only when it is proven no execute command can run. A denied dry run reports `REJECTED` (with `mode=DRY_RUN`); other completed dry-run reports use `DRY_RUN_COMPLETED` and carry the policy outcome.

## 11. PR dry run — no execution or human workflow

```mermaid
sequenceDiagram
    participant C as Pull request workflow
    participant G as Governance
    participant D as PostgreSQL
    participant O as Orchestrator via Kafka
    participant A as OPA
    C->>G: POST manifest (DRY_RUN)
    G->>D: Persist request and artifact
    G-->>C: 202 + requestId
    G->>A: Stage 1 - detect violations on the manifest
    A-->>G: Findings
    G->>D: Select relevant grants
    G->>A: Stage 1 - final evaluation
    A-->>G: Admission outcome
    alt Admitted for read-only planning
        G->>O: requests.manifest - SUBMIT_MANIFEST
        O-->>G: response.manifest - PLAN_PROPOSED and facts
        G->>A: Stage 2 - detect violations
        A-->>G: Findings
        G->>D: Select relevant grants
        G->>A: Stage 2 - final evaluation
        A-->>G: ALLOW, DENY or REQUIRE_APPROVAL
        G->>D: Persist plan and report - no execution authorization
        G->>O: Discard plan if needed, otherwise let it expire
    else Admission denial or error
        G->>D: Persist rejection or recoverable error
    end
    C->>G: Poll request status and findings
    G-->>C: Dry-run report and required approvals if any
    Note over C,G: Subsequent APPLY is a new request and fresh evaluation
```

Dry runs never execute actions, reserve capacity for a future apply, or create human approval tasks. A manifest-level approval requirement may be reported without granting admission for further planning; only read-only planning permitted by trusted policy may continue. CI can use the result to report PR checks. Apply after merge/manual trigger must submit its own complete manifest and current source reference.

## 12. Stage 1 approval — manifest-bound approval

```mermaid
sequenceDiagram
    participant G as Governance
    participant A as OPA
    participant D as PostgreSQL
    participant F as Flowable embedded engine
    participant H as Human approver
    participant O as Orchestrator via Kafka
    G->>A: Manifest admission evaluation
    A-->>G: REQUIRE_APPROVAL + requirement and deadline
    G->>D: Begin durable approval transaction
    G->>F: Start process bound to manifest digest
    G->>D: Commit case, correlation and audit with process start
    H->>G: GET /api/v1/approvals/{id}
    G-->>H: Authorized view of manifest and obligation
    H->>G: POST decision + idempotency key and target digest
    G->>G: Verify actor, separation of duties and current eligibility
    G->>F: Complete task in shared transaction
    G->>D: Commit action evidence and follow-up work
    alt Required approvals satisfied
        G->>A: Reevaluate admission with verified evidence
        A-->>G: Current admission decision
        opt Admission ALLOW
            G->>D: Acquire team slot and create plan outbox
            G->>O: requests.manifest - SUBMIT_MANIFEST
        end
    else Rejected or expired
        G->>D: Persist terminal outcome - no execute command
    end
    Note over G,O: Manifest approval never approves the subsequent action plan
```

Flowable owns task state and timers; Governance owns business identity, correlation and policy revalidation. The diagrams assume Flowable/application transactions can join the same transaction manager; otherwise implement a durable recoverable handoff. No SQL transaction stays open during the human wait.

## 13. Stage 2 approval — action-plan-bound approval and resumption

```mermaid
sequenceDiagram
    participant G as Governance
    participant D as PostgreSQL
    participant F as Flowable
    participant H as Authorized approver
    participant O as Orchestrator via Kafka
    participant A as OPA
    G->>D: Persist REQUIRE_APPROVAL decision for exact plan
    G->>F: Start plan approval process
    G->>D: Commit approval case, workflow correlation and audit
    G->>D: Release pre-execution slot when safe
    loop Until quorum, rejection or expiration
        H->>G: Submit authenticated decision for exact target
        G->>G: Verify eligibility, target, deadline and distinct approver
        G->>F: Complete eligible user task
        G->>D: Persist approval action and durable continuation
    end
    alt Approved
        G->>D: Reacquire team execution slot
        G->>O: GET_PLAN_STATUS - validate exact plan and fetch fresh facts
        O-->>G: PLAN_STATUS - freshness and current context
        alt Exact plan still valid
            G->>A: Reevaluate current policy, grants and verified approval evidence
            A-->>G: Current final decision
            alt ALLOW with matching obligations satisfied
                G->>D: TX - validate revisions, commit authorization and outbox
                G->>O: AUTHORIZE_PLAN
            else New approval obligation or changed approval binding
                G->>F: Open new approval round
                G->>D: Release slot when safe
            else DENY or error
                G->>D: Reject or schedule recovery - no authorization
            end
        else Plan stale or expired
            G->>O: SUBMIT_MANIFEST - request fresh plan
            O-->>G: PLAN_PROPOSED - new attempt
            G->>D: Supersede old attempt - preserve historical approval
            G->>A: Evaluate replacement plan without reusing old approval
        end
    else Rejected or expired
        G->>D: Record confirmed rejection or expiration
        G->>O: REJECT_PLAN - discard pending plan
    end
```

An approved workflow is not an execution authorization. Approval evidence is passed to OPA after authentication and verification, preventing the same satisfied obligation from causing an endless approval loop. The conservative initial design does not reuse approval on a changed plan or incompatible policy/configuration binding. If an old plan has expired, a fresh plan is needed even if the user intended the same change.

## 14. Approval timeout, rejection and cancellation

```mermaid
sequenceDiagram
    participant H as Approver or requester
    participant G as Governance
    participant F as Flowable
    participant D as PostgreSQL
    participant O as Orchestrator via Kafka
    alt Approver rejects
        H->>G: POST rejection for exact approval target
        G->>G: Authenticate and verify eligibility
        G->>F: Complete task as rejected
    else Deadline elapses
        F->>F: BPMN timer fires and terminates approval wait
    else Authorized requester cancels before execution
        H->>G: POST /api/v1/requests/{id}/cancel
        G->>D: Check no execution command can run
        G->>F: Cancel active approval workflow
    end
    G->>D: Commit terminal case, action/timer evidence and follow-up work
    G->>D: Mark request rejected, expired or cancelled as appropriate
    opt Pending backend plan exists
        G->>O: REJECT_PLAN - discard plan
        O-->>G: Discard outcome
    end
    Note over G,D: Concurrent approval/expiration resolves through transactional guards
```

Cancellation after publication of an execution command is a separate backend coordination problem: obtain authoritative status and use an explicitly supported cancellation protocol; never report cancellation solely because the local workflow stopped. An approval race must have one durable outcome, not two competing continuations.

## 15. Team-wide quotas — serialized apply and stale-plan rejection

```mermaid
sequenceDiagram
    participant C1 as Repository A workflow
    participant C2 as Repository B workflow
    participant G as Governance
    participant D as PostgreSQL
    participant O as Orchestrator via Kafka
    participant A as OPA
    Note over G,O: Same team, quota 100 partitions, confirmed usage 90
    C1->>G: Apply adding 8 partitions
    C2->>G: Apply adding 8 partitions
    G->>D: Acquire team slot for request A (fencing token 81)
    G->>D: Try slot for request B
    D-->>G: Busy - persist queued work for B
    G->>O: SUBMIT_MANIFEST for A
    O-->>G: Plan A, current 90, projected 98
    G->>A: Evaluate plan A against quota 100
    A-->>G: ALLOW
    G->>D: Commit authorization A and outbox
    G->>O: AUTHORIZE_PLAN A with token 81
    O-->>G: Confirmed completion - current usage now 98
    G->>D: Complete A - safely release slot
    G->>D: Acquire slot for B (fencing token 82)
    G->>O: SUBMIT_MANIFEST for B with fresh state
    O-->>G: Plan B, current 98, projected 106
    G->>A: Evaluate plan B against quota 100
    A-->>G: DENY - quota exceeded
    G->>D: Reject B - release slot
```

The slot is a durable logical reservation, not a long-lived SQL transaction. It is held from authoritative apply planning through known execution completion; approval waits may release it and require reacquisition and revalidation. For topic capacity, enforce partition count across all team repositories, not topic count. Use the conservative execution peak (confirmed usage plus positive allocations) unless execution dependencies guarantee reductions first. The quota limit is owned by Governance; usage is factual backend state. Serialization covers this platform's writers only; external writers require additional reconciliation.

## 16. State changes between evaluation and execution

```mermaid
sequenceDiagram
    participant G as Governance
    participant D as PostgreSQL
    participant O as Orchestrator via Kafka
    participant S as Confirmed backend state
    G->>O: SUBMIT_MANIFEST
    O->>S: Read facts covered by state token v42
    O-->>G: PLAN_PROPOSED (plan A, digest A, token v42)
    G->>D: Commit valid authorization for plan A
    Note over O,S: Relevant state changes to v43 before dispatch
    G->>O: AUTHORIZE_PLAN A, expected token v42
    O->>S: Verify exact plan and current state preconditions
    S-->>O: Token v43
    O-->>G: PLAN_STALE - no actions dispatched
    G->>D: Invalidate authorization - mark plan stale
    G->>O: SUBMIT_MANIFEST - request replacement
    O-->>G: PLAN_PROPOSED (plan B, digest B, token v43)
    G->>D: Persist new plan attempt and schedule full evaluation
```

Backend state tokens must cover the relevant team aggregate, ownership, resource and principal dependencies, not just the submitted repository. The precondition check and acceptance of a plan must be coordinated with conflicting state transitions; otherwise a race remains between checking and dispatch. These are generic execution guarantees, not policy evaluation by Orchestrator.

## 17. Execution results — success, partial failure and unknown outcomes

```mermaid
sequenceDiagram
    participant G as Governance
    participant O as Orchestrator
    participant P as Processor
    participant CC as Confluent Cloud
    participant S as Confirmed state stores
    participant D as PostgreSQL
    G->>O: requests.manifest - AUTHORIZE_PLAN
    O->>O: Accept exact command once
    loop Eligible actions in dependency order
        O->>P: processor.request - original action ID and exact parameters
        P->>CC: Execute operation
        CC-->>P: Result or ambiguous outcome
        P-->>O: processor.response - action result
        O->>S: Record confirmed outcomes only
    end
    alt All actions confirmed successful
        O-->>G: response.manifest - MANIFEST_COMPLETED
        G->>D: Complete request, reconcile exemptions and release slot
    else Confirmed partial failure with no pending or unknown actions
        O-->>G: response.manifest - MANIFEST_FAILED + per-action evidence
        G->>D: Record partial result and reconcile confirmed successes
        G->>D: Release slot when safe
    else Unknown outcome or pending action
        O-->>G: Progress or uncertain execution state (if available)
        G->>D: Mark RECOVERY_REQUIRED - retain execution slot
    end
```

Do not pretend that a multi-action plan is a transaction across Confluent Cloud APIs. A failed overall request may have successfully created or changed resources. Governance tightens/removes exemptions only from confirmed individual results; it never copies or rewrites the aggregate resource inventory.

## 18. Asynchronous HTTP and Kafka reliability

```mermaid
sequenceDiagram
    participant C as Client workflow
    participant G as Governance REST or worker
    participant D as PostgreSQL
    participant K as Kafka
    participant O as Orchestrator
    C->>G: POST manifest with Idempotency-Key
    G->>D: TX - request, artifact and durable work
    Note over C,G: HTTP response is lost after commit
    C->>G: Retry same key and same payload
    G->>D: Find original request by scoped idempotency key
    G-->>C: Original request ID and status
    G->>D: TX - schedule planning and write outbox
    G->>K: Publish stable command ID
    K-->>G: Broker acknowledgment
    Note over G,D: Worker crashes before outbox acknowledgment update
    G->>D: Restart and reclaim pending outbox
    G->>K: Republish same command ID
    K->>O: Deliver command or replay
    O->>O: Deduplicate logical command and recover prior outcome
    O->>K: Publish stable response event ID
    K->>G: Deliver response
    G->>D: TX - inbox identity, domain changes and durable work
    D-->>G: Commit
    G->>K: Commit consumed offset
    opt Duplicate response after rebalance or replay
        K->>G: Deliver same event ID
        G->>D: Verify inbox identity and digest - no repeated transition
        G->>K: Commit offset safely
    end
```

HTTP idempotency is scoped by caller/operation and content digest; reuse with different content is a conflict. Kafka producer idempotence alone does not deduplicate logical operations across restarts. Preserve partition order and safe contiguous offset commits under concurrent processing. Poison records are durably quarantined and operator-visible, with stable-identity replay after correction. No additional application-level dead-letter topic is assumed.

## 19. Missing final result and recovery

```mermaid
sequenceDiagram
    participant G as Governance recovery worker
    participant D as PostgreSQL
    participant O as Orchestrator via Kafka
    G->>D: Find overdue published authorization
    G->>D: Mark RECOVERY_REQUIRED - keep team slot
    G->>O: requests.manifest - GET_PLAN_STATUS by original command ID
    O-->>G: response.manifest - PLAN_STATUS
    alt Confirmed terminal outcome
        G->>D: Reconcile results, exemptions and safely release slot
    else Still executing
        G->>D: Record progress and schedule next bounded check
    else Definitively not accepted and safe to abandon
        G->>D: Invalidate prior authorization after fencing/precondition checks
        G->>D: Schedule replanning if appropriate
    else Missing or uncertain outcome
        G->>D: Keep recovery state and slot - alert operator
    end
```

Do not release a slot or create a fresh conflicting execution merely because a timeout elapsed. A late original command must be unable to execute before the old authorization is abandoned. Recovery depends on durable backend command acceptance/outcome tracking and an enforceable expiry/fencing contract.

## 20. Standard team registration (not migration)

```mermaid
sequenceDiagram
    participant H as Platform registration workflow
    participant G as Governance
    participant A as OPA
    participant D as PostgreSQL
    participant O as Orchestrator via Kafka
    participant T as teams compacted topic
    H->>G: POST /api/v1/admin/teams (metadata, prefixes, optional quota overrides)
    G->>G: Authenticate platform administrator and validate structure
    G->>D: Persist registration request and durable work
    G-->>H: 202 + requestId
    G->>A: Evaluate registration and entitlement allocation
    A-->>G: ALLOW (happy path)
    G->>D: TX - pending profile, entitlements, audit and outbox
    G->>O: requests.manifest - REGISTER_TEAM (identity and metadata only)
    O->>T: Register team metadata idempotently
    O-->>G: response.manifest - registration result
    alt Confirmed success
        G->>D: TX - activate governance profile and complete registration
    else Failure or unknown outcome
        G->>D: Keep profile inactive - recover or fail explicitly
    end
    H->>G: GET request status
    G-->>H: Registration status
```

The registration workflow remains one client operation. PostgreSQL and Kafka are not in a single distributed transaction. Admission for normal resource applies requires successful backend registration and an active governance profile. Prefixes, quotas and exceptions are not forwarded to the backend. Migration/enrollment of legacy exemptions is outside this document.

## 21. Administrative context query (without materializing state)

```mermaid
sequenceDiagram
    participant H as Authorized administrator
    participant G as Governance
    participant D as PostgreSQL
    participant O as Orchestrator via Kafka
    participant S as Backend state stores
    H->>G: Request team usage or resource ownership information
    G->>G: Verify administrator or team-scoped read permission
    G->>D: Persist query correlation and durable request work
    G->>O: requests.manifest - GET_CONTEXT with requested fact scope
    O->>S: Resolve requested facts
    S-->>O: Confirmed facts and relevant versions
    O-->>G: response.manifest - CONTEXT_RESULT
    G->>D: Store query-specific result with retention
    G->>G: Verify response completeness and disclosure authorization
    G-->>H: Authorized factual result or status reference
```

`GET_CONTEXT` is a proposed generic discriminator, rather than one Kafka topic per query. Support a bounded wait if needed, with an asynchronous status fallback. This is also useful for checking whether a prefix is still in use or a referenced resource exists before changing governance configuration. A previous query snapshot is not permanent truth.

## 22. Configuration changes — prefixes, quotas and policy parameters

```mermaid
sequenceDiagram
    participant H as Platform administrator
    participant G as Governance
    participant D as PostgreSQL
    participant O as Orchestrator via Kafka
    participant A as OPA
    H->>G: Add or revoke prefix, change quota or policy parameter (expected revision)
    G->>G: Authenticate and authorize administrative operation
    G->>D: Read relevant current allocation and revisions
    opt Impact check needs resource facts
        G->>O: GET_CONTEXT - relevant usage or affected resources
        O-->>G: CONTEXT_RESULT - factual impact and state token
    end
    G->>A: Evaluate administrative policy with trusted context
    A-->>G: Decision and findings
    alt ALLOW and current preconditions
        G->>D: TX - lock guards, verify revision, update entitlement and audit
        G-->>H: Updated configuration revision
    else Conflict or denial
        G-->>H: Conflict or structured rejection
    end
    Note over G,A: Next evaluation uses new parameters - no bundle rebuild needed
```

For impact-sensitive revocations/reductions, coordinate with active applies and verify the factual snapshot before committing. Do not automatically grandfather violations created by later administrative changes. Prefix overlap/exclusivity, revocation while in use and quota-reduction policy are still implementation decisions; the diagram does not declare them settled. A prefix change is not a team metadata update in Kafka.

## 23. Ordinary exception administration and runtime revocation

```mermaid
sequenceDiagram
    participant H as Platform administrator
    participant G as Governance
    participant D as PostgreSQL
    participant A as OPA
    H->>G: Create scoped exception (policy, subject, scope, validity, reason)
    G->>G: Verify administrative privileges and validate grant definition
    G->>A: Validate policy eligibility and grant constraints
    A-->>G: ALLOW or DENY grant creation
    alt Grant allowed
        G->>D: TX - persist grant, increment profile revision, audit
        G-->>H: Exception ID and version
    else Grant denied
        G-->>H: Structured rejection
    end
    H->>G: Revoke exception with reason and expected revision
    G->>D: TX - revoke and increment revision under authorization guards
    G-->>H: Revoked
    Note over G,D: Any pending authorization attempt must validate captured revisions
    G->>D: Final authorization sees old revision or expired grant
    G->>A: Reevaluate with current eligible grants
    A-->>G: Current decision - no implicit bypass
```

A legacy exemption uses a different lifecycle from an ordinary exception. Both are managed in Governance, not in Rego code or the client manifest. Hard-deny rules are never bypassed; approval bypass is a separate explicit policy entitlement. The authorization boundary is the committed authorization/outbox transaction, with a bounded acceptance window. Revocation cannot atomically recall work already dispatched to Kafka or Confluent Cloud.

## 24. Policy bundle lifecycle — GitHub, Artifactory and runtime activation

```mermaid
sequenceDiagram
    participant M as Policy maintainer
    participant GH as GitHub policy repository
    participant CI as GitHub Actions
    participant AR as Artifactory
    participant G as Governance release management
    participant A1 as OPA sidecar replica 1
    participant A2 as OPA sidecar replica 2
    M->>GH: PR with Rego, data, tests and manifest roots
    GH->>CI: Trigger policy validation
    CI->>CI: Strict check, tests, namespace and combined-release compatibility
    CI-->>GH: Required check result
    M->>GH: Merge approved changes
    GH->>CI: Trigger bundle publication
    CI->>CI: Build changed bundles and generate immutable release manifest
    CI->>AR: Publish immutable artifacts, revisions and checksums/signatures
    CI->>CI: Promote tested release through protected environment
    CI->>AR: Update approved distribution references
    CI->>G: Select expected release for deployment realm
    par Independent bundle polling
        A1->>AR: Poll and fetch selected bundle artifacts
        AR-->>A1: Bundles
        A1->>A1: Validate and activate
    and Independent bundle polling
        A2->>AR: Poll and fetch selected bundle artifacts
        AR-->>A2: Bundles
        A2->>A2: Validate and activate
    end
    G->>A1: Local evaluation/readiness on replica 1
    A1-->>G: Active provenance
    Note over G,A2: Each Governance replica checks its own local sidecar
    CI->>G: Verify rollout and expected active revision set across replicas
    alt Expected tested release active
        G-->>CI: Verification passed
    else Mixed or unexpected revisions
        G-->>CI: Not ready for affected evaluations - retry or roll back
    end
```

Six bundles: `governance-core`, `governance-manifests`, `governance-naming`, `governance-quotas`, `governance-resources`, `governance-changes`. Each has disjoint `.manifest` roots and an independent revision. A tested release manifest identifies the compatible set. OPA does not atomically update multiple independent bundles or all replicas; verify exact provenance at both evaluation passes. The distribution reference mechanism and promotion/selection ordering must be implemented explicitly; Artifactory is not assumed to provide a native `current` pointer. Rollback selects a previously tested immutable release and verifies runtime activation; it does not overwrite versioned artifacts.

## 25. Local policy development and testing

```mermaid
sequenceDiagram
    participant H as Developer or local Admin UI
    participant G as Local Governance app
    participant B as Local bundle builder and endpoint
    participant A as Local OPA
    H->>G: Edit local policy draft
    G->>B: Validate and test using pinned OPA CLI
    B-->>G: Test result
    alt Valid bundle
        G->>B: Build and publish new local revision
        A->>B: Poll configured local bundle endpoint
        B-->>A: Bundle archive
        A->>A: Validate and activate
        G->>A: Verify loaded revision and evaluate test input
        A-->>G: Decision and findings
        G-->>H: Active revision and test report
    else Invalid bundle
        G-->>H: Validation errors - keep prior active revision
    end
```

Local editing is a development-only capability. Enterprise policy authoring is GitHub-controlled and UI editing is disabled. The runtime Data API and bundle ownership structure are identical in both environments.

## 26. Application CI/CD and OpenShift rollout

```mermaid
sequenceDiagram
    participant GH as Governance application repository
    participant CI as GitHub Actions
    participant REG as Container registry
    participant OS as OpenShift
    participant DB as PostgreSQL
    participant AR as Artifactory
    participant G as New Governance Pod
    GH->>CI: Approved merge or release
    CI->>CI: Maven build, unit/integration tests and security checks
    CI->>REG: Push immutable application image
    CI->>DB: Apply controlled compatible schema migrations
    CI->>OS: Deploy Governance and pinned OPA sidecar configuration
    OS->>REG: Pull images
    OS->>G: Start new Pod containers
    G->>DB: Initialize application and embedded Flowable engine
    G->>AR: OPA sidecar downloads approved bundle set
    G->>G: Verify required policy provenance and dependencies
    G-->>OS: Ready when service and policy checks pass
    OS-->>CI: Rollout status
    CI->>G: Smoke test REST and policy evaluation
    CI->>CI: Verify all replica revisions and report deployment result
```

Use protected environments, least-privilege credentials, controlled Flyway and Flowable schema upgrades, and compatibility across rolling replicas. Migration job placement and exact deployment conventions depend on the repository and OpenShift environment. Bundle publication is independent of application image deployment unless a changed policy contract requires coordinated release.

## 27. Request status lifecycle

```mermaid
stateDiagram-v2
    [*] --> RECEIVED
    RECEIVED --> VALIDATING_MANIFEST
    VALIDATING_MANIFEST --> WAITING_FOR_CONTEXT: Required facts absent
    WAITING_FOR_CONTEXT --> VALIDATING_MANIFEST: Context received
    VALIDATING_MANIFEST --> WAITING_FOR_PLAN: Admission allowed
    VALIDATING_MANIFEST --> PENDING_APPROVAL: Manifest approval needed (apply)
    VALIDATING_MANIFEST --> REJECTED: Denied
    VALIDATING_MANIFEST --> DRY_RUN_COMPLETED: Admission report only
    WAITING_FOR_PLAN --> VALIDATING_PLAN: Proposed plan received
    VALIDATING_PLAN --> PENDING_APPROVAL: Plan approval needed (apply)
    VALIDATING_PLAN --> READY_FOR_EXECUTION: Final allow and apply authorization committed
    VALIDATING_PLAN --> DRY_RUN_COMPLETED: Dry run report complete
    VALIDATING_PLAN --> REJECTED: Denied
    PENDING_APPROVAL --> VALIDATING_MANIFEST: Manifest approved - revalidate
    PENDING_APPROVAL --> VALIDATING_PLAN: Plan approved - refresh and revalidate
    PENDING_APPROVAL --> WAITING_FOR_PLAN: Replacement plan required
    PENDING_APPROVAL --> REJECTED: Rejected
    PENDING_APPROVAL --> EXPIRED: Deadline passed
    PENDING_APPROVAL --> CANCELLED: Safe cancellation
    READY_FOR_EXECUTION --> WAITING_FOR_PLAN: Backend confirms stale plan
    READY_FOR_EXECUTION --> EXECUTING: Matching execution acceptance
    READY_FOR_EXECUTION --> RECOVERY_REQUIRED: Acceptance uncertain
    EXECUTING --> COMPLETED: Confirmed success
    EXECUTING --> FAILED: Confirmed terminal failure
    EXECUTING --> RECOVERY_REQUIRED: Outcome unknown
    RECOVERY_REQUIRED --> EXECUTING: Running confirmed
    RECOVERY_REQUIRED --> COMPLETED: Success recovered
    RECOVERY_REQUIRED --> FAILED: Terminal failure recovered
    RECOVERY_REQUIRED --> WAITING_FOR_PLAN: Proven safe to replan
```

This is the client-facing request projection, not a replacement human-workflow engine. Transient pre-execution errors use bounded durable retries; confirmed unrecoverable pre-execution failure may transition to `FAILED`. Safe pre-execution cancellation and terminal transitions not shown for every state are guarded by the same invariants. An unknown outcome is never represented as ordinary failure or successful cancellation. Late events cannot roll back the current plan pointer or a confirmed terminal status.

## 28. Implementation contract summary

| Channel | Logical operations |
|---|---|
| Public REST | Submit full manifest, poll status, inspect authorized plans/findings, administer governance, submit approval decisions |
| `requests.manifest` | `SUBMIT_MANIFEST` (plan only), `AUTHORIZE_PLAN` (execute exact plan), `REJECT_PLAN` (discard), `GET_CONTEXT`, `GET_PLAN_STATUS`, existing team registration operation |
| `response.manifest` | `PLAN_PROPOSED`, `CONTEXT_RESULT`, `PLAN_STATUS`, `PLAN_STALE`, execution progress, final manifest outcome, registration outcome |
| `processor.request` / `processor.response` | Existing internal action and execution-status contracts |
| OPA Data API | `/v1/data/governance/core/evaluation/violations`, `/v1/data/governance/core/evaluation/decision` (stage discriminator, trusted context, provenance) |
| PostgreSQL | Request/plan/evaluation evidence; grants; team coordination; approval correlation; inbox/outbox; durable work; audit |
| Flowable Java API | Embedded process and task lifecycle, timers, history; transactional or recoverable domain integration |

### Implementation invariants

- No resource inventory tables or full compacted-topic materialization in Governance.
- Planning is read-only with respect to deployed resources and confirmed state. Only an authorized execute command may dispatch the exact stored Processor actions. Governance cannot filter a denied action out of the plan, mutate an action payload or regenerate a plan. Any change requires a new planning attempt and evaluation.
- Complete manifests replace the desired state of their defined repository scope, not the entire team.
- Team-wide quota validation uses confirmed facts and safe projected execution peak; no legacy quota exception is needed for the agreed initial quota strategy.
- Stage 1 admission never implies Stage 2 authorization. Deferred checks must be resolved before execution.
- Dry runs never execute, grant future capacity, or start human approval workflows.
- Ordinary grants and legacy exemptions are trusted server-side inputs; legacy grants are exact, non-worsening and incarnation-bound.
- Approval binds the exact target and current obligations; release of execution requires fresh evaluation and durable authorization.
- No missing OPA result, unknown bundle set, missing required factual context, stale plan or unknown execution outcome is interpreted as permission to execute.
- Kafka messages carry stable correlation/command/event identities, and retries are idempotent across restarts.
- No SQL transaction remains open while awaiting network calls or humans. Final authorization uses a short transactional freshness guard.

### Facts and decisions to verify before coding

1. Confirm whether the repository topic contains desired or confirmed state, and whether `teams.store` is authoritative confirmed applied state; quota and exemption lifecycle require confirmed facts.
2. Establish stable resource incarnation IDs, action IDs, actual executable payload/dependency schemas, effective after-state facts, canonical resource identity and plan digest rules, and the exact facts covered by the state token.
3. Inspect the real Kafka Streams topology, task/store locality, team-based routing, Avro schemas and logical command deduplication support.
4. Define trusted caller-to-team binding, repository ownership and required context at admission; authorize all plan/result reads.
5. Verify that all conflicting writes are coordinated through the platform, or design external-writer reconciliation and safe backend preconditions.
6. Confirm Flowable/Spring Boot compatibility and transaction integration, schema upgrade ownership, OpenShift SCC/probes and deployment credentials.
7. Finalize bundle promotion/reference mechanism and revision synchronization across replicas, prefix exclusivity/impact rules, quota scope and retention policy.
8. Verify the precise acknowledgment, discard, expiration, fencing and recovery contracts before enabling automatic retries after uncertain execution.

For detailed entity fields, SQL constraints, evaluation input/output and implementation phases, refer to the companion data-model specification. No source-code inspection or live deployment verification is implied by these diagrams.
