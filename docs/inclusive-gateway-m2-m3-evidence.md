# Inclusive Gateway #103 — M2/M3 evidence

Status: implementation and validation evidence are complete; independent QA returned `APPROVED_FOR_HUMAN_REVIEW`. Issue #103 remains open for human review. Model-2 admission stays disabled by default (`easybpm.occurrences.admission-enabled=false`) until an operator explicitly enables it after review.

## Acceptance evidence

| Criteria | Evidence | Coverage boundary |
| --- | --- | --- |
| AC-1 | `OccurrenceRoutingCoordinatorIntegrationTest` — PostgreSQL OR journeys; `InclusiveGatewayXmlTest` | Selected branches, native default when no condition matches, surplus occurrences, combined join/split, and boolean/decimal/null/nested JSON conditions. |
| AC-2 | `OccurrenceRoutingCoordinatorIntegrationTest` — PostgreSQL OR journeys | Reverse arrival order, an upstream active token, recovery after coordinator reconstruction while a join is waiting, selected subsets, and a branch ending elsewhere. |
| AC-3 | `OccurrenceRoutingCoordinatorIntegrationTest` — PostgreSQL OR journeys | Nested joins, repeated loop iterations, surplus occurrences, and combined join/split. |
| AC-4 | `OccurrenceWorkStoreIntegrationTest`; `OccurrenceNotificationBrokerIntegrationTest`; `OccurrenceRoutingCoordinatorIntegrationTest`; `OccurrenceLifecycleIntegrationTest` | PostgreSQL-backed work reconstruction and lease/race handling, concurrent OR arrivals, replay, lifecycle invalidation, retry fencing, and duplicate model-2 human-task and worker-result delivery. Duplicate callback delivery leaves one successor occurrence/work record. Timer/message lifecycle behavior is additionally covered in the existing notification/lifecycle integration tests. |
| AC-5 | `easy-bpm-modeler/tests/inclusive-gateway-ui.mjs`; `utils/bpmnXml.test.ts`; `InclusiveGatewayXmlTest`; QA BPMN fixture | Browser flow creates the Inclusive Gateway and end nodes from the palette, draws outgoing routes, selects the default route and enters a condition in the UI, edits a node label, exports/re-imports BPMN, and checks deploy request serialization. Backend and codec round trips are also covered. The browser test intercepts authentication and deployment APIs; it validates the visual editor and request payload without publishing to a live server. |
| AC-6 | `OccurrenceNodeEntryIntegrationTest`, `OccurrenceWorkStoreIntegrationTest`, `OccurrenceLifecycleIntegrationTest`; existing task/message/timer/call-activity tests | Stop/move/delete invalidation, late-work fencing, exact occurrence retry and error-boundary resolution. Existing XOR/AND process regression coverage remains part of the full backend/worker suite. |
| AC-7 | `OccurrenceWorkStoreIntegrationTest` — populated Flyway V50 to current migration; `ProcessInstanceStarterTest`; `CallActivityIntegrationTest` | Active model-1 instances and task, message subscription, worker request, parent/child process and call-activity mapping rows are present through migration. Tests assert model-1 execution version and nullable token identity remain unchanged, legacy rows remain updateable, and call mappings/JSON survive. Existing model-1 parent/model-2 child coverage verifies legacy continuation. |
| AC-8 | Full suites and Modeler checks below; independent QA re-review | All required checks passed. QA found no blocking defects in the reviewed final diff. |

## Validation run

- `./gradlew.bat test :worker:test --no-daemon` — passed.
- `npm run lint` in `easy-bpm-modeler` — passed.
- `npm run test:bpmn-codec` in `easy-bpm-modeler` — 4 tests passed.
- `npm run test:inclusive-gateway:ui` in `easy-bpm-modeler` — passed, author/edit/import/export/deploy request flow.
- `npm run build` in `easy-bpm-modeler` — passed; Vite reports the existing large-chunk advisory.
- `git diff --check` — passed.

## Admission and compatibility guard

- Model-2 admission is disabled by default in application configuration and starter fallback.
- When explicitly enabled, regular starts preflight the graph before saving an instance; model-2 call activity preflights the child graph before saving the child/mapping. Admission repeats the check before creating durable start occurrences.
- Graphs containing node types without occurrence adapters fail with an explicit unsupported-node error; they are not silently approximated.
- Model-1 instances retain their stored execution version. No token backfill or conversion of their `currentNode` projection is performed.

The independent QA verdict is `APPROVED_FOR_HUMAN_REVIEW`. Issue #103 is ready for human review and remains open; it is not auto-merged.
