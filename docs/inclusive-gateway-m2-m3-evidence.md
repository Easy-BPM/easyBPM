# Inclusive Gateway #103 — M2/M3 evidence

Status: implementation and broad module suites pass; issue acceptance is **not yet complete**. Model-2 admission stays disabled by default (`easybpm.occurrences.admission-enabled=false`) until the remaining evidence below is closed. This report distinguishes existing test evidence from unverified acceptance; a green module suite is not a substitute for the requested scenarios.

## Evidence currently present

| Criteria | Evidence | Coverage boundary |
| --- | --- | --- |
| AC-1 | `OccurrenceRoutingCoordinatorIntegrationTest` — `postgres OR journeys wait for selected arrivals and recover after service reconstruction`; `InclusiveGatewayXmlTest` | PostgreSQL process journeys cover selected branches, native default when no condition matches, surplus occurrences and combined join/split. Gateway condition unit tests cover boolean, decimal, null and nested JSON values. |
| AC-2 | `OccurrenceRoutingCoordinatorIntegrationTest` — PostgreSQL OR journeys | Covers arrivals in reverse order, an upstream reachable active token, service reconstruction while waiting, selected subsets and a branch ending elsewhere. |
| AC-3 | `OccurrenceRoutingCoordinatorIntegrationTest` — PostgreSQL OR journeys | Covers nested joins, two loop iterations, surplus occurrences on one incoming flow, and combined join/split. |
| AC-4 | `OccurrenceWorkStoreIntegrationTest`; `OccurrenceNotificationBrokerIntegrationTest`; `OccurrenceRoutingCoordinatorIntegrationTest`; `OccurrenceLifecycleIntegrationTest` | Covers persistence/recovery, concurrent OR arrivals under barriers, replay, lifecycle invalidation, and exact occurrence retry while preserving a waiting join arrival. Duplicate message/timer/callback races are not all covered as a single gateway journey. |
| AC-5 | Backend `InclusiveGatewayXmlTest`; Modeler `utils/bpmnXml.test.ts` (4 cases); `qa-processes/processes/qa-inclusive-gateway-default.bpmn` | Native default/condition codec and Modeler round trips/diagnostics are covered. A browser-driven author → edit → deploy journey is not automated. |
| AC-6 | `OccurrenceNodeEntryIntegrationTest`, `OccurrenceWorkStoreIntegrationTest`, `OccurrenceLifecycleIntegrationTest`; existing task/message/timer/call-activity tests | Covers stop/move/delete invalidation, late work fencing, exact occurrence retry and error-boundary occurrence resolution. Dedicated full XOR/AND regression evidence still requires independent QA review. |
| AC-7 | `OccurrenceWorkStoreIntegrationTest` — Flyway target V50 populated legacy task/message/worker rows then latest migrations; `ProcessInstanceStarterTest`; `CallActivityIntegrationTest` | Legacy rows remain version 1; a model-1 parent resumes through the legacy path after starting a model-2 child. Dedicated permission/visibility assertions still need review. |
| AC-8 | `./gradlew.bat test :worker:test --no-daemon` passed; Modeler lint, codec tests and build passed in the preceding validation; independent QA re-review pending | Full backend/worker suite passes. Acceptance remains open until independent QA re-reviews the current diff and remaining UI/authorization evidence is resolved. |

## Admission and compatibility guard

- Model-2 admission is disabled by default in `application.yml` and the starter fallback.
- If an operator explicitly enables it, regular starts preflight the graph before saving an instance; model-2 call activity preflights the child graph before saving the child/mapping. Admission repeats the check before creating durable start occurrences.
- Graphs containing node types without occurrence adapters fail with an explicit unsupported-node error; they are not silently approximated.
- Model-1 instances retain their stored execution version. No token backfill or conversion of their `currentNode` projection is performed.

## Remaining work before issue completion

1. Add duplicate task/callback/message/timer delivery assertions and a complete gateway journey covering those races.
2. Close explicit authorization/visibility and full legacy XOR/AND regression evidence in independent QA.
3. Add or record a realistic Modeler author/edit/import/export/deploy test. Browser automation could not reach the local Modeler in this environment, so visual interaction remains unverified.
4. Have independent QA re-review the exact final source and update this report with its verdict.

Until these items pass independent QA, leave the issue open and keep the admission flag off in production.
