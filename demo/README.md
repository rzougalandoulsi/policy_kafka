# Governance demo: presenter guide

A 15 minute demo of how Governance decides on a team's request for Kafka resources.
It runs on the local stack; the Orchestrator and the Processor are played by simulators.

Opening sentence: **"A team asks for Kafka resources in a file. Governance answers yes, no, or
ask a human, and keeps the proof."**

## What is in this folder

| File | Use |
|---|---|
| `setup.sh` | Builds and starts everything from nothing, loads the policies, prepares `team-a`. Run it before the session. |
| `reset.sh` | Back to the starting point without rebuilding. About one minute. |
| `run.sh <step>` | Submits the manifest of a step as `dev-1` and follows the request. |
| `approve.sh` | Votes on the approval of the last request (`approver-1` by default). |
| `manifests/` | One file per step. Steps `01` to `03` are the main run, `q1` to `q3` are for questions. |
| `fallback.html` | A recorded run of the main steps. Present from it if the stack is not available. |
| `../docs/flow-animation.html` | Animated explainer of the same scenarios. Opens from disk. |

## Before the session

1. `demo/setup.sh` (first time: several minutes, because it builds the jars and the images).
   It removes the containers of any earlier run with their data, then prints an `approver-1` token.
2. Open three windows:
   - a terminal in the repository root, font size large enough for the room;
   - the console at http://localhost:3000, "Sign in with OIDC" (you are `admin-1`);
   - `docs/flow-animation.html`, on the "Happy path" scenario.
3. Optional, to approve in the console instead of the terminal: open http://localhost:3000 in a
   second browser profile and paste the `approver-1` token in the token form. An admin cannot vote.
4. Open `demo/fallback.html` in a tab, in case the stack fails.
5. If you rehearsed, run `demo/reset.sh` so the room sees an empty system.

The Requests page lists open requests by default. `run.sh` prints the link to each request;
use that link.

## The run

| Min | Step | Do | Show | Say |
|---|---|---|---|---|
| 0-2 | Intro | Play "Happy path" in the explainer | Team, Governance, OPA, Orchestrator, Processor | The request is checked twice: the file, then the exact plan of changes. Nothing is executed without a recorded decision. |
| 2-5 | 1. Accepted | `demo/run.sh 01` | The request link: plan, two ALLOW decisions | A valid request goes straight through, with no human involved. |
| 5-6 | 2. Refused | `demo/run.sh 02` | The reason in the terminal | Refused at once, with a reason the team can act on. Nothing reached Kafka. |
| 6-8 | 2b. Exception | Console: Exceptions, New exception (values below), then `demo/run.sh 02` | The request link: the finding is recorded as exempted | A rule can be lifted for one team, one scope and a limited time, by an admin, with a reason. |
| 8-9 | 2c. Hard refusal | `demo/run.sh 02c` | "no exception can lift this" | Some rules have no way around them. |
| 9-10 | 3. Needs approval | `demo/run.sh 03` | Console: Approvals, open the case | Deleting a production topic waits for a human. Nothing has been sent for execution. |
| 10-13 | 3b. Approve | `demo/approve.sh approve --as dev-1`, then `demo/approve.sh` | The request link: three decisions | The requester cannot approve their own request. After the vote the policies run again with the approval as evidence. |
| 13-15 | Evidence | Console: Audit, filter on the request id | The ten entries of the last request | Every step is recorded: who asked, what was decided, by which policy release, who approved. |

Values for the exception form (step 2b):

| Field | Value |
|---|---|
| Policy | `AUTHORIZED_PREFIX_REQUIRED` |
| Team | `team-a` |
| Environment | `development` |
| Resource pattern | `billing.*` |
| Expires at | 7d |
| Reason | Billing topics are being migrated to the team prefix |

### What each audience should take away

| Step | Application teams | Managers | Platform engineers |
|---|---|---|---|
| 1. Accepted | A correct file needs nobody's help. | Routine changes cost no review time. | Two OPA evaluations, one authorization, commands through an outbox. |
| 2. Refused | The answer says which rule and why. | Rules are applied the same way to everyone. | A stage 1 denial writes no command; the Orchestrator never hears of it. |
| 2b. Exception | There is a way to ask for a justified deviation. | Deviations are scoped, dated and named. | Grants are matched in Rego and checked again before authorising. |
| 2c. Hard refusal | Admin roles are never granted this way. | Some risks are not negotiable. | A finding that accepts no grant kind. |
| 3. Approval | Risky changes wait; you are told why. | A second person decides, and it cannot be the requester. | The vote does not release the plan; a re-evaluation with evidence does. |
| Evidence | You can see what happened to your request. | An audit answer exists for every change. | Append-only `audit_event`, decisions and findings are never purged. |

## Scenarios for questions

| Question | Do | Expected |
|---|---|---|
| What if the policy engine is down? | `docker compose -f deploy/docker-compose.yml stop opa`, `demo/run.sh 01 --key outage`, then `docker compose -f deploy/docker-compose.yml start opa` and the same `run.sh` command again | 503: nothing is let through. After the restart the same key completes, and the request shows the failed attempt next to the ALLOW. |
| What if one change fails? | `demo/run.sh q1` | FAILED, "1 of 2 actions failed". The Processor simulator fails names starting with `team-a.fail`. |
| What if CI sends the same request twice? | `demo/run.sh 01 --key twice`, twice; then `demo/run.sh 02c --key twice` | 200 the second time, nothing new started. 409 for another file with the same key. |
| Can a team try before applying? | `demo/run.sh q1 --dry-run` | DRY_RUN_COMPLETED, PLAN_WOULD_BE_AUTHORIZED. Nothing is executed. |
| Can an approver say no? | `demo/run.sh q2`, then `demo/approve.sh reject` | PENDING_APPROVAL_STAGE1, then STAGE1_DENIED. |
| Are there limits per team? | Console: Teams, team-a, set the topics quota to 5; then `demo/run.sh q3` | PLAN_REJECTED, `TEAM_QUOTA_EXCEEDED`, with the usage before and after. |
| Can a new rule be tried without blocking? | Console: Policy configuration, new version with a policy in shadow mode, activate; submit a request that breaks it | The request passes; the finding is on the Shadow findings page. Not rehearsed with these scripts. |

Run `demo/reset.sh` after the outage or quota scenarios if you will present again.

## Do not promise

- A real Orchestrator or Processor: only simulators exist, and they are not in the published repository.
- Quota reservations: removed. One request per team executes at a time instead.
- Creating resource exemptions: they can be viewed and revoked only.
- Signature checks on policy bundles: only in release mode on OpenShift, not on this stack.
- Resource types other than topics, identity pools and RBAC bindings.
- Warnings: no rule emits one.

## If something goes wrong

| Symptom | Cause | Do |
|---|---|---|
| `HTTP 503 POLICY_EVALUATION_UNAVAILABLE` | OPA does not run the release yet, or is stopped | `curl -s localhost:8080/actuator/health/readiness`; wait, or `demo/reset.sh` |
| A request stays in SUBMITTED | The simulators are not running | `demo/reset.sh` |
| Results differ from this guide | State left from a rehearsal | `demo/reset.sh` |
| `token.sh` fails | The stack is not up | `demo/setup.sh --no-build` |
| Nothing works | | Present from `demo/fallback.html` |

`docker compose ps` shows the console as "unhealthy" although it serves pages; the health check
inside that container cannot reach `localhost`. It does not affect the demo.
