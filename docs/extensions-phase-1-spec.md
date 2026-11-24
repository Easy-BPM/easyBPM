# EasyBPM Extensions — Phase 1 specification

Status: READY FOR IMPLEMENTATION. Source: https://github.com/Easy-BPM/easyBPM/issues/94; parent epic https://github.com/Easy-BPM/easyBPM/issues/93. User authorized issues and implementation; coordinator approved foundation-first scope. Date: 2026-11-24.

## Context and confirmed repository behavior

The Modeler already creates API tasks with GET/POST/PUT/DELETE, request body, existing output mappings and runtime credential references. These are persisted as BPMN serviceTask elements with EasyBPM node extension data. Backend ProcessServiceTaskHandler publishes work; the RabbitMQ worker performs HTTP and returns __response, while the backend advances processes. Existing native API clients expose scoped access; no new authentication system is needed for a future Client SDK.

This increment establishes a developer-authored, operator-approved catalog contract. An author can discover exactly which extension/action versions the backend advertises. It does not yet execute extension code or add a catalog UI. Extensions are packages; Actions are capabilities within a package; Client SDK is the separate API consumption library.

## Scope and user journey

A developer defines a descriptor using the JVM Extension SDK. A platform maintainer includes the descriptor in the approved application distribution. Startup validates the complete catalog and refuses ambiguous/invalid registrations. An authenticated Modeler/Admin author lists available extensions and requests an exact immutable descriptor version. A bundled HTTP extension demonstrates the contract without performing network calls.

Affected modules: new standalone JVM SDK module and backend catalog/controller/security/tests/docs. Worker, Modeler, Admin, Task Portal and existing BPMN/XML/runtime are unchanged in this increment.

Out of scope: remote marketplace, ZIP/JAR upload, arbitrary class loading, runtime SPI/execution dispatch, installing/disabling packages through UI/API, new database state, Modeler action configuration, automatic latest-version resolution, OpenAPI import, Client SDK implementation, credential values, HTTP execution tests, hot reload, SaaS tenant catalogs. These remain explicit later stories, not claims of delivered functionality.

## Functional requirements

FR-1. Provide a standalone JVM Extension SDK usable by Kotlin/Java developers without requiring Spring or the backend application. It contains descriptor contracts and deterministic validation returning field-path and stable issue code; no network/filesystem/environment access is performed by validation.

FR-2. Descriptor v1 has exactly the documented schema below. Serialization uses JSON field names below and enum strings in lowercase. Unknown schema versions are rejected. Optional collections default to empty; duplicate identities and unknown enum values fail validation. No arbitrary JSON Schema or executable expressions are interpreted.

FR-3. IDs use lowercase ASCII dotted/hyphenated identifiers: extension id matches `[a-z][a-z0-9]*(?:[.-][a-z0-9]+)+`, maximum 128 characters. Action and field ids match `[a-z][a-z0-9]*(?:[-_][a-z0-9]+)*`, maximum 64 characters. Version uses exact three-component release SemVer `major.minor.patch`, numeric components 0..2147483647 without leading zeros; prerelease/build/ranges/latest aliases are unsupported in v1. Names are nonblank, <=120 characters; descriptions <=2000 characters. Null descriptions are omitted or returned as null consistently in documented examples.

FR-4. Each extension has 1..100 actions. Action IDs are unique within extension/version. Each action has 0..100 fields in each of configuration/inputs/outputs; field IDs are unique within their group. Types are string, number, boolean, json, secret-reference. Field labels are nonblank <=120 characters, help <=2000; required is boolean default false. Field descriptors have no user values, examples/defaults, scripts, URLs/icons, HTML, auth tokens or embedded code. Secret-reference describes a reference only; it never contains/resolves credentials. `secret-reference` is permitted in configuration only. `kind` currently accepts only `http`, declaring intent rather than runtime support.

FR-5. The catalog loads approved descriptors supplied with the application by the platform maintainer. No author-facing mutation/install endpoint exists. Registration is deployment-controlled; the JVM SDK is not a sandbox and approval of bundled application code remains an operator responsibility. Exact duplicate (extension id, version) fails startup even if contents match; multiple versions of one id are allowed. Invalid descriptors fail startup with safe identity/field/code diagnostics, never serialized contents.

FR-6. A catalog is fixed for the lifetime of the application. List output sorts by extension id ascending then numeric version descending; actions retain declared order. Exact lookup never substitutes another version. Returned descriptors are immutable snapshots: a caller cannot mutate registered objects/collections through registry/API references.

FR-7. Ship a bundled `net.easybpm.http` version `1.0.0`, named `HTTP`, with action `request`, kind `http`. It describes configuration fields endpoint:string(required), method:string(required), auth-reference:secret-reference(optional), body:json(optional); input/output descriptors may be empty. Docs explicitly state method support follows existing API task GET/POST/PUT/DELETE and the descriptor does not implement execution/configuration UI. This example introduces no network access or runtime behavior changes.

FR-8. API list and exact lookup require existing ACCESS_BPM_MODELER or ACCESS_BPM_ADMIN. Anonymous returns 401; authenticated portal-only and native API client scope-only identities return 403. Do not reuse broad authenticated fallback as authorization. When security is globally disabled, existing development-mode behavior remains unchanged.

## Frozen JSON/API contract

ExtensionDescriptor = {schemaVersion:1,id:string,version:string,name:string,description?:string,actions:ActionDescriptor[]}.
ActionDescriptor = {id:string,name:string,description?:string,kind:'http',configuration:FieldDescriptor[],inputs:FieldDescriptor[],outputs:FieldDescriptor[]}.
FieldDescriptor = {id:string,label:string,type:'string'|'number'|'boolean'|'json'|'secret-reference',required:boolean,help?:string}.
ValidationIssue = {path:string,code:string,message:string}; path identifies descriptor property/index, message never echoes rejected content. SDK validator returns all bounded issues or a documented bounded result; code values include INVALID_SCHEMA_VERSION, INVALID_ID, INVALID_VERSION, REQUIRED_FIELD, LIMIT_EXCEEDED, DUPLICATE_ID, INVALID_FIELD_TYPE, INVALID_ACTION_KIND, SECRET_REFERENCE_NOT_ALLOWED. Collection/identity validation must be deterministic.

GET /extensions -> 200 {extensions:[{id,version,name,description?,actionCount:number}]}.
GET /extensions/{id}/versions/{version} -> 200 ExtensionDescriptor.
No query filters, pagination or latest alias are supported in v1. Unknown id/version -> 404 {code:'EXTENSION_NOT_FOUND',message:'Extension version not found'}. Malformed supported path parameters -> 400 {code:'INVALID_EXTENSION_REFERENCE',message:'Invalid extension reference'}. Do not include supplied path contents in errors. Existing global security 401/403 format is preserved. Names/text remain plain data and must be escaped by future consumers.

## Non-functional requirements and boundaries

NFR-1. No schema migration, runtime-state write, work publication, variable mutation, credential resolution or network call occurs for catalog reads or descriptor validation. Existing XML/import/export, API-task execution, permissions and native API clients continue unchanged.
NFR-2. Catalog limits: <=100 extension versions and <=1 MiB UTF-8 serialized descriptor per version; reject registration exceeding either bound. List is intentionally unpaginated within these bounds. Validation must bound iteration/diagnostics on oversized collections rather than generating unbounded errors.
NFR-3. Startup logs may record descriptor count, identity/version, field path and failure code. Never dump descriptor content. Catalog reads need no persisted audit or high-cardinality metrics. No input/output/credential values are stored by this increment.
NFR-4. SDK package documentation must show local consumption/build and validation, version compatibility, approval/install/restart lifecycle, unsupported fields and concrete limitations. Do not publish external Maven/npm packages or claim registry availability.
NFR-5. Exact descriptor version is discovery metadata only. Future HTTP template actions will persist materialized existing API-task settings plus provenance; custom executable extensions require a separately specified worker capability/version contract. Neither future behavior is implemented implicitly here.

## Acceptance criteria and test matrix

AC-1. Given a separate JVM consumer, when it constructs and validates the documented HTTP descriptor through the SDK, then it builds without Spring/backend dependency and validation succeeds. Evidence: standalone SDK unit/build tests and documented consumer example.
AC-2. Given every supported field/type and exact schema/version bounds, when validation runs, then valid values pass and unknown schema, invalid identity/version, blank/oversized metadata, unsupported kinds/types, invalid secret-reference placement and duplicate IDs fail with deterministic safe path/codes. Evidence: boundary and malformed descriptor unit tests, including exact limits and one over.
AC-3. Given invalid, duplicate or over-capacity registrations, when catalog initializes, then initialization fails before serving a partial catalog with bounded sanitized diagnostics. Given multiple versions, then registration succeeds. Evidence: registry/startup component tests and payload-redaction canaries.
AC-4. Given valid registrations, when list is called, then all version summaries have deterministic ordering and accurate action counts. Exact lookup returns only the requested descriptor and mutations to construction/returned collections cannot change catalog state. Evidence: API/registry serialization and immutability tests.
AC-5. Given missing/malformed references, when exact lookup is called, then documented 404/400 codes are returned without reflecting input. Evidence: controller tests.
AC-6. Given anonymous, portal-only, native scoped, Modeler and Admin identities, when either endpoint is called, then only Modeler/Admin succeed under enabled security. Evidence: actual configured filter-chain/controller integration tests, not just mocked service authorization.
AC-7. Given bundled HTTP descriptor, when application starts and author reads catalog, then net.easybpm.http@1.0.0/request and its documented fields are present; no external call, message or runtime mutation occurs. Evidence: catalog API test and regression review.
AC-8. Given existing processes and clients, when this increment is installed, then prior API-task/XML/security contracts remain unchanged and no migration is required. Evidence: relevant existing regression tests, append-only migration inspection and documented scope.
AC-9. Given docs/examples, when a developer follows them, then it is clear which artifacts exist locally, how approved descriptors are registered, and that Modeler/custom runtime/Client SDK arrive separately. Evidence: doc review plus executable example/fixture validation.
AC-10. Before handoff, SDK checks and full backend/worker gradlew.bat test pass, or unavailable checks are named with reason and are not marked passed. No user-owned dirty edits are reverted or committed. Evidence: implementation evidence with exact commands/results and independent QA verdict.

## Decisions, assumptions, risks and handoff

Conservative decisions within coordinator-approved foundation scope: JVM first for the descriptor SDK because backend/worker are Kotlin/JVM; only deployment-controlled catalog registration; no dynamic extension execution; data-only field subset; built-in HTTP reference action; no new API scope. These do not decide the future Client SDK language or custom executor architecture.

Non-blocking risks: descriptor format is initial v1 and should be marked experimental until the Modeler/runtime stories verify usability; all approved replicas must ship the same catalog; full payload protection remains Epic 56; deployment-controlled code is trusted code and descriptor validation is not code sandboxing.

Next role after coordinator approval: easybpm_developer, implementing only this phase against AC-1..AC-10, then independent easybpm_qa. No unresolved business decision blocks this bounded foundation; broader runtime/UI/install decisions are explicitly out of scope.
