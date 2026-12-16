# Inclusive Gateway #103 implementation design

Status: approved by root for staged M2 implementation. Source contracts: [full issue](inclusive-gateway-spec.md), [M2/M3](inclusive-gateway-m2-m3-spec.md). Modeler ownership is separate. Production activation remains blocked until every integration and acceptance criterion passes.

## Existing boundaries

`ProcessInstanceStarter`, `ProcessExecutionEngine`, `ProcessNavigator` and the duplicate execution paths in `TaskService` currently advance node IDs. `TaskService.completeTask` locks its task before loading the process. `RabbitListenerService` accepts process/node completions, while worker `WorkerListener` derives its idempotency key from process/node. These paths cannot identify repeated occurrences.

`ProcessMessageNodeHandler` persists timer waits as `MessageSubscription`; `MessageTimeoutService` currently resumes by process/node. V12 makes subscriptions unique by process/node. V49 similarly makes active `ExtensionInvocation` unique by process/node, although invocation UUID/attempt/fence already provide a safe callback protocol. V48 makes decision pins unique by instance/node. `CallActivityHandler` clears the parent's current nodes and uses node-based `CallActivityMapping` to resume. All require model-2 integration.

## Ownership and schema

Append migrations after V50, never rewrite it. Add nullable occurrence linkage to tasks, subscriptions, worker requests, extension invocations, decision pins and occurrence-specific incidents; call mappings carry the parent occurrence. Composite process/token foreign keys prevent cross-process linkage. Legacy rows remain null without backfill; model-2 creation requires linkage, enforced by ownership/version guards. Process-level incidents remain possible without pretending to identify an occurrence.

Replace node uniqueness with partial legacy-null indexes and occurrence indexes. Preserve legacy uniqueness and callbacks, but allow independent same-node tasks, waits, decision pins, invocations and calls for model 2. Model-2 task/call creation is unique per occurrence. Runtime identities stay internal and do not replace public task/process IDs.

Persist model-2 execution work with a stable operation UUID, process/token ownership, kind, state, attempt/fence and immutable input/reference snapshot. Token creation and work scheduling commit together. An outbox carries recoverable dispatch and notifications; publishers lease committed records, publish outside process transactions and tolerate duplicate delivery. External service/AI/code/agent effects execute outside process locks, including currently synchronous paths.

## Execution and concurrency

A dedicated occurrence coordinator owns model-2 execution. Persisted instance version selects legacy or occurrence execution at every entry point; no node-level fallback. `currentNode` is a distinct projection of live executable/waiting token nodes. Successful logical operations retain their original transition/output IDs so duplicate application does not reevaluate routing against changed variables.

Resolve immutable ownership first, lock the process, then lock task/wait/work/invocation rows in stable ID order and revalidate authorization/state/attempt. Model-2 task completion changes the existing task-first order. Worker claims, result application and timeout/recovery follow the same process-first order. Avoid nested parent/child process locks: child completion commits a durable parent notification applied separately; cancellation propagates through durable commands. Child creation, mapping and start work commit together.

For OR join/split, check current marking and synchronize before evaluating the outgoing split under the same process lock. Persist successful operation identity and reuse its result before expression evaluation on replay. Invalid expressions/routes create safe occurrence-bound failure state without partial successors.

Each marking change increments a durable reevaluation generation and schedules continuation atomically. A bounded coordinator transaction processes work and fairly scans waiting OR joins, reloading marking before firing. Firing restarts the scan against changed marking. An unchanged complete pass reaches quiescence; budget exhaustion commits resumable continuation. Concurrent changes cannot clear newer pending work. No recursive execution or silent cycle truncation.

## Asynchronous correlation and lifecycle

- Human completion consumes its task's exact occurrence; claim/draft do not advance.
- Worker protocols carry operation UUID and attempt/fence, resolving backend-created durable work. Process/node-only callbacks remain legacy-only; missing model-2 identity fails safely.
- Extension messages keep the existing strict invocation UUID/attempt envelope; persisted invocation resolves the token and preserves fence semantics.
- Message inbox/correlation resolves exact subscription IDs. Timer expiration also uses subscription ID, not the current process/node timer key.
- Call completion resolves parent occurrence from its mapping; output mapping and resume apply once without suspending unrelated branches. Parent version selects its continuation, independently of child version.
- End consumes one occurrence. Completion requires no live marking or unfinished owned work/calls. Boundary handling invalidates only affected occurrences and their owned work. Stop/move cancel replaced work and schedule reevaluation. Retry retains occurrence/operation identity with appropriate attempt/fence; unknown external effects are not automatically replayed.

Root confirmed the existing node-based admin move selector applies to every live occurrence at the selected source node for model 2. Preserve multiplicity by creating one destination occurrence per replaced source, cancel only those sources' owned tasks/waits/attempts, and schedule reevaluation atomically. Model 1 and the public API remain unchanged.

## XML, rollout and evidence

Backend owns `BpmnXmlCodec`, deploy validation and stable sequence-flow/default references; the Modeler developer owns frontend codec/UI. Preserve native XML, layout and unrelated extensions; default conditions are ignored at runtime and diagnosed during authoring/import.

All production starts stay model 1 during intermediate delivery. Final activation changes every new regular/message/call-child start together after complete M2/M3 evidence. Existing model-1 instances never convert. Deploy migrations and compatible backend/workers, drain incompatible consumers, then activate admission. Rollback stops new admission and retains model-2-capable binaries for existing work; old binaries cannot process it safely.

Acceptance remains full AC-1 through AC-8: actual routing/work-count journeys, PostgreSQL migration/concurrency/rollback/reconstruction, broker redelivery, lifecycle/permissions and regression checks, XML/UI fixtures, full affected-module checks and independent exact-source QA. No unsupported path may be excluded silently from activation.

## Incremental evidence (not an activation gate approval)

- Persistence increment: V51 and `OccurrenceWorkStore` provide durable work/outbox leases and generation/cursor checkpoint primitives. PostgreSQL tests exercise rollback, concurrent leasing, expired-lease redelivery, reconstruction, stale-generation protection and deletion cleanup. An actual publisher and bounded fair join scanner remain pending.
- Linkage increment: V52 and internal entity fields preserve populated model-1 task/wait/job updates and enforce model-2 occurrence ownership. Targeted PostgreSQL checks passed. Existing process deletion still explicitly removes tasks before deleting the process; the legacy task FK was not broadened.
- Routing increment: `OccurrenceRoutingCoordinator.advance` is an internal completed-occurrence continuation, not a node-entry dispatcher. PostgreSQL-backed tests cover atomic conditional failure, distinct same-node successor work and replay after expression changes. The JPA repository is replaced with a test boundary that takes the real PostgreSQL process lock; complete application journeys remain pending.
- Recovery/scanning increment: V53 distinguishes durable occurrence materialization from notification publication. A SENT notification whose work remains unapplied can be requeued. Join scan progress stores its remaining candidates and generation; marking changes invalidate quiescence proof while preserving the rotation cursor. `OccurrenceJoinScanner` bounds each transaction and resumes persisted progress; scheduler/admission wiring remains pending.
- Production starters, legacy execution and callbacks remain model 1. Dispatcher, completion adapters, automatic join wakeup, lifecycle/child handling, external execution and full acceptance evidence are still required before admission can change.
