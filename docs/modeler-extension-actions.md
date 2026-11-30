# HTTP Actions in the Modeler

This is phase 2 of #95, based on the descriptor/catalog foundation in #98. The first supported adapter is exactly `net.easybpm.http@1.0.0/request`. Other Actions remain visible but disabled until an explicit compatible adapter is implemented.

## Authoring journey

```mermaid
flowchart LR
    Task[Select an API task] --> Catalog[Search Actions and exact versions]
    Catalog --> Apply[Apply with replacement confirmation]
    Apply --> Configure[Endpoint, method, references, typed body]
    Configure --> Map[Map response fields to process variables]
    Map --> Save[Save BPMN, including offline drafts]
    Save --> Verify[Deploy verifies the exact catalog version]
    Verify --> Execute[Existing backend and HTTP worker]
```

Select an existing API task and open **Actions** in its properties. Search by extension/action identity, name or description. Select the HTTP Action, review its fields, then Apply. Applying to a configured task asks before replacing HTTP configuration. Selecting a catalog entry alone changes nothing. Reapplying the same reference retains values; Reset is explicit.

Use HTTP/HTTPS endpoints and GET, POST, PUT or DELETE. URL variables may appear after the host; the existing backend interpolates their current committed values. A body may be static JSON, a whole declared process variable, or guided object members with typed static/variable sources. Literal resolver tokens and numbers that lose precision are rejected with guidance. Map response JSON paths to compatible declared process variables. This does not validate/coerce the actual remote response against a schema.

## Credentials and execution

Never enter credential values. Bearer/API-key modes accept workspace `@secret:NAME` or `$ENV_NAME`; Basic accepts `$ENV_PREFIX` and reads paired `ENV_PREFIX_USERNAME`/`ENV_PREFIX_PASSWORD` on the worker. Private user secrets and stored Basic secrets are unsupported. Invalid text is kept only in the active input, with a safe invalid flag preventing deployment; it is not saved/exported. Runtime references and environment availability are checked at execution.

Actions persist ordinary BPMN service tasks with concrete API properties and additive Action authoring metadata. The worker receives normal HTTP properties, including an explicit `bodyEncoding=json` marker to preserve JSON primitive/null bodies. This marker is retained on detach; unmarked legacy API tasks retain their earlier behavior. There is no downloaded code, browser-side integration call or arbitrary Extension Runtime in this delivery.

## Offline and version policy

Save/export retains drafts, exact references and concrete HTTP snapshots even if the catalog is offline or a future metadata format is unknown. Guided edits require verification of the exact descriptor. Each deployment attempt freshly checks every referenced exact version against the current backend/session; a cached list or another version is insufficient. Errors never silently upgrade/detach Actions. An imported body/encoding conflict blocks deployment until explicit recompile/reapply or detach, without mutating the saved snapshot.

**Detach Action** asks for confirmation, removes Action metadata and keeps concrete HTTP settings/mappings. Ordinary API tasks do not require catalog verification. Unsupported Actions and unresolved drafts are not production-ready merely because their XML can be saved.

## Validation status

See [implementation evidence](extensions-phase-2-implementation-evidence.md) and the completed [independent QA report](extensions-phase-2-qa.md). Independent QA approved phase 2 for human review on 2026-11-30. Interactive Electron installer packaging and broker/load testing are outside this validation.
