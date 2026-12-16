# Inclusive Gateway #103 — M2/M3 end-to-end specification

Status: implementation-ready contract; activation is gated on the explicit integration prerequisites below. Source: [#103](https://github.com/Easy-BPM/easyBPM/issues/103); foundation reviewed at `852c725d8` / PR #105. Full semantics remain [AC-1–AC-8](inclusive-gateway-spec.md). Event-based #104 remains subsequent work. This document changes no application source.

## Confirmed foundation and remaining gap

M1 supplies `ExecutionTokenLedger.initialize/advance/fireJoin/cancel`, stable transition fingerprints, durable source/output identities and pure `InclusiveSplit`/`InclusiveMarking`. `fireJoin` locks the process, reloads marking and commits consumed/produced occurrences together; waiting does not reserve the transition UUID. The current marking is process-instance scoped, not an arbitrary nested-scope engine. Call activities already create separate process instances and must retain that boundary.

`ProcessInstanceStarter.startWithDefinition` still constructs model 1, assigns currentNode directly and invokes the node-ID execution engine. The engine/navigator and legacy task flows still advance node IDs rather than specific occurrences. XML codecs do not yet persist native default references. Therefore M1 is not production OR execution and cannot be activated by changing one constructor default.

## Activation and compatibility rules

- A1: Existing persisted instances retain model 1 for their entire remaining lifecycle, including callbacks/retries and returns from already running child instances. No conversion/backfill from currentNode and no operator/client model switch.
- A2: After all M2/M3 requirements pass, every NEW process start uses model 2, including existing stored BPMN XML, normal starts, message starts and newly created call-activity children. Runtime dispatch selects the stored instance version, never definition age or request shape. An old parent can receive a new-model child result through its legacy parent path; a new parent consumes its exact call occurrence independently of child version.
- A3: Until the entire integration is ready, production starters remain model 1. Intermediate implementation PRs may stay dormant; do not expose a partial activation flag or silently use model 1 for selected node types inside a model-2 instance.
- A4: executionModelVersion stays internal, excluded from API JSON and unwritable by external callers. currentNode remains a compatible projection of active node identities; the ledger alone owns occurrence multiplicity. Public process/task IDs and API permissions remain compatible.

## Runtime requirements and integration matrix

| Path | Required model-2 contract |
| --- | --- |
| Start / synchronous execution | Initialize start occurrences durably, retain incoming sequence-flow IDs, consume the exact occurrence once and create selected successors atomically. End consumes only its occurrence; process completion requires no live executable/waiting occurrence or unfinished scoped child work. |
| Human tasks | Each task binds to its execution occurrence. Completion locks task/process in the established consistent order and consumes only that occurrence. Duplicate completion cannot create another successor. Claim/draft do not advance marking. Two occurrences at the same node produce distinct authorized task IDs. |
| Async HTTP/service/AI/code/extension workers | Dispatch/result application retains durable occurrence and attempt identity. Committed work has a recoverable dispatch record; broker delivery is a hint. Duplicate/stale/late results cannot consume a different same-node occurrence. Existing extension invocation UUID/attempt/fence semantics remain authoritative and must bind to the execution occurrence. |
| Messages | Each wait/subscription belongs to one occurrence; message dedup/correlation and existing payload mapping apply atomically with that occurrence's transition. Never select the first live node sharing a node ID. Message-start creation initializes model 2. |
| Timers | Each scheduled wait belongs to one occurrence. Due/cancelled/stale/redelivered timer events transition once; late expiry cannot revive moved/stopped/deleted work. Existing persisted timer-message representation may be extended, not assumed to convey occurrence identity automatically. |
| Call activities | Persist parent occurrence identity on the call linkage. Child completion resumes exactly that call occurrence once; concurrent calls at the same BPMN node remain distinct. Preserve variable mappings, parent/child visibility and existing failure/cancellation policy. |
| Error/boundary handling | Consume/cancel the affected occurrence and its owned waits/work as existing boundary semantics require, then create boundary successors once. Do not cancel unrelated branches or reuse node IDs as execution identities. Only already-supported boundary types are in scope; do not silently add unsupported message/timer boundary semantics. |
| Incident / retry | Retry refers to the original failed occurrence and existing operation identity, with appropriate new attempt/fence. No duplicate successful transition or automatic replay of unknown external effects. Invalid routing causes a safe incident/failure with no partial successor set. |
| Stop / move / delete | Stop cancels all live marking and owned waits/attempts; deletion cascades durable foundation rows. Move follows existing administrative semantics but invalidates the specific replaced occurrences before creating new ones. Stale callbacks cannot revive cancelled work. Existing active version-1 instances use their legacy implementation. |

R1: All marking changes and downstream scheduling decisions commit under a consistent process lock. External effects run outside process transactions. If task/job creation cannot share that transaction, use committed recoverable dispatch state; do not leave a live token with lost work after a crash.

R2: Every async protocol must either carry a resolvable occurrence/attempt identity or map through an existing uniquely bound persisted record. A callback missing sufficient identity must not guess a model-2 occurrence; fail safely and retain diagnosable recoverable state. Legacy callback compatibility is selected by stored process version and existing validated job identity, not by trusting an arbitrary model-version field in a message.

R3: Reevaluate affected waiting OR joins after every committed marking transition, including branch termination elsewhere, error handling, move/cancellation and child completion. Acquire the process lock and reload marking before atomic `fireJoin`; a prior decision snapshot cannot authorize consumption. Reachability is conservative current-marking graph reachability avoiding the candidate join, not prediction from future conditions. Enabling one join changes the marking: continue bounded reevaluation until no eligible transition remains. Prevent recursion overflow/unbounded synchronous cycles through durable resumable scheduling; never truncate work silently.

R4: For combined join/split OR, synchronization precedes one outgoing-condition evaluation per successful firing. M1 `fireJoin` accepts caller-selected destinations and fingerprints them; integration must evaluate/select them under the same process lock against the intended committed variables, then invoke atomic firing. Persist/reuse stable transition identity for a logical attempt; waiting may retry the UUID, successful replay returns original outputs. Do not let post-success variable changes turn a legitimate callback replay into a different destination request.

R5: Nested and unstructured existing graphs, surplus arrivals, same-node multiplicity and loop reentry obey the full feature contract. Call-child process boundaries are separate markings. Embedded subprocesses/new scope types are out of scope. No paired split/join heuristic or incoming-count implementation may be called full OR.

## M3 graph, XML and Modeler contracts

X1: Persist native `inclusiveGateway default="sequenceFlowId"` and conditionExpression in both backend and frontend codecs. Internal default data must reference the stable flow ID; Modeler UID is not persisted as the BPMN reference. Preserve IDs, layout and unrelated EasyBPM extension data through import/edit/export/deploy.

X2: UI provides conditions per outgoing flow and one default selection, with visible default indication. Conditional nondefault branches all evaluate; unconditional nondefault branches always activate. Default activates only when none do. Its expression is not evaluated; prevent authoring a default condition and display actionable import guidance if external XML supplies one rather than silently applying it.

X3: Validate missing/duplicate IDs, broken source/target links, default-not-outgoing references, malformed expressions and gateway structure in both deploy validation and Modeler as applicable. No matching route/no default is runtime failure, never implicit completion. Expression failure cannot leave partially created branches. Retain existing expression language; no new script privileges.

X4: Support split, join and combined OR configurations, cyclic/nested/unstructured topology and multiple incoming flows from the same source through distinct flow IDs. Import/export must not rewrite OR into AND or reconstruct identity from target-node names. Existing XML without defaults stays readable and gains corrected routing for new model-2 starts; version-1 running instances preserve their historical route behavior.

## Persistence, operations and authorization

P1: Append the next migration after V50; do not edit the foundation migration. Add occurrence linkage to tasks, subscriptions, dispatch/invocation/call linkage as required, with process ownership constraints, indexes, cleanup and backfill rules. Legacy nullable linkages are valid only for model 1. Foreign keys and transactions must prevent cross-process references. Schema is chosen by developer after tracing each actual runtime record; absence of an occurrence column is not permission to use ambiguous node-ID lookup.

P2: Existing task visibility, ownership, deployment/start scopes and admin stop/move/retry permissions remain authoritative. No new unrestricted administration API, token mutation endpoint or external execution-model setter. No frontend-only security enforcement.

P3: Timeline records bounded routing selection, join waiting/firing and relevant occurrence identities/counts without variables, raw conditions, secrets or driver exceptions. A waiting join keeps its process live. Duplicate notifications must not duplicate successful firing/history. Runtime failures use safe existing failure/incident contracts with actionable fixed reason and bounded gateway/flow identity.

P4: Rollout requires compatible backend and workers and completed migrations before new model-2 starts. Drain or upgrade incompatible consumers before activation. Rolling back to a binary without model-2 integration while model-2 work exists is unsupported; stop new admission and retain durable records/artifacts. Version-1 preservation is not a migration of old token multiplicity. Document this operational boundary without inventing an automatic rollback/upgrade orchestrator.

## Acceptance traceability and test matrix

| Issue AC | Completion evidence required |
| --- | --- |
| AC-1 | Actual process runs for zero/one/two/all conditions, unconditional branches, explicit default and expression/no-route failure; no partial successors. Include typed values and combined join/split. |
| AC-2 | PostgreSQL journeys with subset activation, varied arrival order, a reachable upstream wait and an upstream branch ending elsewhere; join remains waiting until appropriate and then wakes without a manual action. |
| AC-3 | Nested/unstructured/cyclic fixtures, surplus tokens on one incoming flow, repeated same-node tasks and concurrent call occurrences, distinct flow IDs sharing a source, two loop iterations. Assert downstream work counts/identities, not only final status. |
| AC-4 | Concurrent task/callback arrivals, duplicate broker results/messages/timers, successful transition replay after variable changes, transaction rollback and restart-like reconstruction of marking/dispatch/waits. Exactly one successful firing per eligible arrival group. |
| AC-5 | Native XML default/condition round trips in both codecs, actual Modeler create/edit/import/export/deploy flow, invalid-reference/expression diagnostics and unchanged offline desktop behavior. |
| AC-6 | Stop/move/delete/incident/error-boundary/retry while a join waits; late callbacks/timers and child returns do not revive stale work. Full XOR/AND and extension/runtime HTTP regression suites pass. |
| AC-7 | Populated migration with active model-1 waits/jobs/calls; old callbacks continue legacy behavior. New regular/message/call-child starts use model 2 only after complete integration. Version omitted/unwritable in API; permissions/visibility and parent-child mappings preserved. |
| AC-8 | Backend and worker full tests, PostgreSQL/RabbitMQ integration, populated migration, Modeler lint/build and realistic UI/XML fixtures; independent exact-source QA and operational rollout guide. |

## Gaps, decisions and handoff

Implementation owner must first inventory the actual persisted correlation records and lock order for every path in the matrix. M1 does not yet provide production dispatcher identity, task/subscription/call linkage, waiting-join scanning or currentNode projection maintenance. Its process-scoped API cannot be assumed to support new embedded scopes. These are confirmed implementation gaps, not grounds to narrow #103.

No additional business decision is required for the stated complete contract. Activation is BLOCKED operationally until all paths have occurrence-safe identity and AC evidence; shipping a partial M2 must remain dormant. Before coding migrations, developer presents the linkage/schema/dispatch design and mixed-version rollout plan to root. If an existing node type cannot meet the model-2 contract, report it as a blocker instead of silently falling back or excluding existing XML. Unresolved engineering questions include bounded reevaluation scheduling, reliable dispatch persistence, and stable attempt identity across existing callback formats; developer chooses and documents designs satisfying the requirements.

Next role: easybpm_developer implements M2/M3, followed by independent easybpm_qa. Assumptions: supported existing node types continue working, existing supported scope boundaries remain, model-1 instances never convert, and #104 begins after full #103 approval. No application code or public issue acceptance checkboxes were changed by this specification.
