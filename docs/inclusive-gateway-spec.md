# Complete Inclusive Gateway (OR) — implementation specification

Status: READY FOR IMPLEMENTATION in the approved milestones below; the full feature remains incomplete until AC-1–AC-8 have evidence. Source: [Inclusive Gateway #103](https://github.com/Easy-BPM/easyBPM/issues/103), followed by [Event-based Gateway #104](https://github.com/Easy-BPM/easyBPM/issues/104). Next role: easybpm_developer, then independent easybpm_qa. No application code is changed by this document.

## Approved delivery milestones

M1 delivers the internal durable token/transition foundation and pure OR split/join decision logic. Existing instances migrate to execution model 1; existing starts and handlers keep model 1 behavior. Only tests construct new model-2 instances. The internal ledger rejects model 1. Execution model version is internal and excluded from public JSON; there is no enable flag, REST switch, token backfill or conversion of currentNode. See [M1 specification](inclusive-gateway-m1-spec.md). Its PR references #103 without closing it or claiming complete OR.

M2 integrates all runtime completions, callbacks, waits and lifecycle operations, then enables model 2 only for new starts, including new starts of existing XML. In-flight model-1 instances preserve legacy behavior. M3 delivers native XML default/conditions and Modeler authoring/validation plus full acceptance evidence. M2/M3 may ship together before activating complete OR behavior. Event-based #104 remains queued until #103 is complete; no new feature UI/runtime behavior is promised by M1.

## Observed baseline

`GatewayService` implements XOR routing and an AND arrival counter; Inclusive currently falls through to all outgoing targets without evaluating its conditions. `ProcessNavigator` recognizes waiting only for ParallelGateway. `ProcessTokenState.advance` removes all matching node IDs and applies `distinct()`, losing token multiplicity and incoming-flow identity. `ProcessExecutionEngine` recursively executes destination node IDs. Task completion obtains task/process update locks, but several runtime handlers advance the process, so fixing only GatewayService is insufficient.

Both XML codecs recognize inclusiveGateway and sequence-flow conditionExpression. Neither inspected codec persists the native gateway `default` sequence-flow reference. Modeler edges carry condition strings but no native default-flow selection. Existing deployment persists BPMN XML and validates converted internal JSON in a transaction.

## User journey and rules

An author places an OR gateway, adds independently evaluated outgoing conditions and optionally selects one default sequence flow. At runtime all matching nondefault flows activate. An unconditional nondefault flow always activates. Default is considered only when no other flow activates; any condition attached to the default is ignored for routing and authoring should prevent it. A configured default is a flow ID, never a target node ID. No match and no default is a controlled routing failure, never successful process completion. Expression errors fail atomically rather than activating a subset.

A converging OR gateway synchronizes available tokens without waiting for branches that were not activated. It becomes enabled when at least one incoming flow has an available token and no currently unmarked incoming flow can still receive a token through an active execution path that avoids passing through this gateway. Reachability must inspect the durable current marking, not infer future routing from current variable values. Static sequence-flow reachability is conservative while a token remains upstream. Reevaluate waiting joins when the marking changes, including branch completion/cancellation; otherwise a previously reachable branch that finishes elsewhere can leave a join waiting forever.

Consume one available token per marked incoming flow for each enabled firing; retain surplus tokens for subsequent firings. A combined join/split gateway performs synchronization first and then evaluates its outgoing conditions once per firing. Never merge different process/subprocess scopes. Loops represent new arrivals/firings, not reuse of a global count. Nested and unstructured diagrams must follow the same reachability rule; a paired split/join heuristic is not a substitute for full OR semantics.

## Functional requirements

- FR-1: Implement conditional split, unconditional nondefault routes, explicit default, controlled no-route and atomic expression failure. Conditions use the existing supported expression dialect; no new expression execution privileges are granted.
- FR-2: Implement converging/combined OR using durable incoming-flow and token-occurrence identity. Waiting state must survive restart; pending joins keep the process alive. Wakeup must respond to every relevant marking transition.
- FR-3: Preserve token multiplicity, process scope and firing identity under nested gateways, cycles and concurrent arrivals. Public currentNode remains a compatible node-list projection; it must not be the sole authoritative token identity when multiple occurrences share a node.
- FR-4: All relevant entry/advance paths participate: start, synchronous tasks, human completion, asynchronous result/callback, messages, timers, call-activity return, error boundaries, retry, stop, move and deletion. Durable locking/idempotency must prevent redelivery or competing transactions from creating duplicate arrivals or downstream work. Cancellation invalidates the corresponding live executions/arrivals.
- FR-5: Persist native `<bpmn:inclusiveGateway default="flow-id">` and `<bpmn:conditionExpression>` in both directions, keeping IDs stable and unrelated XML extension data compatible. Reject a missing/default-not-outgoing reference. No vendor-only replacement for native default semantics.
- FR-6: Modeler exposes outgoing conditions and one explicit default selection, clear labels and validation. An imported valid default survives label/layout editing, export and deployment. Web and desktop remain server-compatible/offline-capable as applicable.
- FR-7: Validate structural errors before deployment; report gateway/flow identity and fixed actionable reason without raw expression exception text or variable values. Runtime no-route/expression failure follows the existing incident/failure contract with no partial branch creation. Existing authorization governs deploy/start/tasks/incident retry; no new endpoint or bypass.
- FR-8: Timeline distinguishes routing and waiting/firing with bounded gateway/flow IDs and counts. Waiting does not emit repeated completion records. Diagnostics must not expose variable snapshots or credentials.

## Runtime foundation and persistence constraints

Full semantics require an authoritative marking that distinguishes execution occurrence, incoming flow, scope and consumed/cancelled state. The current distinct node-ID list cannot supply this. The developer may choose the smallest coherent persistence design satisfying the rules; a counter or a split-selected-flow list alone does not. Append the next actually available Flyway version after inspecting migration numbering numerically; never modify an applied migration. Cover populated upgrade, uniqueness, indexes, deletion cleanup and rollback.

Existing definitions remain immutable. New starts of existing XML receive the corrected semantics. An upgrade cannot manufacture lost historical token multiplicity for already running ambiguous definitions. Preserve the current legacy execution representation for such active instances under an explicit compatibility/version strategy, or require an operator-drained cutover; do not silently reinterpret in-flight state or claim a lossless backfill. This is an implementation compatibility decision to present explicitly to the coordinator before migration coding. Historical completed state remains readable.

No new business REST operation is needed. Keep controller/frontend DTOs stable, including currentNode projection. Database state is authoritative; Rabbit notifications are hints, not a source of token truth. Token changes, join claims and downstream scheduling decisions commit atomically under the existing process locking order. Do not execute external side effects while holding a process lock.

## Scope boundaries

Included: split, converge and combined Inclusive Gateway; durable marking needed by their supported execution paths; Modeler/XML/deployment validation; runtime failures/observability; compatibility and tests. Excluded: Event-based Gateway implementation, multi-instance authoring, new subprocess types, Complex Gateway, automatic external-effect rollback, changes to authentication, and unrelated Action Pack fixes. Existing supported scopes are covered; no new subprocess feature is invented. If any existing valid graph must be excluded, it must fail explicitly at deployment and be approved as a scope reduction before implementation proceeds; do not label structured-only support complete.

## Acceptance and test matrix

| ID | Observable acceptance | Required evidence |
| --- | --- | --- |
| AC-1 | Given one/two/all/no true branches, OR activates exactly the correct nondefault set; default runs only for no match; no-match-without-default and invalid expression fail without partial activation. | Unit and actual process integration, including typed null/boolean/numeric/nested variables. |
| AC-2 | Given several incoming flows but only a subset activated, join waits for reachable active arrivals and proceeds without waiting for inactive branches. | Actual PostgreSQL tests for one/two/all selected branches, reversed arrival order and branch ending elsewhere. |
| AC-3 | Given nested, combined, unstructured and looping OR paths, join activation follows current-marking reachability; surplus occurrences remain distinct and downstream work is created once per valid firing. | Graph fixtures including same-node multiplicity, incoming surplus, cycles and two iterations. |
| AC-4 | Given simultaneous/duplicate arrivals, rollback, retry, callback redelivery or restart, durable state produces the same correct marking with no double task/advance. | PostgreSQL concurrency/barrier tests, restart-like reconstruction and transaction rollback evidence. |
| AC-5 | Given XML with native default and conditions, import/edit/export/deploy preserves references; invalid defaults and malformed graphs fail with actionable errors. | Both codec round trips, real Modeler authoring test and backend deployment tests. |
| AC-6 | Given active waiting joins, stop/move/delete/error paths cancel or resume the right executions and cannot revive stale work; unrelated parallel/XOR branches remain correct. | Lifecycle, task/message/timer/worker/call-activity regressions and failure tests. |
| AC-7 | Given existing persisted definitions/data, upgrade and compatibility strategy preserve readable history and avoid inventing missing active token state; existing permissions remain enforced. | Populated migration/legacy fixtures, authorization checks, explicit cutover documentation. |
| AC-8 | Affected module checks pass and independent QA reports no blocking defect against the exact source. | Backend/worker full tests, Modeler lint/build and realistic UI/XML fixture; AC-mapped report. |

## Event-based follow-up

The next issue should reuse durable execution/wait identity, cancellation, transactional winner selection and restart recovery established here. It introduces competing message/timer subscriptions and one committed winner; it must not be implemented by reusing OR condition evaluation or interpreting first notification arrival as durable success. Signal events remain separate until supported.

## Handoff

Assumptions: BPMN OR semantics and existing supported scope boundaries are the desired behavior; exact XML conditions/default references are authoritative; production code changes are owned by developer, approval by independent QA. Root must approve the explicit active-instance compatibility strategy before migration implementation. No unresolved business question blocks specification; implementation cannot silently reduce graph coverage. Artifacts: this specification and PM-published component issues. Next: developer proposes marking/cutover design, implements with AC evidence, then QA.
