# Inclusive Gateway #103 — M2/M3 evidence

Status: implementation and broad module suites pass; issue acceptance is **not yet complete**. Model-2 admission stays disabled by default (`easybpm.occurrences.admission-enabled=false`) until the remaining evidence below is closed. This report distinguishes existing test evidence from unverified acceptance; a green module suite is not a substitute for the requested scenarios.

## Evidence currently present

| Criteria | Evidence | Coverage boundary |
| --- | --- | --- |
| AC-1 | `OccurrenceRoutingCoordinatorIntegrationTest` — `atomic routing creates recoverable same-node work and replays without reevaluation`; `InclusiveGatewayXmlTest` | PostgreSQL-backed coordinator verifies atomic condition failure, no partial marking, same-target multiple flows and replay. Does not yet demonstrate a complete process journey for all true/false/default/null/numeric expression combinations. |
| AC-2 | `OccurrenceRoutingCoordinatorIntegrationTest` — waiting join, bounded scan, marking-change wake-up | Exercises waiting and reevaluation against PostgreSQL; comprehensive selected-subset and reversed-arrival actual journeys, including a branch ending elsewhere, remain unproven. |
| AC-3 | `OccurrenceRoutingCoordinatorIntegrationTest` — cycles, bounded scan; token ledger unit/integration coverage | Cycle identity and repeated scanning are present. Nested/unstructured diagrams, surplus arrivals on one incoming flow, and two end-to-end loop iterations with downstream work counts remain unproven. |
| AC-4 | `OccurrenceWorkStoreIntegrationTest` — rollback, reconstructed store, concurrent lease race and recovery; `OccurrenceNotificationBrokerIntegrationTest` — redelivery; `OccurrenceRoutingCoordinatorIntegrationTest` — replay | Verifies several persistence/idempotency mechanisms. Simultaneous runtime arrivals under barriers, full restart reconstruction of an active gateway journey, duplicate message/timer/callback races and retry-after-rollback journey are not all covered together. |
| AC-5 | Backend `InclusiveGatewayXmlTest`; Modeler `utils/bpmnXml.test.ts` (4 cases); `qa-processes/processes/qa-inclusive-gateway-default.bpmn` | Native default/condition codec and Modeler round trips/diagnostics are covered. A browser-driven author → edit → deploy journey is not automated. |
| AC-6 | `OccurrenceNodeEntryIntegrationTest`, `OccurrenceWorkStoreIntegrationTest`, existing task/message/timer/call-activity tests | Entry and cancellation primitives are tested; active-join lifecycle matrix for stop/move/delete/error/retry plus late callbacks/timers and full XOR/AND regressions needs explicit coverage. |
| AC-7 | `OccurrenceWorkStoreIntegrationTest` — Flyway target V50 populated legacy task/message/worker rows then latest migrations; `ProcessInstanceStarterTest` — model-2 graph preflight | Populated model-1 wait/job rows remain version 1 and usable through the migration test. Dedicated permission/visibility assertions and an active legacy parent/new child compatibility journey remain unproven. |
| AC-8 | `./gradlew.bat test :worker:test --no-daemon` passed; Modeler lint, codec tests and build passed in the preceding validation; independent QA performed | AC-specific gaps above remain; QA verdict is `CHANGES_REQUESTED`, so this criterion is not met. |

## Admission and compatibility guard

- Model-2 admission is disabled by default in `application.yml` and the starter fallback.
- If an operator explicitly enables it, regular starts preflight the graph before saving an instance; model-2 call activity preflights the child graph before saving the child/mapping. Admission repeats the check before creating durable start occurrences.
- Graphs containing node types without occurrence adapters fail with an explicit unsupported-node error; they are not silently approximated.
- Model-1 instances retain their stored execution version. No token backfill or conversion of their `currentNode` projection is performed.

## Remaining work before issue completion

1. Add PostgreSQL actual-process journeys for subset OR joins, reversed arrival order, branch ending elsewhere, nested/unstructured graphs, surplus same-incoming tokens, and two loop iterations with downstream work identity/count assertions.
2. Add barrier-driven concurrent arrivals and duplicate task/callback/message/timer delivery tests, then restart-like recovery of an active waiting OR journey and retry/rollback assertions.
3. Add active-join lifecycle coverage for stop/move/delete/error/retry and late-result non-revival; include full legacy XOR/AND regression evidence.
4. Add a mixed-version active model-1 parent/new model-2 child journey and explicit authorization/visibility regression evidence.
5. Add or record a realistic Modeler author/edit/import/export/deploy test, and have independent QA re-review the exact final source.

Until these items pass independent QA, leave the issue open and keep the admission flag off in production.
