# Event-based Gateway #104 — implementation decisions

This design records the current-platform rules used to implement issue #104. The gateway uses BPMN 2.0 exclusive event-race semantics and the model-2 occurrence ledger from Inclusive Gateway #103.

## Supported shape

- Only the non-instantiating exclusive `eventBasedGateway` is supported. `eventGatewayType` is `Exclusive`; `instantiate` is false/default.
- The gateway requires at least two outgoing sequence flows. Each flow targets a distinct intermediate message-catch or timer-catch event. Each catch event has exactly one incoming flow from this gateway and exactly one outgoing flow.
- Conditions and default-flow references are invalid on the gateway's outgoing sequence flows. Receive Tasks, signal events, start-event variants, parallel/instantiating event gateways, and arbitrary activity targets remain unsupported.
- Message waits use the existing `MessageIntermediateCatchEvent` fields: message name, the first correlation-key expression, and existing payload mappings. No new message expression or mapping format is introduced.
- Timer waits use the existing relative `TimerEvent.properties.timeoutSeconds` value, which must be a positive integer. Date, cycle, and calendar timers remain unsupported.

## Runtime rules

- Every gateway traversal creates a fresh durable activation identity, including a loop re-entry. Outgoing waits and their occurrence tokens are materialized in the same PostgreSQL transaction as gateway entry so no event can win before all alternatives exist.
- Message and timer claims lock the process first, then the activation and wait row. The first eligible transaction to claim the activation wins; concurrent arrivals serialize on that process lock. Wall-clock event timestamps do not override commit/lock order.
- The winner's catch event continues through its outgoing flow. Only the winning message payload mapping is applied, in the same transaction as winner selection and routing.
- Losing subscriptions and notifications are durably cancelled; losing tokens, work and pending dispatches are invalidated. Duplicate or late claims become no-ops and cannot affect another activation.
- Message inbox deduplication, message correlation matching, timer timeout scheduling, and process/task authorization continue to use existing services. No new API endpoint or transport is introduced.
- Stop, manual movement, and deletion invalidate active gateway activations and owned waits through the same occurrence lifecycle boundary. A process failure pauses the model-2 instance under its existing recovery policy; it does not discard the activation or sibling waits needed for an authorized retry.
- New event-gateway graphs use model-2 execution. The global model-2 admission default remains unchanged; explicit operator opt-in is required until the preceding #103 delivery is merged and released.

## Error behavior and evidence matrix

| Area | Required outcome | Evidence |
| --- | --- | --- |
| Graph validation | Reject unsupported gateway mode, less than two alternatives, condition/default flows, duplicate target, non-catch target, or invalid catch arity before deployment/start | Validator tests; Modeler authoring and validation tests |
| Winner selection | Exactly one message/timer winner under transaction races; only winner's variables and route are committed | PostgreSQL race integration tests for message/timer, message/message, timer/timer |
| Recovery and duplicates | Persisted activation/waits survive service reconstruction; redelivery, stale timeout and late message cannot re-fire or reuse activation | PostgreSQL recovery/duplicate/re-entry tests |
| Cancellation | All losing waits, tokens and dispatch artifacts are terminal and cannot advance after winner, stop, manual movement or deletion | PostgreSQL lifecycle assertions |
| Compatibility | Existing message/timer, XOR/AND/OR, legacy active rows and BPMN XML remain valid | Full affected-module suites; migration compatibility test if schema changes |
| Modeler/XML | Native `eventBasedGateway` tag, exclusive mode, sequence-flow IDs and catch event definitions round-trip | Codec tests and browser author/edit/import/export/deploy test |
