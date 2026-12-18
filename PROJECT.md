# Rumi App Builder

## What Is This?

Three sibling modules under this directory that collectively cover every
path into Rumi application scaffolding and modification:

- **`nvx-rumi-appbuilder-sdk`** — the Java library where all the
  scaffolder logic lives. `ApplicationBuilder`, `ServiceBuilder`,
  `ConfigInjector`, `ScriptInjector`, `TemplateProcessor`,
  `FactoryIdCollector`, `TokenUtils`, plus the templates for Rumi apps
  and the service types (driver, processor, connector, webservice), and
  `ConnectorEditor`/`ConnectorIntrospector` for snapping connectors in.
- **`nvx-rumi-appbuilder-rest`** — a canonical Rumi REST service that
  wraps the SDK and exposes every operation as an HTTP endpoint. Runs
  as a long-lived process on the sandbox. Zero logic of its own — every
  endpoint maps 1:1 to an SDK call.
- **`nvx-rumi-appbuilder-mcp`** — a Python MCP server that wraps the
  REST service. Every MCP tool maps 1:1 to a REST endpoint. Runs
  alongside the REST service as a sibling process.

All three ship today. The SDK was `nvx-rumi-appbuilder` before the rename and
restructure; the REST service and the MCP wrapper were the RUMI-282 downstream
track and are now what Sutra and the Rumi Support Agent build through. The MCP
surface is **62 tools, 2 resources and no prompts** — see "The Dev MCP surface"
in CLAUDE.md for the breakdown.

## Why Three Modules?

Because there are three different consumer shapes, and each wants a
different interface:

- The **`rumi` CLI** pulls the SDK as a Maven dependency. It must work
  offline, with no running service, no network, nothing but a JVM. SDK
  as a library is the only sensible path.
- **Python-native callers** — Sutra, the Rumi Support Agent, various
  scripts and CI jobs — want an HTTP interface. Giving them a REST
  service is one `httpx.post` away. Making them shell out to `rumi` for
  every operation would cost a JVM startup per call and still couldn't
  reach operations the CLI doesn't expose.
- **MCP-native callers** — Claude Code, Cursor, the Rumi Agent when it
  wants tool-call visibility through the Claude Agent SDK — want MCP
  tools. The Python MCP server gives them that shape, and by wrapping
  the REST service rather than re-embedding the SDK, it keeps itself
  tiny (optionally auto-generated from OpenAPI).

Bundling these would force the CLI to pull Python dependencies, or the
MCP to pull a JVM, or both. Splitting keeps each consumer's deploy
footprint minimal.

## How It Fits Together

```
                ┌───────── nvx-rumi-appbuilder-sdk ─────────┐
                │  ApplicationBuilder, ServiceBuilder,       │
                │  ConfigInjector, ScriptInjector,           │
                │  TemplateProcessor, FactoryIdCollector,    │
                │  TokenUtils, + templates                   │
                └───────────────┬────────────────────────────┘
                                │
            ┌───────────────────┴───────────────────┐
            │                                       │
            ▼                                       ▼
     nvx-rumi-cli                    nvx-rumi-appbuilder-rest
     (Maven dep, direct)             (canonical Rumi REST stack,
                                      thin wrapper over SDK)
                                                  │
                                                  ▼
                                 nvx-rumi-appbuilder-mcp
                                 (Python, MCP wrapper, thin
                                  wrapper over REST)
                                                  │
                                                  ▼
                               MCP clients: Rumi Agent, Sutra,
                               Claude Code, Cursor, etc.
```

Every scaffolder operation exists in exactly one place — the SDK. The
REST service is configuration (endpoint → SDK method). The MCP server
is configuration (tool → REST endpoint). No logic forks.

## Operation Catalog

The same catalog of operations is exposed at all three levels, named
consistently. Each row is: SDK method (or gap, if new), REST endpoint
path, MCP tool name. Every mutation takes an optional `dry_run: bool`
and returns a structured change set.

### App operations

| SDK | REST | MCP tool |
|---|---|---|
| `ApplicationBuilder.createApplication` | `POST /v1/apps` | `create_app` |
| `ApplicationBuilder.AppParams.read` | `GET /v1/apps/{app_root}` | `get_app` |
| `AppIntrospector.listRumiApps` (new, A2) | `GET /v1/apps?under={parent_dir}` | `list_apps` |

### Service operations

| SDK | REST | MCP tool |
|---|---|---|
| `ServiceIntrospector.listServices` (new, B3) | `GET /v1/apps/{app_root}/services` | `list_services` |
| `ServiceIntrospector.getService` (new, B3) | `GET /v1/apps/{app_root}/services/{name}` | `get_service` |
| `ServiceBuilder.createService` (processor) | `POST /v1/services` (type=processor) | `add_service` (type=processor) |
| `ServiceBuilder.createService` (driver) | `POST /v1/services` (type=driver) | `add_service` (type=driver) |
| `ServiceBuilder.createService` (connector) | `POST /v1/services` (type=connector) | `add_service` (type=connector) |
| `ServiceBuilder.createService` (webservice) | `POST /v1/services` (type=webservice) | `add_service` (type=webservice) |
| `ServiceRemover.removeService` (new, D5) | `DELETE /v1/apps/{app_root}/services/{name}` | `remove_service` |

> The four service types are: **processor** (stateful, clusterable), **driver**
> (stateless source), **connector** (a generic Rumi message-bus binding to an
> external system — replaces the old single-purpose `csvwriter`), and
> **webservice** (stateful + clusterable with an embedded HTTP server that talks
> to the engine via `injectRequestAndWaitForReply`, modelled on nvx-accounts).
> The REST/MCP layers take the type as a parameter to a single add operation.
>
> A processor or webservice also takes an **HA model**: `STATE_REPLICATION` (state modelled in
> `state.xml`, changes replicated by Rumi) or `EVENT_SOURCING` (state in plain Java fields,
> rebuilt by replaying the replicated inbound messages; RUMI-597). See "The template that was
> advertised for twenty months" below.

### Message handler operations *(new — not in CLI today)*

| SDK | REST | MCP tool |
|---|---|---|
| `HandlerIntrospector.listHandlers` (new, C2) | `GET /v1/apps/{app_root}/services/{s}/handlers` | `list_handlers` |
| `HandlerIntrospector.getHandler` (new, C2) | `GET /v1/apps/{app_root}/services/{s}/handlers/{m}` | `get_handler` |
| `JavaSourceEditor.addHandler` (new, C3) | `POST /v1/apps/{app_root}/services/{s}/handlers` | `add_handler` |
| `JavaSourceEditor.removeHandler` (new, C3) | `DELETE /v1/apps/{app_root}/services/{s}/handlers/{m}` | `remove_handler` |

A handler's body is the caller's Java code. `add_handler` imports the handled
message type **and** whichever model types the body names, resolved from the
models rather than guessed, plus an optional `imports` list for types outside
them (RUMI-520).

### Connector operations *(new — snap custom connectors into any service)*

A connector is a user-authored Rumi message-bus binding (a class implementing
`com.neeve.sma.spi.connector.Connector`) wired via a `connector://...&classname=...`
bus binding plus a `<bus name>` reference in the owning app. Works on any
service type. The add creates the Java class + bus binding + app reference;
the remove reverts all three. Inbound message types are added separately via
the message operations (kept composable — connector add mints no factory IDs).

| SDK | REST | MCP tool |
|---|---|---|
| `ConnectorIntrospector.listConnectors` | `GET /v1/services/{s}/connectors` | `list_connectors` |
| `ConnectorIntrospector.getConnector` | `GET /v1/services/{s}/connectors/{name}` | `get_connector` |
| `ConnectorEditor.addConnector` | `POST /v1/services/{s}/connectors` | `add_connector` |
| `ConnectorEditor.removeConnector` | `DELETE /v1/services/{s}/connectors/{name}` | `remove_connector` |

### REST endpoint operations *(RUMI-457 — webservice only)*

An endpoint's body is the caller's Java code, the way a handler's is; the editor
writes the JAX-RS method around it. A body that calls ANOTHER service needs that
service's client first (below), and naming a missing client is refused.

| SDK | REST | MCP tool |
|---|---|---|
| `RestEndpointIntrospector.listEndpoints` | `GET /v1/services/{s}/rest-endpoints` | `list_rest_endpoints` |
| `RestEndpointIntrospector.getEndpoint` | `GET /v1/services/{s}/rest-endpoints/{method}?path=` | `get_rest_endpoint` |
| `RestEndpointEditor.addEndpoint` | `POST /v1/services/{s}/rest-endpoints` | `add_rest_endpoint` |
| `RestEndpointEditor.updateEndpoint` | `PUT /v1/services/{s}/rest-endpoints/{method}?path=` | `update_rest_endpoint` |
| `RestEndpointEditor.removeEndpoint` | `DELETE /v1/services/{s}/rest-endpoints/{method}?path=` | `remove_rest_endpoint` |

### Service client operations *(RUMI-457 — webservice only)*

Prepares a webservice for request-reply with another service: client class,
Maven dependency, client bus and client config. Not needed to call the
webservice's own engine, or to send a one-way message.

| SDK | REST | MCP tool |
|---|---|---|
| `ServiceClientIntrospector.listClients` | `GET /v1/services/{s}/service-clients[?service=]` | `list_service_clients` (webservice) |
| `ServiceClientIntrospector.listClientsOf` | `GET /v1/service-clients?service=` | `list_service_clients` (service) |
| `ServiceClientIntrospector.getClient` | `GET /v1/services/{s}/service-clients/{target}` | `get_service_client` |
| `ServiceClientEditor.addServiceClient` | `POST /v1/services/{s}/service-clients` | `add_service_client` |
| `ServiceClientEditor.removeServiceClient` | `DELETE /v1/services/{s}/service-clients/{target}` | `remove_service_client` |

A name that is not a webservice is refused (RUMI-461): a mistyped name is an
error, never an empty list or a successful noop. Given a `service` alone,
`list_service_clients` answers the reverse question, who calls it, which is
whose generated client a change to its api.xml breaks; an unknown service is
refused there too.

### Message type operations *(new — not in CLI today)*

| SDK | REST | MCP tool |
|---|---|---|
| `MessageIntrospector.listMessages` (new, B1) | `GET /v1/apps/{app_root}/services/{s}/messages` | `list_messages` |
| `MessageIntrospector.getMessage` (new, B1) | `GET /v1/apps/{app_root}/services/{s}/messages/{m}` | `get_message` |
| `MessageEditor.addMessage` (new, D1) | `POST /v1/apps/{app_root}/services/{s}/messages` | `add_message` |
| `MessageEditor.removeMessage` (new, D1) | `DELETE /v1/apps/{app_root}/services/{s}/messages/{m}` | `remove_message` |

### State entity operations *(new — not in CLI today)*

| SDK | REST | MCP tool |
|---|---|---|
| `StateIntrospector.listStateEntities` (new, B2) | `GET /v1/apps/{app_root}/services/{s}/state-entities` | `list_state_entities` |
| `StateIntrospector.getStateEntity` (new, B2) | `GET /v1/apps/{app_root}/services/{s}/state-entities/{e}` | `get_state_entity` |
| `StateEditor.addStateEntity` (new, D2) | `POST /v1/apps/{app_root}/services/{s}/state-entities` | `add_state_entity` |
| `StateEditor.removeStateEntity` (new, D2) | `DELETE /v1/apps/{app_root}/services/{s}/state-entities/{e}` | `remove_state_entity` |

### Config fragment operations *(new — not in CLI today)*

| SDK | REST | MCP tool |
|---|---|---|
| `ConfigIntrospector.listFragments` (new, B4) | `GET /v1/apps/{app_root}/config/fragments` | `list_config_fragments` |
| `ConfigIntrospector.getConfig` (new, B4) | `GET /v1/apps/{app_root}/config` | `get_config` |
| `ConfigFragmentEditor.addFragment` (new, D3) | `POST /v1/apps/{app_root}/config/fragments` | `add_config_fragment` |
| `ConfigFragmentEditor.removeFragment` (new, D3) | `DELETE /v1/apps/{app_root}/config/fragments` | `remove_config_fragment` |
| `ConfigValidator.validate` (new, D4) | `POST /v1/apps/{app_root}/config/validate` | `validate_config` |

### Factory ID operations

| SDK | REST | MCP tool |
|---|---|---|
| `FactoryIdCollector.listUsedIds` (extend, A3) | `GET /v1/apps/{app_root}/factory-ids` | `list_factory_ids` |
| `FactoryIdCollector.nextAvailableId` (extend, A3) | `GET /v1/apps/{app_root}/factory-ids/next?kind={k}` | `next_factory_id` |

## Mutation Semantics

All three layers enforce the same semantics, because the SDK is the
single source of truth.

- **Idempotent adds.** If a handler/message/entity with the same identity
  already exists, the add is a noop (returns "already present" rather
  than failing). This rides on the existing
  `ConfigInjector`/`ScriptInjector` dedup behaviour, which extends
  naturally to the new editors.
- **Identity-matched removes.** Removes take the same logical identity
  the add uses, find the artifact, remove it. Noop if absent. Removing
  a service also reverts every downstream mutation — parent-POM
  reference, config fragments, script fragments, factory-ID
  reclamation.
- **Dry-run on every mutation.** Every mutation takes an optional
  `dry_run: bool`. When true, the SDK computes the change set without
  touching disk and returns it. The REST layer passes it through; the
  MCP layer passes it through. Agents are instructed in their system
  prompts to prefer dry-runs before destructive operations.
- **Structured change-set return.** Every mutation returns a receipt. Two
  things about the shape below had drifted from the code and are corrected
  here: the keys are camelCase, not snake_case, and `filesModified` is a list
  of paths, not of `{path, diff}` objects.

  The default is the **short form** (RUMI-414). Paths are relative to the
  `app_root` the request supplied — handing it back was about two thirds of a
  receipt — and empty collections and a null `reason` are omitted. `applied`
  and `noop` are always present, because absent is not the same answer as
  `false` to anything reading this.

  ```
  {
    "applied": true,
    "filesModified": ["demo-roe/src/main/models/com/demo/roe/messages.xml"],
    "noop": false
  }
  ```

  Pass **`detail=true`** for the full form: every key present, paths absolute.
  It is declared on every endpoint that returns a receipt, so it shows up in
  `GET /openapi` rather than being folklore.

  ```
  {
    "applied": true,
    "filesCreated": [],
    "filesModified": ["/abs/path/demo/demo-roe/src/main/models/com/demo/roe/messages.xml"],
    "filesDeleted": [],
    "factoryIdsReserved": [],
    "factoryIdsReleased": [],
    "noop": false,
    "reason": null
  }
  ```

  `POST /v1/model/batch` returns the same envelope with an `items` array, one
  entry per edit (`edit`, `applied`, `noop`, and `reason` when there is one), so
  a caller re-applying a model can see which items were no-ops because they
  already existed. ⚠️ The per-item trimming is done by `CompactReceipt`, not by
  a Jackson inclusion override: a bean-level override does not reach a nested
  type, so an override on the batch result still let every item ship
  `"reason": null`.

## Upstream SDK Gap-Fill (Phases A–E)

`nvx-rumi-appbuilder-sdk` today is write-only and forward-building: it
scaffolds new apps/services and injects config into them, but has no
read/introspection APIs, no Java-AST editing, no removal logic, and no
reusable XML DOM primitives. About 65% of the 28 operations above need
SDK-level work before REST or MCP can wrap them.

Five phases with dependencies between them. Phase A unblocks everything
else; Phases B and C can run in parallel; Phase D builds on A/B/C;
Phase E runs alongside B through D.

**Phase A — Foundation primitives** (RUMI-284, 285, 286)

A1. `XmlDomUtils` — extract DOM primitives from `ConfigInjector`'s
    currently-private helpers and expose them publicly.
A2. `AppIntrospector` — path/metadata resolver (list apps, resolve
    service module dir, messages.xml, state.xml, Main.java, service
    type).
A3. Extend `FactoryIdCollector` — reverse lookup (`listUsedIds`), public
    `nextAvailableId`, and `release`.

**Phase B — Read-side introspection** (RUMI-287, 288, 289, 290)

B1. `MessageIntrospector` — parse `messages.xml`, return message defs.
B2. `StateIntrospector` — symmetric over `state.xml`.
B3. `ServiceIntrospector` — list and get services; roll up handlers
    (after C2), messages (via B1), state entities (via B2).
B4. `ConfigIntrospector` — enumerate config fragments grouped by scope.

**Phase C — Java AST editing** (RUMI-291, 292, 293)

C1. Add JavaParser dependency.
C2. `HandlerIntrospector` — parse `Main.java`, extract `@EventHandler`
    methods.
C3. `JavaSourceEditor` — add and remove `@EventHandler` methods,
    preserving formatting.

**Phase D — Write / remove** (RUMI-294 through 298)

D1. `MessageEditor` — add and remove in `messages.xml` with factory-ID
    management.
D2. `StateEditor` — symmetric over `state.xml`.
D3. `ConfigFragmentEditor` — inject and remove X-DDL fragments in
    `config.xml`.
D4. `ConfigValidator` — X-DDL schema validation.
D5. `ServiceRemover` — orchestrate the inverse of
    `ServiceBuilder.createService`.

**Phase E — Test fixtures** (RUMI-299)

E1. `TestAppFactory` + assertion helpers. Appbuilder has no tests today;
    this unlocks unit and integration testing across the SDK and every
    consumer that builds on it.

See the individual JIRA tickets under epic **RUMI-282** for method-level
detail.

## Downstream Track 2 (REST service + MCP wrapper)

Tracked under RUMI-282 with additional tickets to be filed. High-level:

1. REST service scaffold — canonical Rumi REST stack, Mgmt-Agent-style
   packaging and lifecycle, Datafye-API-REST-style resource classes.
   See `nvx-rumi-appbuilder-rest/PROJECT.md` for the design in detail.
2. Python MCP scaffold — Python project, MCP SDK, tool-per-REST-endpoint
   mapping. See `nvx-rumi-appbuilder-mcp/PROJECT.md` for design.
3. Packaging — each service publishes its own self-contained installer
   (`appbuilder-rest`, `appbuilder-mcp`) plus a combined-bundle installer
   (`appbuilder`) that fetches and installs both. REST ships as a native
   per-arch tarball driven by `bin/xvm.sh` (not a JAR-only drop); MCP
   ships as a wheel-in-tarball with its own venv.
4. CI publish — `ci/release.sh <downloads_root>` builds all three and
   copies them into the build agent's local downloads tree under
   `rumi/appbuilder{,-rest,-mcp}/<version>/`, flipping a `latest`
   symlink (no `aws s3 cp`). The release runs inside a build-toolchain
   container (`ci/Dockerfile`), so a TeamCity agent needs only Docker.
   See `ci/README.md`.

## Consumers

| Consumer | Goes through | Notes |
|---|---|---|
| `rumi` CLI | SDK directly | Maven dep. No runtime requirement on REST/MCP. |
| Rumi Support Agent | MCP (preferred) | Tool-call visibility via Claude Agent SDK. REST available as escape hatch. |
| Sutra | MCP (preferred) | Same reasoning as Support Agent. |
| External coding assistants | MCP | Native shape for them. |
| CI jobs, scripts, IDE plugins | REST | No MCP machinery needed; `curl` or equivalent. |

## Open Work Summary

The RUMI-282 epic (SDK gap-fill, phases A–E) and its downstream track are
done: all three modules ship, the agent installer fetches the bundle, and the
agents' prompts name the real tools (`mcp__rumi-dev__list_services`, etc.).
What is left splits into two epics:

- **RUMI-514** — defects found by building real apps through the surface.
  RUMI-522 is the live one: `apply_model` discards a whole batch for one bad
  key and reports only the first failure.
- **RUMI-521, AppBuilder MCP Tuning** — the shape of the MCP surface rather
  than its correctness. RUMI-523 moves ~450 always-on tokens of server-owned
  prompt text out of the consumers' prompts and into resources; RUMI-524 adds
  prompts, of which there are currently none; RUMI-525 adds more guides;
  RUMI-526 corrects the web-tier guide's static-asset advice. See
  "Reading the room: what a cold agent actually did" below for why these are
  now cheap.

## Lessons Learned (SDK)

SDK-internals lessons worth keeping close to the code that embodies
them.

### The Files.walk Ordering Bug (April 2025)

**The symptom.** Generated `config.xml` files would sometimes have
individual XVM or app instance declarations appear *before* the
`<templates>` section in a profile. Rumi's config parser expects
`<templates>` to come first — if it doesn't, template references from
those instances can't resolve, and the app fails to start. The
maddening part: it worked on some machines and not others, and even on
the same machine it would sometimes pass and sometimes fail.

**The root cause.** `ConfigInjector` processes config fragment files
discovered via `java.nio.file.Files.walk()`. The Java documentation
buries an important detail: `Files.walk` returns entries in **no
guaranteed order**. The order depends on the filesystem implementation,
OS, and even the phase of the moon (okay, not literally, but it might
as well). So when config fragments for both template definitions and
instance declarations existed, the instance declaration could be
processed first, causing its XML element to be `appendChild`-ed before
the `<templates>` element was created.

**The fix.** In `getOrCreateChild`, when creating a `<templates>`
element, instead of blindly calling `parent.appendChild(child)`, we
scan the parent's existing children. If any non-template element
siblings already exist, we use `parent.insertBefore(child, refNode)`
to place `<templates>` ahead of them. This guarantees correct ordering
regardless of traversal order.

**The takeaway.** Never assume filesystem traversal order. `Files.walk`,
`File.listFiles`, and `Path.list` are all non-deterministic. If your
logic depends on processing order, either sort the results explicitly
or make your insertion logic order-independent. This class of bug is
especially nasty because it's a *heisenbug* — passes on one machine,
fails in CI, driven by filesystem implementation details you have no
visibility into.

### Factory ID Collisions

Factory IDs in Rumi must be unique across the entire system (0–32767
range). `FactoryIdCollector` solves this by scanning all existing model
files before assigning new IDs, and filling gaps in the sequence rather
than always incrementing. Whenever you have a global numeric namespace,
scan-then-assign beats increment-and-hope.

### Idempotent Code Generation

Both `ConfigInjector` and `ScriptInjector` detect duplicates before
inserting. Running the builder twice with the same parameters won't
corrupt the output. Idempotency is a design choice worth making early
— it's much harder to retrofit than to build in from the start.

### Templates aren't compiled by our build — scaffold-then-`mvn package`

The SDK's own `mvn install` compiles the *scaffolder*, never the *templates*.
A template that references a non-existent API, picks a colliding name, or emits
malformed XML sails through our build and only explodes in the user's generated
app. The webservice template surfaced two such bugs the first time we actually
scaffolded an app and ran `mvn package` on it:

1. **`message` is a reserved field name.** An X-ADML field named `message`
   generates `getMessage()`, which clashes with the `final getMessage()` in
   Rumi's `MessageViewImpl` base class — a hard compile error in the generated
   ADM code. We renamed the sample field to `text`. Lesson: ADM messages
   inherit from `MessageViewImpl`, so avoid field names that collide with its
   final accessors (`message`, and check before reusing common names).
   *(This later became a real check — `ReservedNames` + `ModelValidator`,
   RUMI-387; see "Mirror the generator" below, including why the list is ~70
   names and why `tag` is not one of them.)*
2. **`--` is illegal inside XML comments.** A template comment containing a
   double-dash made the ADM model parser reject the whole `messages.xml`.

Takeaway: any change to a service template must be validated by scaffolding a
real app and running `mvn package` on it (see the Verification section / smoke
test), not just by the SDK build going green.

### Webservice HTTP port defaults per-service, collides per-instance

The webservice template gives every service the same default HTTP port (8080),
exposed as an overridable env property. That's fine for the common
single-instance case but two webservices (or a clustered/partitioned one) will
collide unless the operator overrides the port. We document the override rather
than trying to auto-assign, because the scaffolder can't know the deployment
topology — a token-substitution template can't do arithmetic on the instance
index.

## Runtime test harness (generated apps) — and what "builds ≠ runs" taught us

Generated apps also ship a **supported way to run themselves** (RUMI-426):
`./run-in-process.sh` at the app root, which is
`mvn -am -pl <system> -Pin-process process-classes`. It starts one XVM per app
from `conf/config.xml` in a single JVM under the `test` profile.

Three things about it are load-bearing, and each was got wrong first:

- **`exec:exec`, never `exec:java`.** exec:java runs in Maven's own JVM, which
  cannot be given the `add-opens` flags EmbeddedXVM needs. Forking also makes
  `%classpath` the *reactor's* classpath — which is the whole reason this works
  without `mvn install`, the wall that drove three separate sessions to
  hand-roll a launcher shaped like a JUnit test.
- **A phase-bound execution inside a profile, not a CLI goal.** A command-line
  goal runs on every project in the reactor, and `-am` puts the parent POM there,
  which has no exec configuration.
- **It reports "started", not "ready".** A service can fault *after* start — a web
  tier losing its port bind logs `(sev)` while its XVM stays `Started` — so the
  runner points at the log rather than claiming a health check it has not made.
  The missing app-level health signal is a known gap.

Generated apps also ship an in-process test harness so a scaffolded system can be
**run**, not just compiled: an `AbstractTest` (in the system module's
`src/test`, using Rumi's `EmbeddedXVM` to boot services), a `test` config
profile (loopback bus + `loopback://.&initWaitTime=0` discovery), and a
`junit` + `maven-surefire` (Java-17 `--add-opens`) wiring in the system POM.
Modelled on the Rumi sample apps (`nvx-apps`) and Paywhere. The
`/test-the-builder` skill drives the whole loop: scaffold every service type +
a custom connector, then build and run it through this harness.

Standing the harness up exposed several bugs that `mvn package` had hidden,
because **no generated app had ever actually been run** — the production
launcher is lenient where the in-process path is strict:

### X-DDL `xmlns=""` failed schema validation under EmbeddedXVM

`ConfigInjector` parsed config fragments as namespace-less XML and appended them
under the x-ddl document, so every injected element serialized with `xmlns=""`.
The production launcher tolerated it; `EmbeddedXVM` schema-validates the DDL and
rejected it (`cvc-complex-type.2.4.a: element 'bus' … x-ddl:bus expected`). Fix:
inject/create config elements in the x-ddl namespace — wrap fragments in an
x-ddl-namespaced root before parsing, and have `XmlDomUtils.getOrCreateChild`
create children in the parent's namespace. Lesson: machine-generated XML must be
namespace-correct, not just well-formed; a lenient consumer hides the defect
until a strict one (a validating parser) loads it.

### Rumi 4.0 needs BOTH javax and jakarta JAXB

The engine never started: Rumi 4.0's config layer (`VMConfigurer`) uses
`javax.xml.bind`, while its engine (`AepEngine`) wires Jackson's *jakarta*-xmlbind
introspector (`jakarta.xml.bind.annotation.*`). The generated parent POM pinned
only the javax-mapped `jakarta.xml.bind-api:2.3.2`, so the jakarta side was
missing and `onMessagingStarted` died — for **every** generated app, webservice
or not. Fix: ship both namespaces side by side — javax via the legacy
`javax.xml.bind:jaxb-api` coordinate (so it doesn't collide with the
`jakarta.xml.bind:jakarta.xml.bind-api:4.0` the engine needs). Lesson: the
javax→jakarta JAXB split is per-Rumi-version; a runtime test is the only way to
catch a dependency that compiles fine but isn't on the runtime classpath.

### Smaller catches

`--` is illegal inside an XML comment (broke a generated POM); the webservice
default port 8080 collides with common local services (tests override it via the
`...http.port` system property).

### ADML type-reference rules learned at runtime

Editing models by hand (or by code generator) means re-discovering rules the ADM
parser enforces but rarely documents. Three came out of running edited models
through ADM+ASM codegen in `/test-the-builder`, and they're worth memorizing
because two of them are *exact opposites*:

1. **Field scalar type names are capitalized** — `Long`, `Integer`, `String`,
   etc. The parser aliases a few lowercase Java primitives (`int`, `char`) to
   their canonical names, but **`long` is NOT aliased** and silently mis-parses.
   So `AdmTypes.normalizeFieldType` now lowercases-then-canonicalizes every field
   type (`long`→`Long`, `int`→`Integer`, …) in `ModelTypeWriter`/`FieldEditor`,
   removing the foot-gun entirely.
2. **An entity used as a message *field type* MUST have `asEmbedded="true"`** on
   its `<entity>`. An embedded entity is serialized inline into the owning
   message; without the flag the codegen won't treat it as embeddable.
3. **An entity used as a *collection element* must NOT be `asEmbedded`**, and a
   collection may only contain entity/message types — **never scalars**. This is
   the exact inverse of rule 2: the same entity is `asEmbedded` when it's a
   message field but plain when it's a collection element. Get the two confused
   and the model compiles in one shape and fails in the other.

The takeaway: model-editing operations can't be "just write the XML" — they have
to encode the ADML type system's quirks, because a malformed-but-well-formed
model sails past the SDK build and only explodes when real codegen runs over it.

## Model editing: ids are never reused

The model-editing epic is **complete** — all phases/slices shipped (now on `1.0`
and `main`). The operation catalog above is fully implemented: message
add/remove (scope-aware: service-messages or the shared ROE model), embedded
`<entity>` CRUD across ROE, service-state, and service-message models,
collections (`StringMap`/…/`Queue`), entity-level attributes (notably
`asEmbedded`), field-type normalization to canonical ADML scalar names,
referential-safety-on-remove (with a `force` override), and app-global
factory-id never-reuse via the `.rumi-factory-ids` ledger. No need to re-list
the operations — every row in the catalog is wired SDK → REST → MCP.

Field, message, entity and collection ids identify a type or field on the wire,
so a removed id must never be re-handed-out — recycling it lets an old peer
misinterpret a new one. `ModelIdAllocator` allocates
`max(present ids ∪ reserved-tombstone ids) + 1`, monotonic; a deleted field is
physically removed but leaves an `<!-- id=N reserved (removed name) -->`
tombstone (the convention the hand-written models already use) so its id stays
retired. The earlier `MessageEditor`/`StateEditor` allocators *gap-filled*
(recycled the lowest free id) and each scanned only one element kind — a latent
backward-compat hazard plus an entity↔collection id-collision risk, both fixed.

Corollaries the model editors encode:
- **No retype.** A field's type can't change on the wire; "change a field" is
  delete (id retired) + add (new id). Deprecate is a *separate* op (keeps the
  field, marks accessors `@Deprecated`). Rename is id-stable and wire-safe (but
  hand-written Java referencing the old accessor still needs a manual fix).
- **API operations reference ROE.** An `api.xml` `<operation>`'s
  `inMessage`/`outMessage` resolve against the model its `<messages modelFile>`
  points at — ROE by default. So operations pair with ROE messages; this used to
  surface only when ASM codegen ran (the model-edit regression in
  `/test-the-builder` runs ADM+ASM on the edited models to catch exactly this
  class of thing). `ApiOperationEditor` now enforces it at edit time — against
  the model the api.xml *names*, not the one the convention assumes (RUMI-393,
  written up under "Mirror the generator" below).

### The factory-id ledger: record on add, never on remove

The same "never reuse" discipline applies one level up, to **factory ids**,
which must be unique across the whole system. `FactoryIdCollector` allocates the
first gap in the used set — but a *removed* service frees its ids on disk, and a
naive scan of the live model files would happily re-hand-out that gap to the next
service. So the app keeps an append-only ledger, the `.rumi-factory-ids` sidecar
at the app root. `collectUsedIds` unions the live model-file scan **with** the
ledger, and `recordAllocatedIds(appRoot)` folds the present ids into the ledger
after each `ServiceBuilder.createService` / `ApplicationBuilder.createApplication`
write. The ledger is append-only — never pruned.

The subtle, deliberate choice is **recording on *add*, not on *remove***.
Recording on remove would be the obvious symmetric design, but it's fragile: if
a service module is deleted out-of-band (someone `rm -rf`s the directory, or
deletes it through plain git rather than `ServiceRemover`), the remove hook never
fires and the id silently becomes reusable again. By folding ids into the ledger
the moment they're *minted*, the id survives no matter how the module later
disappears — `ServiceRemover` doesn't even touch the ledger, because it doesn't
need to. The ledger is a high-water record of "ids this app has ever issued,"
which is exactly the invariant we want.

**Migration caveat:** services created *before* this feature shipped have no
ledger entry. Their ids are captured by the live-file scan only while the service
exists; if such a service is removed, its ids fall back to being reusable. The
ledger only protects ids minted after a `createService`/`createApplication` that
ran the recording step. (In practice the test-the-builder runtime check exercised
the new path, so any app scaffolded going forward is covered from birth.)

## Validation: what a schema can and cannot tell you (RUMI-376/377/378/379)

An August 2026 audit asked a blunt question — what actually proves a generated
app is valid? — and the answer was "nothing." The model files the editors spend
most of their time writing were never schema-checked, the one schema we did
bundle was a hand-maintained copy, the tests proved output was readable by the
component that had written it, and no CI step ever compiled a generated app.
Closing that produced four lessons worth more than the code.

### A hand-maintained copy of someone else's schema is a slow-motion bug

`ConfigValidator` validated against a checked-in `x-ddl.xsd` whose own javadoc
called the refresh mechanism a TODO. The interesting part is not that it was
stale — when measured it happened to be byte-identical to the pinned 4.0.637
artifact — but that *nobody could have known either way without checking*. A
validator trusted to be authoritative while quietly a version behind is worse
than no validator: it drifts in both directions, rejecting what the platform
accepts and accepting what it rejects, and both failures look like correctness.

The fix removes the category rather than the instance. All three schemas
(`x-ddl` from `nvx-rumi-ddl`, `x-adml` from `nvx-rumi-adm`, `x-asml` from
`nvx-rumi-client`) are unpacked at build time from the artifacts matching
`nvx.rumi.version`, and the checked-in copy is deleted. Staleness becomes
structurally impossible: there is no second copy to drift, and nothing to
hand-edit. The general shape — *derive it, don't copy it* — applies any time you
find yourself vendoring an artifact that someone else owns and versions.

### Ask what the schema actually checks before trusting it to check anything

The obvious plan was "turn on schema validation and the known ADML foot-guns
fall out." Measured against the real `x-adml.xsd`, they do not. `field/@type` is
declared `xs:string` and XSD 1.0 does no cross-referencing, so `type="long"`
(which the ADM parser does not alias and silently mis-parses), an entity used as
a message field type without `asEmbedded="true"`, and even
`type="NoSuchTypeAnywhere"` all validate perfectly cleanly.

That is why `ModelValidator` is two layers: schema validation for structural
damage, and a semantic layer for the reference rules the schema cannot express.
`ModelValidatorTest.schemaAloneAcceptsWhatTheAdmParserRejects` pins the finding
in a test, so the second layer can never be mistaken for redundant and quietly
deleted by someone who assumes what we assumed. When you add a validator, spend
the ten minutes to find out what it actually rejects; "we validate against the
schema" is a claim about coverage that is very easy to get wrong.

### Round-trip tests through your own parser prove almost nothing

The editor tests all had the same shape: write with the editor, read back with
the matching introspector, assert the values survived. That proves the output is
parseable *by the component that produced it* — a closed loop that cannot detect
a file which is well-formed but invalid.

The moment real schema validation was switched on, it caught a defect that had
been sitting in fixtures across both the SDK and REST suites: they wrote
`key="true"` on a field. ADML has no `key` attribute; the real one is `isKey`.
The SDK passes `FieldDef` attributes through verbatim, so a user who copied that
would have got a model that fails ADM codegen — and the tests would have gone on
being green, because the introspector reading it back did not care either. Some
tests used `isKey` and some used `key`, which is exactly how this kind of thing
hides. **Validate against an external standard, not against your own reader.**

### A check nobody has pointed at real data has not been tested

`ConfigValidator` had existed since Phase D4 and had never once been run against
a scaffolded app's `config.xml` — only against placeholder-free fixtures. The
first time it saw a real one, it failed on every X-DDL property placeholder:
values like `${SERVICE_PERSISTENCE_QUORUM::1}` sit in attributes the schema types
as `integer` and `boolean`, and the platform substitutes them *before* parsing.
So the validator was, in practice, unusable on the very files it was written for,
and the passing test suite said otherwise.

It now resolves `${prop::default}` to the default before validating — faithful
rather than a fudge, since that is the value the platform uses when nothing
overrides it, so the defaults get genuinely type-checked instead of skipped — and
declines to type-check a placeholder with no default, whose value cannot be known
statically. The same sweep found `ConfigFragmentEditor` injecting fragments
without the x-ddl namespace, producing the `xmlns=""` bug written up above as
already fixed. It *was* fixed — in `ConfigInjector`. The sibling editor added
later never got it. **When you fix a bug, grep for the pattern, not the file.**

### Coverage lists that must be remembered will eventually be wrong

The MCP suite's `EXPECTED_TOOLS` had already gone stale once, silently missing a
whole slice of tools. Only 14 of 47 tools were named in any routing test. The
answer is not to write the missing 33 by hand and re-open the same gap next
quarter: it is to *derive* the expected set. `MutatingOperationCoverageTest`
scans for public static `ChangeSet`-returning methods and fails the build if one
has no validity test; `test_tool_coverage.py` drives every registered tool
through the mocked REST boundary and pins `EXPECTED_TOOLS` against live
registration. A list that has to be maintained by memory is a list whose being
wrong looks precisely like its being right.

### The release now refuses to ship a builder that produces broken apps

`ci/release.sh` ran `versions:set` and `-Pdist` and nothing else, so nothing
stopped a release whose generated apps did not compile — the only proof was a
manual skill someone had to remember to run. `ci/verify-generated-app.sh` now
scaffolds every service type plus a custom connector, builds it, and *runs* it
in-process, as step 0 before any artifact reaches the downloads tree. It takes
about a minute. It has no skip flag, deliberately: every other step has one
because skipping it degrades a release, whereas skipping this one would let
through the exact defect it exists to catch.

### The type the validator had never heard of (RUMI-582)

A validator that checks references is only as good as its list of things that can
be referred to. `ModelValidator` built that list from entities, messages and
collections, and left out the fourth kind of type ADML has: the `<enum>` under
`<enumerations>`. So a field typed with an enum the model itself declared was
refused as "not defined in this model or any imported model", and `add_message`,
`add_field` and `apply_model` could not add one. Rumi models use enums all the
time (Datafye's ROE has several), so this was the common case, not an edge.

It was found by accident, building the RUMI-581 release gate: the probe message
needed an enum field, the editor refused it, and the gate had to write that field
into the XML by hand. That workaround is the tell. **When a test has to go around
your own tool, the tool has a bug.** The gate now adds the field through
`add_message` like any other, so it proves the fix every release.

The fix lists enums, local and imported, as types. An enum is still refused as a
collection element, with a message that says it is an enum rather than calling it
undefined. Note the shape of the bug: the conservative design (stay silent when
unsure) did not help, because the validator was not unsure. It was confidently
wrong about a whole category it had never been told about.

### One JVM, one configuration: the port that was usually right (RUMI-583)

The in-process runner starts every container of an app in one JVM, one after
another. Rumi's configuration is not per container: `Config` is a static
singleton, and `EmbeddedXVM.create` resets it for each new container. In
production that never matters, because a deployed container has a JVM to
itself. In the runner it means there is a moment, just after a container
reports "startup complete", when its engine thread is still starting up while
the next container has already replaced the configuration.

The generated webservice read its HTTP port in exactly that moment, in its
messaging-prestart handler. Most of the time it won the race and read 8188;
about one run in five it read the next container's settings, found no port,
and used the default 8080. On a machine with 8080 free that is invisible,
which is how it survived until a Docker container on the dev Mac took 8080 and
the release gate started failing in bare mode, on unchanged `develop` too. The
lesson worth keeping: **a flaky failure that appears "after my change" needs a
control run on the code without it before anyone debugs the change.** The
control here failed one run in three and settled the question in minutes.

The fix is Rumi's own idiom: a `@Configured` field, which the container injects
while it loads the app, on the thread that is starting it, with its own
configuration in effect. The gate had a second, quieter bug: on this failure it
sent one SIGTERM and exited, leaving the runner JVM behind. It now waits and
then kills its own process tree, never a pattern match.

## Agents that outlive their own process (RUMI-558 to 561)

An agent service is a Rumi microservice with a Claude agent inside it (the design is in
`docs/design/agent-service.md`). The agent runs in a Python process that the service's connector owns,
and that process is the fragile part: it can crash, and the primary it runs on can fail over. Four
stories made the agent survive both, and each one taught something.

### The transcript is state, not a file (RUMI-558)

The Agent SDK keeps a conversation in a JSONL file on the host. After a failover the new primary is a
different host, so that file is simply not there. The SDK has a hook for this, `session_store`:
`append(key, entries)` and `load(key)`. Our adapter forwards every `append` through the connector into
the session's replicated state, and returns only when the service says "stored". When a new agent
process starts, the service pushes every stored transcript back to it, and `load` serves resumes from
memory.

Two details decided whether it worked. First, **with a session store set, the SDK always resumes from
the store**, never from a local file, so the replicated copy is the truth. A real turn proved it: a fresh
process with an empty config directory, given only the pushed transcript, remembered a codeword from the
first turn. Second, **ADML has no list**: transcripts are ordered parts in a `LongMap` keyed 0, 1, 2…,
because one entry (a tool result) can be far larger than a Rumi string.

A small trap: entities and collections share one id space in a model's factory. The first build failed
with "AgentSessions and TranscriptPart have the same type id".

### Wait for "stored" before you speak again (RUMI-559)

Girish's acknowledgement chain needs the agent to pause after every write until the service confirms it is
in replicated state. So every line the process writes carries an `ackId`, and nothing more goes out until
`stored` comes back. The connector holds the acknowledgement of the transaction that started a turn until
the next store commit, never longer: the engine completes transactions in order, so a long hold freezes
the whole service.

A turn now opens with a tiny `started` event. Without it, the first thing the process said might be the
model's first token, seconds later, and the held acknowledgement would stall every other session for
those seconds.

When the process dies, the connector replaces it, and the service *re-drives* the turn that was in
flight. The prompt is kept in state for exactly this. The new process continues the conversation rather
than starting over. The same recovery runs when a new primary takes over. A fresh process starts no turn
until the service says `ready`, so a resumed session is never loaded before its transcript has arrived.

### A failover test found a platform bug (RUMI-584)

The first forced-failover test passed, then failed 2 runs in 5. On takeover, the new primary re-sends
the outbound messages of transactions still in doubt. The copy it re-sends was deserialized from the
replication stream, so its metadata is read-only. The send then stamps a timestamp on it, the
stamp is refused, and the new primary stops itself. It was never an agent bug: any clustered
state-replication service can hit it. The core developer confirmed it from the code and filed
RUMI-584. Girish is folding it into an emergency Rumi patch.
Code review of the four PRs found the edges of the recovery design. They were all about the *old*
process leaking into the new one: an acknowledgement meant for a dead process matching a live one's
(ack ids now start at a random point per process), the dead process's Claude CLI child left running and
working beside its replacement (children are now tracked while the parent is alive), and a stop lost with
the process so the turn was re-driven anyway (the stop is now recorded in state). And when the connector
gives up on a process for good, it tells the service first, so every turn in flight gets an error reply
instead of silence.

The lesson is in how it showed up: a test that "passes" once proves very little. Repeat it, and read the
log of the run that failed rather than retrying.

### Agents asking agents (RUMI-560)

Each turn gets two in-process tools: `list_peers` and `ask_peer`. Asking is just an ordinary
`AgentRequest` with this agent as requester, so the peer cannot tell an agent from any other caller. One
peer session per conversation lets the peer remember what it was asked before. The failures had to be
loud: an unknown or silent peer is refused at once, and a peer that never answers is stopped when the
ask times out, so a tool call never hangs.

A real model found the tools on its own (through tool search) and used them correctly first time.
Review then found the quieter failures. A model that asks one peer twice at once would get `busy` back,
because both asks land in the same peer session, so asks to one peer now queue. Agents that broadcast at
different intervals judged each other dead, so each peer's silence is now measured against its own rhythm.
Running it also caught a shutdown hang. The SDK's last transcript flush is shielded from cancellation, so
it waited for ever for a `stored` from a service that had gone. On end of input the process now fails
every pending wait and refuses new ones.

### Configure it, then prove the configuration arrived (RUMI-561)

`AgentEditor` reads and updates an agent's model, turns, tools, purpose and system prompt. The model,
turns and tools are settings on the connector's descriptor, whose env key the editor reads from the
descriptor itself rather than assuming it. Unit tests can only show the editor wrote a file. So the
release gate configures its assistant through the editor, and a stub `whoami` turn reports what the
agent process actually received.

## The template that was advertised for twenty months (RUMI-597)

In April 2025 the service builder gained an enum with two values, `STATE_REPLICATION("sr")` and
`EVENT_SOURCING("es")`, in the same commit that added the first and only template, `processor/sr`.
The short name is a folder name: ask for event sourcing and the builder goes looking for
`templates/maven/service/processor/es`. Nobody ever created it. For twenty months every surface
offered the choice (the SDK, the REST service, the Dev MCP's docstring, the CLI's help), and
choosing it ended in an `InternalError` from inside the SDK, which REST returned as a 500. The
CLI developer found it in December 2026 by simply trying it. Even the person who wrote the enum
remembered an `es` template existing; what existed was its name.

The lesson is the same one this repo keeps relearning in different costumes: **an option is a
promise, and a promise nobody exercises is a rumour.** No test ever asked for `EVENT_SOURCING`,
so nothing could notice that the promise was empty. The fix came in two halves, and the second
matters more: the templates, and an app in the release gate that *runs* them.

Building it surfaced the subtler bug. The builder recognised a processor by its `state.xml`, and
an event-sourced processor has none, so the moment the template existed, the builder would have
listed the new service as a **driver**. Identity-by-side-effect is fragile: the file was a
property *most* processors happened to have, not the thing that makes a processor a processor.
The class's `@AppHAPolicy` is that thing, so that is what is read now.

And the proof had to be the model itself, not just "it boots". Event sourcing replicates the
messages rather than the state, so the gate runs the ledger as a primary and a backup, sends it
calls, and then reads the **backup's** own plain-Java counter. If it matches the primary's, the
backup got there the only way it can: by processing the same messages in the same order. One
assertion carries the whole idea.

## Two audiences, one template: the sample-free scaffold (RUMI-382)

A scaffold is a first impression, and for most of this project's life there was
only one audience to make it on: a human opening a generated app, who wants a
worked example to imitate. So the templates ship one — an echo request wired
through a real message to real replicated state, a driver with a rate-governed
sending thread, a connector with a scheduled alarm loop. (The webservice used to
ship a ready-made `/echo` REST endpoint too; since RUMI-459 endpoints are added
by command, and the app README shows the two that reach the samples.)

Then the audience changed. Sutra and the Rumi Support Agent build Rumi apps
through the Dev MCP, and the first thing they do after scaffolding is *delete all
of it*. The example is not merely useless to them, it is a bill: tokens to read
it, tokens to reason about which parts are load-bearing, tokens to remove it, and
a non-zero chance of leaving a fragment of somebody else's domain model in the
user's application. The scaffold was optimised for the reader who now accounts
for a minority of its use.

The obvious fix is a second, empty set of templates. It is also the wrong one,
for a reason this repository has already written down once: *a hand-maintained
copy of something is a slow-motion bug*. Two trees would agree on the day they
were created and quietly stop agreeing after that, and nothing would notice,
because nobody compiles a template.

So the two modes come out of one tree. Templates mark their demo regions inline
with balanced sentinel comments, in whatever comment syntax the file already
uses, and `SampleMarkers` drops whichever side the caller did not ask for:

```java
    // @sample-begin
    @EventHandler
    final public void onEchoRequest(final EchoRequest request) { ... }
    // @sample-end
    // @bare-begin
    // Request handlers go here...
    // @bare-end
```

There is exactly one definition of the processor template, and the modes cannot
diverge because there is nothing to diverge from.

### Where the default lives is the whole design

The temptation is to pick one default and apply it everywhere. That would be
wrong in one direction or the other, because the layers have different users.
The SDK and REST service keep samples **on** — the `rumi` CLI is theirs, and a
person running `rumi quickstart app` still wants the worked example. The MCP
tools default to **bare**, because their only callers are agents. The CLI gets an
explicit `--no-samples` for the human who wants what the agent gets.

That split is easy to state and easy to break, so `test_create_app_is_sample_free_by_default`
asserts the MCP default directly rather than inferring it from the layers below.
A default that everyone assumes follows from somewhere else is a default nobody
is actually testing.

### Make the mode a property of the app, not of every call

The first shape of this had `includeSamples` on every scaffolding call. It works
until someone creates an app bare and then adds a service without repeating
themselves, which is to say it works until the second call. So the mode is
recorded in the app's `.rumi` descriptor at creation and inherited by every
service added later; an explicit per-service value still wins. Nothing has to be
remembered twice, and `ServiceRemover` needed no changes at all.

That descriptor is also where the one genuinely nasty bug in this work was
waiting. `AppParams` is deserialized from `.rumi` by Gson, and a descriptor
written before this option existed has no `includeSamples` key. Had the field
been a primitive `boolean`, Gson would have left it `false` — silently converting
every app anyone had ever scaffolded to sample-free the moment they added a
service. The field is a nullable `Boolean`, null means "not recorded", and
`aDescriptorPredatingTheOptionStillMeansSamplesOn` pins it. The general shape:
**when you add a field to a serialized record, the interesting case is the
document that predates it**, and a primitive cannot express "absent".

### Deleting code is the direction that breaks things

Bare mode is not a smaller version of the same thing; it is a different artifact,
and removal is exactly the operation that produces well-formed-but-broken output.
An emptied model. An import pointing at a package with no types left in it. A
JAX-RS resource whose last endpoint just left, which compiles perfectly and may
or may not survive Jersey's model validation — a question nobody on this project
could answer from memory, which is precisely why guessing was not an option.

The answer was to keep a `/health` endpoint in the bare webservice and then go
find out empirically. `ci/verify-generated-app.sh` now scaffolds, builds and
*runs* both modes on every release, and `BareWebserviceTest` drives the health
probe over real HTTP against a booted engine. It roughly doubles the gate's
runtime, which is the correct trade: bare is the mode agents actually use, so
leaving it unproven would mean gating the rare path and shipping the common one
on faith.

One smaller lesson fell out of the resolver itself. The first version collapsed
the blank lines a removed region leaves behind with `(\n[ \t]*){3,}` → `\n\n`,
and the greedy final repetition happily ate the *next* line's indentation,
silently de-indenting generated Java. Matching only wholly-blank lines fixes it,
and `collapsingBlankLinesPreservesTheFollowingIndentation` exists so nobody
reintroduces the tidier-looking version.

### The gate's first real run failed on its own input (RUMI-384)

`ci/verify-generated-app.sh` was written for the 1.0.16 cycle but merged after
1.0.16 shipped, so **1.0.17 was the first release ever to run it**. It blocked
that release immediately, printing "this is a builder defect, not a test defect
— the generated app is the product." It was wrong. The generated app was fine.

The build log's error was that `nvx-rumi-bindings-bom:4.0.637` could not be
found, which looks like the Nexus proxy trap that strands the Bindings BOM after
most milestones. The tell that it was something else was in the URL Maven
actually requested:

```
.../nvx-rumi-bindings-bom/4.0.637%1B%5B0m/nvx-rumi-bindings-bom-4.0.637%1B%5B0m.pom
```

`%1B%5B0m` is `ESC [ 0 m`, an ANSI colour reset. The script derives the Rumi
version with `mvn -q -DforceStdout help:evaluate`, and Maven colourises its
output when it believes stdout is a terminal — which it is under TeamCity's
Docker wrapper, and is not when you run it locally through a pipe. So the
captured version was `4.0.637␛[0m`, it went straight into the generated app's
`<nvx.rumi.version>`, and every dependency lookup asked for a version with an
escape sequence in it. The BOM was simply the first to be asked.

Three things worth keeping from this.

**Read the URL, not the error.** "Could not find artifact X:4.0.637" and "could
not find artifact X:4.0.637␛[0m" render identically in a terminal, because the
escape sequence is invisible by construction. The only place the difference
survived was the percent-encoded URL in the log. When an artifact that plainly
exists reports as missing, compare the exact string being requested against the
exact string you expect, byte for byte, before concluding the repository is at
fault.

**A value read from a tool is input, and input gets validated.** The capture now
disables colour, strips escape sequences anyway, and rejects anything that is not
shaped like a version — three guards where one would do, because the failure they
prevent costs a release cycle and they cost three lines. The version check in
particular converts a confusing 404 three minutes downstream into an immediate
message naming the offending value.

**Anything that only ever runs in CI has not been tested.** This script had been
run many times on a developer machine and passed every time; a piped stdout is
not a TTY, so the bug could not appear there. The reproduction was one command —
`script -q /dev/null mvn ...` to attach a TTY — and it should have been part of
writing the script, not part of debugging it. The general form: when a script's
behaviour depends on its environment, exercise it in the environment that
differs, not only the one on your desk.

### Same bug, second reader (RUMI-464, 1.0.26 burned)

Three months later the colour came back through a different door. RUMI-384 had
fixed the one place the gate read a *value* from Maven. RUMI-457 (11-02) added a
second place that read a *result*: a grep for the `Tests run: N, Failures: 0 ...
in com.example.demo.RestEndpointTest` summary line. Under TeamCity's TTY that line
arrives wrapped in bold and green escape codes, the regex never matched, and the
1.0.26 release refused to publish a test that had passed. It had already deployed
the parent, SDK and REST jars, so those were purged from Nexus and the re-run
shipped as **1.0.27**.

The fix kills the mechanism instead of patching the reader: colour is switched off
once for every Maven call in the script (`MAVEN_ARGS="-B -Dstyle.color=never"`),
and every place that reads Maven output goes through one `strip_ansi` helper as a
backstop. Two traps turned up while proving it:

- **TeamCity's downloadable build log is not the raw log.** It replaces ESC with a
  space, so a fixture cut from it "passes" under the old regex. The real failure
  only reproduced after rebuilding the escape bytes with `perl`.
- **`sed ... | grep -q` under `pipefail` can fail on a match.** `grep -q` exits on
  the first hit, `sed` takes SIGPIPE, and the pipeline reports failure. Feeding
  grep through process substitution (`grep -q ... <(strip_ansi file)`) avoids it.

The lesson generalises the RUMI-384 one: when you fix a class of bug, fix it for
every reader of that input, including the ones that do not exist yet. A per-reader
fix is a fix for one release.

## Mirror the generator (App Builder 1.0.21)

Four tickets shipped together in August 2026 as **1.0.21** against Rumi 4.0.640
(PR #6, rebase-merged to `develop`, `1.0` and `main` fast-forwarded behind it,
head `a56c8b3`; 278 SDK tests, up from 269, plus 16 REST, 294 reported by CI).
They look unrelated on the ticket board — a reserved-word list, an api.xml
check, an import statement, a spelling — and they are all the same question
asked four times: **what exactly does the Rumi code generator accept?** The SDK's
job is to accept precisely that, and every bug below is the SDK's answer having
drifted from the generator's, in one direction or the other. Broader lets a bad
edit through to explode at codegen; narrower rejects a model that would have
worked. Neither error is safe, but they are not symmetric, and knowing which one
you are choosing is most of the work.

### The reserved-name list nobody had actually read off the base class (RUMI-387)

An ADML field named `message` generates `getMessage()`, which cannot override the
`final public getMessage()` a generated type inherits — a compile error in code
the user never wrote, from a name that looks entirely reasonable. That much this
document already knew: it is written up above, discovered by hand when the
webservice template first hit `mvn package`. `ReservedNames` plus a check in
`ModelValidator` turn it from folklore into a rejection at edit time.

The interesting part is what changed once someone opened `RogNode` and
`MessageViewImpl` and read them, instead of working from the bug report. Two
corrections, in opposite directions.

**`tag` is not reserved.** It had been reported as reserved, and it looks like
it should be. But the inherited methods are `getTag(int)` and
`setTag(int, Object)` — they take arguments. A field named `tag` generates
`getTag()`/`setTag(Object)`, which are legal *overloads*, and the app compiles.
Listing it would have produced a false rejection, and a validator that rejects
valid models is worse than one that misses an invalid one: the miss is caught
minutes later by codegen with a clear compiler error, while the false rejection
blocks a legitimate edit with an authoritative-sounding message and no
recourse. Only **no-arg** getters can collide, and that is the rule the list is
derived from.

**The list is ~70 names, not the four that were reported.** `RogNode`
contributes most of them, and the ones worth fearing are not the obvious ones.
`messageKey`, `createTs`, `parent`, `metadata`, `requestId` all read as ordinary
domain fields — which makes them *likelier* to be chosen than `message`, not
less. Nobody names a field `message` twice; plenty of people name one `parent`.

The list is a static array pinned to the milestone, with the grep that derives it
sitting in the class javadoc, and a note in CLAUDE.md to re-derive it on a
milestone bump. Deriving it at build time — unpack the Rumi jars, scan the
bytecode for final no-arg getters — is the version of this that cannot go stale,
and this repository has argued for exactly that discipline once already, for the
schemas. It was judged more machinery than this check is worth today: the base
classes are stable across milestones in a way an XSD is not, and the cost of
being one milestone behind is a missed rejection, not a wrong one.

#### The third source the derivation could not see (RUMI-520)

The paragraph above is confident about where the names come from, and it was
wrong about the boundary. "Final no-arg getters on `RogNode` and
`MessageViewImpl`" is a *derivation*, and a derivation answers only the question
it asks. Every generated `Pojo` **also** carries a lifecycle bitmask whose
`setX` / `isX` / `clearX` accessors are generated **into the class** rather than
inherited — so no amount of reading those two base classes would ever have found
them. Six more names: `created`, `pooled`, `private`, `wasRun`, `wasSet`,
`onlyPojos`, read off a real generated `GreetRequest.java` at 4.0.667.

The one that actually bites is `created`, and the reason is almost funny.
`createTs` was already on the list. The neighbour was guarded, so anybody
scanning the list saw the area was covered and moved on — which is exactly how
the gap survived a ticket written *about* this list. And `created` is a name
people reach for twice over: once for a timestamp, once for the
did-this-create-a-new-record flag on an upsert response.

Adding the names made the refusal correct and its explanation wrong, which was
the follow-up fix and the more interesting half. The message told the author
their field collided with a final method inherited from `RogNode` /
`MessageViewImpl` — true of 70 names, false of these six — and sent them to open
a base class that does not mention `created` anywhere. So the two sets are now
stored separately and `ReservedNames.collisionSourceOf(name)` reports which one
fired. **A correct refusal with a wrong reason is a worse bug than a missing
refusal**, because the author trusts it and spends the next twenty minutes in the
wrong file. There is no credit for rejecting the right thing if you name the
wrong cause.

The general rule this earns is about what the validator's silence means. **A
rejection from here is trustworthy; an acceptance is not.** The class knows about
name collisions, not about everything the ADM generator can refuse, and nothing
in the surface will tell you the difference. So: **compile after a model change,
before writing the Java that depends on it.** Writing the handler first means the
model's defect arrives dressed as an error in code you just wrote.

### Validate against the model the file names, not the one convention expects (RUMI-393)

`ApiOperationEditor` let you name any message in an operation's `inMessage` or
`outMessage`, as long as it existed in *either* the service's message model or
ROE. The generator is stricter: an `<operation>` resolves its messages against
the single model the api.xml's own `<messages modelFile>` points at, and nothing
else. So the SDK happily wrote operations that ASM codegen would later refuse.

The fix reads `modelFile` and validates against that one model. Two things it
deliberately does *not* do, both of which were proposed and rejected on the way:

- **It does not assume ROE.** Pointing at ROE is a scaffolding convention, and
  the api.xml belongs to the user, who may point it anywhere. A validator that
  hard-codes our own convention stops being a validator and becomes a style
  guide with a 422 attached.
- **It does not follow the named model's imports.** This one is tempting,
  because a model that imports another can reasonably be said to "have" its
  types. But `AsmModel.resolveMessage` does a *local* lookup — imports do not
  widen it. Accepting more than the generator resolves would let through exactly
  the edit the check exists to catch.

A trap in the implementation is worth recording on its own, because it produced
the most dangerous kind of bug: one that passes its own tests. `modelFile` has to
resolve against **every** module's `src/main/models`, not against the directory
the api.xml lives in, because the shared ROE model lives in a different Maven
module. At build time the generator finds it on the classpath, where module
boundaries have already been flattened away; on disk they very much still exist.
The first implementation resolved relative to the api.xml, found nothing,
concluded it "cannot establish scope", and **silently skipped the check** — while
every test written for it went green, because the fixtures were single-module.
A validator with a graceful-degradation path has a silent-success mode, and a
test suite that never exercises the multi-module shape will never tell you that
the check has quietly turned itself off.

### The import that was load-bearing for a feature it had nothing to do with (RUMI-389)

Generated `Main.java` used wildcard imports of the app's `roe`, `messages` and
`state` packages. That is fine until a name is defined in two models, at which
point the generated file does not compile and the error blames a line the user
did not write. The fix is single-type imports, with the sample-only ones moved
inside the `@sample-begin` regions where they belong.

The templates were the easy half. The consequence that mattered was in
`JavaSourceEditor.addHandler`, which had been relying on those wildcards without
anybody writing that down: it inserts a handler method for a message type and
had never needed to import it, because the wildcard already covered every
message in the app. Removing the wildcards without touching the editor would
have made **every** `add_handler` call emit source that does not compile — an
agent-facing operation, silently broken, in service of fixing a name clash that
only bites apps with two models. Strictly worse than the bug being fixed.

So the editor now adds the import itself, and how it resolves the namespace is
the part worth keeping. It reads the `namespace` attribute off whichever model
actually declares the message, rather than assembling a package name from the
app's group id and service name. Assembling would work for every app the
scaffolder produces and fail for the one that has been rearranged by hand —
which is the whole point of an *editor*, as opposed to a generator. And a type
that no model declares gets no import at all rather than a guessed one: a
missing import is a compile error that names the type, while a wrong import is a
compile error that names a package nobody has ever heard of.

Two smaller findings. The `roe` wildcard turned out to be unused in every
template, which is a reminder that generated code accumulates the same dead
weight hand-written code does, with nobody reading it. And the thing that
actually proved this work was `ci/verify-generated-app.sh` — both scaffold modes
built and run against 4.0.640. A template change cannot show up in a compile of
the scaffolder, so the SDK build going green says nothing at all about it; the
gate is the only witness.

#### …and it imported one type where the body named two (RUMI-520)

The fix above replaced a wildcard that covered *every* message in the app with
an import of exactly *one* — the handler's parameter. That is the type the editor
knew about, and it is not the set of types the method uses. A request handler
almost always builds a response, so the generated `Main.java` named a second
type it had never imported, and the app did not compile. `add_handler` had no
`imports` parameter either, unlike `add_rest_endpoint`, so the author could not
even supply the missing one from the call: the only remedy was to hand-edit a
file the tool had just written, in a surface whose whole promise is that you do
not.

The editor now resolves the model types the body names and imports those too,
and takes an `imports` list for types outside the models. The resolution rule
from RUMI-389 is kept exactly: a name that resolves to no model is **skipped**,
never guessed, because a missing import is a compile error that names your type
while a wrong one names a package nobody has heard of.

What this pair of bugs is really about is scope. The wildcard removal was
reasoned through carefully — the lesson above records the care — and it drew its
replacement from the *signature*, which is the part of a handler the editor
authors. The body is the part the caller authors, and it was simply not in the
frame. **When you replace something broad with something precise, the question
is not "is the precise thing correct?" but "is it the same shape as what it
replaced?"** A wildcard covered the body for free. One import does not, and
nothing failed until a human wrote a handler that did the ordinary thing.

### Accept the spelling the platform prints (RUMI-388)

`ServiceHAModel.fromString` was `valueOf`, so `StateReplication` — which is
exactly what the generated `@AppHAPolicy` annotation shows, and therefore exactly
what a user or an agent copies — returned a 400 that named `STATE_REPLICATION`,
a constant nobody had typed. `fromString` now accepts the enum constant with or
without the underscore, plus the short template name, case-insensitively; the
REST DTO calls it instead of `valueOf`; and the MCP tool description enumerates
what is accepted, so the model does not have to guess and then retry.

The generalisation is small but it recurs: when a value appears in generated
output in one spelling and is accepted at the API in another, the API is wrong,
regardless of which spelling is the "real" one internally. Users do not read
your enum; they read what you printed for them.

### Writing the warning down did not prevent the repeat

RUMI-393 landing in the SDK turned two `DevCommandIntegrationTest` cases red over
in `nvx-rumi-cli`, during what was meant to be a one-line version bump. The tests
added a service-scoped message and named it in an api.xml operation — that is,
they had been asserting the old, broken behaviour, and the fix is to the tests.

This is the same shape RUMI-383 already produced and already had a lesson written
for it: a validator arriving downstream turns latent invalid data into a build
break at the worst possible moment, so sweep the consumers *before* their next
pin move, not after. What is new here is that the behaviour change was predicted
in writing, on this very PR, and then simply not acted on. The CLI's snapshot
build found it instead.

That is the lesson worth banking, and it is not about validators. **A warning
recorded is not a task scheduled.** The note went into a PR description, which is
a document nobody reads again after the merge button, and the work it implied —
grep the consumers, fix their fixtures, land it alongside — belonged in a ticket
or in the same change set. Prose in a review thread has no owner and no due date;
the only reason this cost minutes instead of a release is that the CLI happens to
build on a snapshot.

## The request that went nowhere (RUMI-456 to 461)

A customer building a system with a separate REST tier in front of their
services reported that a REST call into a service simply never came back. No
error, no log line, just a timeout. Their write-up called it a platform gap, and
it was three gaps stacked on top of each other.

**The silent drop.** A Rumi client sends its requests on the target's client bus,
keyed with the *name it was given* for the target. The target engine subscribes
with its own engine name, which is `<service>-<partition>` (`demo-orders-1`), not
the bare service name. Hand the client `orders` and every request lands on a key
nobody listens to. Nothing is wrong enough to fail; it is just addressed to an
empty room. The fix came in two halves. Core (RUMI-458) now logs an unanswered
request with the service, key and channel it went to, so the next person sees
*where* it went. App Builder writes the engine name itself, read from the
`<app template>` instance in config.xml, so nobody types it.

**The attributes that did nothing.** api.xml accepted `RESTPath` and `RESTMethod`
on an operation. They looked like the switch that turns an operation into an
HTTP endpoint, and nothing read them. They were removed outright (RUMI-456)
rather than deprecated: a deprecation warning on a field that never worked would
have told people it used to.

**The generator that guessed.** The first cut of the REST-endpoint tools generated
an endpoint *from* an operation: pick the verb, the path and the downstream
operation, and out comes the code. Girish turned it around before it merged. An
endpoint's body is the developer's code, exactly like a message handler's, so
`add_rest_endpoint` takes the body and writes only the JAX-RS method around it.
Calling another service is a separate, explicit step, `add_service_client`,
which adds the client class, dependency, client bus and config. Generation that
guesses intent produces code nobody chose; a tool that does the plumbing and
leaves the decisions to the caller produces code somebody can own. The
quickstart (RUMI-459) then shows both kinds of request-reply, with the
webservice's own engine and with another service, built through those same
commands rather than shipped pre-wired.

Three things worth carrying forward:

- **A shared model has a blast radius.** The sample processor's echo messages
  live in the ROE model every service shares. The first version of removal
  force-deleted them, which would break a build in a service the user never
  touched if anything else used them. Removal now checks every other module
  first, and scaffolding refuses a name that is already taken, because adding a
  message is a silent noop on an existing name.
- **An empty answer is not a safe answer.** Listing endpoints on a mistyped
  webservice returned an empty list and exited 0, which a script reads as
  success. Every read and removal now refuses a name that is not a webservice,
  and the reverse lookup (`list_service_clients` with only `service`) refuses an
  unknown service instead of saying nobody calls it.
- **A gate that skips the new tools is not a gate for them.** The MCP end-to-end
  gate, which exists to catch field-name mismatches between the MCP and REST
  layers, called none of the nine new tools. Every mocked test passed. It now
  drives all of them over the wire.

## Lessons Learned (REST distribution & runtime)

Lessons from getting the REST service to build, publish, and stop
cleanly across machines and a containerized release.

### Kill the wrapper, orphan the JVM

The first stop logic killed the launcher pid. But `bin/xvm.sh` is a
wrapper that *forks* the actual JVM, so killing the wrapper left the
JVM running and holding the port — the next start would fail. The fix:
stop via `xvm.sh appbuilder-rest --action stop`, which has
`com.neeve.server.Main` discover the running XVM through its discovery
descriptor, connect to its admin port, and tell the XVM to shut its own
JVM down gracefully. The takeaway: when a process supervises a forked
child, never reach for the parent's pid — ask the child to stop itself
through whatever control channel it exposes. `scripts/start.sh` and
`scripts/stop.sh` are now the single source of truth, and the installer
delegates to them. (Note: the `scripts/launch` / `scripts/shutdown`
XVM-DSL files are a *different* path — they drive the controller/xar
Rumi Management deployment, not the direct `xvm.sh` launch.)

### Discovery must be deterministic, and `loopback://` isn't it

Stop-by-discovery only works if the stopper finds the same XVM the
launcher started. Left unset, Rumi's discovery defaults to multicast on
an auto-selected NIC — non-deterministic across machines and flaky in
CI. The obvious-looking fix, `loopback://`, is wrong: that's an
*intra-JVM* bus and can't span the separate REST, MCP, and admin-client
JVMs. The right answer is multicast *bound to loopback*:
`mcast://224.0.1.200:4090&localIfAddr=127.0.0.1` in the `standalone`
profile, plus `-Djava.net.preferIPv4Stack=true` in the wrapper JVM
params. **Caveat worth remembering:** loopback-bound multicast needs the
`lo` interface to carry the MULTICAST flag. macOS `lo0` does by default;
Amazon Linux 2023 `lo` usually does **not** — fix with
`ip link set lo multicast on`.

### macOS is always x86-64 (for now)

There's no arm macOS build of the sandbox bases yet, and Apple Silicon
runs the x86-64 build fine under Rosetta. So `detect_arch()` in the REST
installer forces `cpu=x86-64` whenever the OS is macOS, and
`RELEASE_ARCHES` defaults to the x86 pair (`linux-x86-64 osx-x86-64`).
The lesson: don't publish arches you can't actually build — the arm
sandbox bases (`nvx-rumi:sandbox-{linux,osx}-arm-64`) aren't published,
so claiming arm support would just hand users a broken install.

### An unpinned CI step is a landmine that fires on an unrelated commit

The snapshot build's third step validates the MCP sources with `python3 -m
compileall`. The build config had **no agent requirements**, and only two of the
four authorized TeamCity agents carry a `python3` (the two lab/perf agents are
python2-only). For five consecutive builds the scheduler happened to pick the
Default Agent and everything was green — then a **docs-only commit** (six added
lines of markdown, no code) landed on a lab agent and the build went red with
`python3: command not found`, exit 127, after 216 Java tests had already passed.

Two things worth carrying forward. First, the *diagnostic* one: when a build
fails on a commit that cannot possibly have caused it, stop reading the diff and
start diffing the *environment* — compare the agent, the toolchain, and the
parameters against the last green run. The revision is the most visible variable
but it isn't always the one that changed. Second, the *preventive* one: any CI
step that shells out to a host tool has an implicit host dependency, and an
implicit dependency with no agent requirement to enforce it isn't a working
build, it's a build that hasn't been unlucky yet. Both App Builder configs now
pin `teamcity.agent.name = Default Agent` — the release build for the downloads
tree, the snapshot build for `python3`. See `ci/README.md` for the agent
inventory.

### Containerize the release toolchain, not the product

The build agents are Amazon Linux 2 (Python 3.7, old OpenSSL, no Java
17 / matching Maven). Rather than fight the host, the release runs
inside `ci/Dockerfile` (`python:3.11-bookworm` + OpenJDK 17 + Maven +
PEP 517 `build`); the agent needs only Docker. Two gotchas this surfaced:
(1) Debian's Maven 3.9 carries the maven-default-http-blocker, so the
pom's `repositories` *and* a freshly-added `pluginRepositories` had to
move to **https** `nexus.n5corp.com` (Maven 3.6.3 was pinned in earlier
iterations for the same reason). (2) Each per-arch `mvn clean` wipes the
module `target/`, so the per-arch REST tarballs are staged in
`${REPO_DIR}/.release-dist` *outside* `target/` — otherwise the next
arch's clean would delete the previous arch's tarball. This is also why
build hosts need `python3.11` explicitly: AL2023/RHEL9 ship
`python3` = 3.9, below the MCP's `>=3.11` floor, so the MCP build and
installer probe for `python3.11` first.

### A build that watches a different branch fails by saying nothing

Cutting the 4.0.637 milestone (July 2026, App Builder 1.0.16), the version
bump went to `develop` and was pushed. Then: nothing. No build queued, no
red build, no email. The snapshot config's VCS root resolves
`build.appbuilder.branch = 1.0`, and `develop` simply isn't a branch it
watches. The fix is one line of git — fast-forward `1.0` and `main` to
`develop` and push them, which this repo does anyway since the three
branches are kept in lockstep.

The lesson is about the *failure mode*, not the branch name. A VCS trigger
that watches a branch you didn't push to doesn't fail — it declines to
happen. Nothing turns red, so there's no signal to chase; you find out
later, when someone asks why the artifact everyone assumed was published
isn't there. A build that fails loudly is a gift by comparison: it names
itself and hands you a log. Silence is the expensive failure, which is why
"did the push actually trigger a build?" belongs in the release checklist
right next to "did the build go green?" — the first question is the one you
forget to ask.

### `versions:update-properties` will happily hand you an alpha

The other trap on that same milestone bump. Running
`mvn versions:update-properties` to pick up the new `nvx.rumi.version`
also rewrote five unrelated properties in
`nvx-rumi-appbuilder-rest/pom.xml`: jetty `12.0.16` → `12.1.11`, jackson
`2.18.2` → `2.22.1`, swagger `2.2.36` → `2.2.52`, and — the two that
matter — jersey `3.1.11` → **`4.0.0-M2`**, a milestone build, and slf4j
`2.0.16` → **`2.1.0-alpha1`**, an alpha. A jersey major-version jump alone
would have moved the REST service onto a different Jakarta baseline.

The plugin isn't misbehaving; it's doing exactly what it was told, because
nothing told it otherwise. There's no `rulesUri` and no `ignoredVersions`
here, so "latest" means the newest thing in the repository, pre-release
artifacts included. Two habits fall out of that. First, treat this REST
pom's dependency versions as **locked** — a milestone bump changes
`nvx.rumi.version` and nothing else, so the commit is a one-line diff.
Second, and more general: never let a tool that rewrites your build files
commit unreviewed. Read the full `git diff` before staging, every time.
The five reverted lines cost thirty seconds to spot in a diff and would
have cost an afternoon to spot in a stack trace.

*(The plugin is now configured so it can't reach those five properties at
all — see the next entry, which arrived by the opposite door.)*

### The version bump that succeeded at doing nothing

Cutting 4.0.640 (August 2026, App Builder 1.0.20). Same command as last
time, `mvn versions:update-properties`, and this time the diff was clean.
Suspiciously clean. `nvx.rumi.version` in the root `pom.xml` still read
**4.0.637** — the *previous* milestone. The plugin had considered the
property and walked past it. `BUILD SUCCESS`, exit code 0, and — this is
the part worth sitting with — not one line anywhere in the log mentioning
the property it had declined to touch. Had nobody read the diff by hand,
App Builder 1.0.20 would have shipped pinned to the milestone before the
one it advertised.

The mechanism is mundane once you see it. `versions-maven-plugin` links a
property to a dependency by looking for a dependency that *uses* it —
within a single project. `nvx.rumi.version` is declared in the root POM,
but the only dependency that consumes it, `com.neeve:nvx-rumi`, lives down
in `nvx-rumi-appbuilder-rest`. Run at the aggregator, the plugin found a
property with nothing attached to it, shrugged, and moved on. It wasn't
confused and it didn't fail; the link it needed simply didn't exist inside
any one module's four walls. The fix (commit `18c6b1c`, PR #5) is to state
the link the plugin couldn't infer — an explicit
`nvx.rumi.version` → `com.neeve:nvx-rumi` association in the root POM's
`pluginManagement`, plus
`<includeProperties>nvx.rumi.version</includeProperties>` to confine the
goal to the one property a milestone is allowed to move.

That second half is a fix for the *previous* entry, arrived at sideways.
`nvx-os-parent` pins `versions-maven-plugin` at **2.1**, which predates the
`ignoredVersions` parameter — so there is no way to tell it "not
pre-releases", which is why it kept offering jersey `4.0.0-M2` and slf4j
`2.1.0-alpha1` on consecutive milestones. Filtering by *version* was never
available to us. Filtering by *property* was, and it turns out to be the
better instrument anyway: the locked jetty/jersey/jackson/swagger/slf4j
pins are now outside the goal's reach entirely, rather than inside it and
manually reverted by whoever happened to be cutting the milestone. Verified
by resetting the pin to 4.0.637 and re-running — the parent reported
`Updated ${nvx.rumi.version} from 4.0.637 to 4.0.640`, and the two child
modules proposed nothing at all. The known cost:
`versions:display-property-updates` honours the same parameter, so it stops
reporting available jetty/jackson updates. Dependabot is the mechanism for
that visibility now, and it is what drove the RUMI-381 security bumps.

The lesson is the one the previous entry has a mirror image of. That entry
warned about a tool **over-reaching** — changing five things it had no
business changing. Nobody had thought to worry about the opposite: the tool
**under-reaching** and changing nothing, which is much harder to notice,
because a diff that's missing a line doesn't jump out the way a diff with
five extra ones does. A tool that did its job and a tool that quietly did
nothing produce byte-identical exit codes. So: **when automation's job is
to change something, verify the change happened.** Don't infer success from
the absence of an error — check for the presence of the effect. "Did the
version actually move?" now sits in the release checklist right next to
"did the push trigger a build?", and both are there for the same reason:
the failures that cost you a release are the ones that never raise their
hand.

### Half a version bump: compiled for 17, launched on 11 (RUMI-466)

RUMI-429 was a good fix with a sound argument. Scaffolded apps compiled at
`release 8` while they ran on a 17 JVM, so every API Java gained after 8
compiled nowhere and existed at runtime, and the error always landed late and
named your file. It raised `maven.compiler.release` to 17, made the README say
so, and taught the release gate to check the pom and the README agreed.

What it never checked was the premise in its own first line: *"the app runs on
a 17 JVM"*. The build side of the templates says what a scaffold compiles for;
a completely different set of files says what it launches on. Every generated
container template carried `<javaHome>${<app>.java.home::%JAVA_HOME_11%}</javaHome>`,
and the standalone distribution set `NVJRE=%JAVA_HOME_11%`. So from App Builder
1.0.26 on, every scaffold compiled to class file 61 and was launched on Java 11.
It surfaced the first time a freshly generated quickstart went through a real
agent instead of `run-in-process.sh` (which runs on whatever JDK built it):
`application main class [org.rumi.quickstart.processor.Main] is not supported by
this VM <version=11.0.31+11>`, for every service.

The gate passed because it compared two documents with each other, and both
were about compiling. Neither is what launches the app. The fix moves the
runtime defaults to `%JAVA_HOME_17%` (every Rumi worker defines it: the AWS
AMI, Civo, Hetzner's `setup_java.sh`, and the Docker worker image), and the gate
now checks the invariant that actually matters: **every runtime Java a scaffold
names is at least its compile target**, and it must name one, so the check
cannot pass by finding nothing. Run against a quickstart generated before the
fix, it flags all five Java 11 entries.

The lesson generalises past Java. A version is rarely one setting; it is a
contract between a producer and a consumer, written down in at least two
places that do not reference each other. Bump one side and every check that
reads only that side will agree with you. **When a change rests on a claim
about another part of the system ("it runs on 17"), the claim is what to test,
not the change.**

## One small greeting app, three real bugs (RUMI-520)

The tests were green. 400-odd of them, plus two release gates that scaffold an
app, build it and run it. And then somebody built a greeting app on a Sutra box
— `add_service`, a couple of messages, a handler, a web page — and three things
broke in the first twenty minutes.

None of them were subtle. All three sat in the most-travelled part of the
surface. The reason the suite never saw them is the same reason in each case:
**the tests called the SDK the way the SDK's author would, and an agent calls it
the way the documentation reads.** A fixture passes `"greeting"`. A caller
passes `"Greeting"`, because that is the name of the thing. A fixture adds a
handler with an empty body, because the body is not what is under test. A caller
adds a handler that does what handlers do, which is build a reply.

So the real finding is methodological, and it is the reason this section exists
at all: **build something end to end, then read what the builder had to work
around.** Not what it failed at — what it *worked around*, quietly, without
filing anything. That list is the bug list.

### The call that failed after it succeeded

`add_service(name="Greeting")` returned an error. The error was:

```
1 validation error for DictModel … input_value=None
```

Which is the MCP tool failing to validate *its own result*. Nothing about
services, nothing about names.

Here is the chain. `ServiceBuilder` runs the requested name through
`TokenUtils.toKebabCase` to derive the Maven module, so `Greeting` becomes
`greeting` — sensible, documented, and the reason the service listing shows
lowercase names. `ServiceIntrospector.getService` then compared
`name.equals(serviceName)`. And `Services.add()`, immediately after creating the
service, calls `getService(root, req.getName())` to build its response. So it
looked up `Greeting` in a list containing `greeting`, found nothing, returned
null; JAX-RS turned null into a **204 No Content**; and the MCP tool, declared
`-> dict`, got `None` and fell over validating it.

Every `add_service` call in the product's history with a non-kebab name did
this. The service was created correctly each time — the failure is entirely in
the report of the success. Which is the expensive kind, because the obvious
response to a failed create is to create it again, and the retry fails
identically while the app on disk quietly accumulates nothing. `GET
/v1/services/{name}` had the same miss, showing up as a 404 for a service
plainly listed two calls earlier. And an already-kebab name worked fine, so for
a while it looked intermittent, which is the worst possible first impression.

Three things worth keeping:

- **If you transform a name on the way in, accept both forms on the way out.**
  The fix matches the caller's name or its kebab form, in the **SDK**, so REST,
  MCP and the CLI all get it. Any introspector that looks up a name the builder
  normalised has this bug latent; it is a shape, not an incident.
- ⚠️ **A nullable read is a trap directly behind a write.** "Not found" is a
  reasonable 404 when a user asks about something that may not exist. It is
  never reasonable when the thing was created three lines ago — there it is a
  bug, and mapping it to an empty 204 launders the bug into a type error one
  layer up, where nobody can see what happened.
- **An error that arrives after success is worse than a plain failure.** It
  reads as a rejection, so the caller undoes work that was fine and redoes work
  that already happened. Report-building code deserves the same scepticism as
  the mutation it reports on.

### Two bugs that weren't

Also on the list from that build: `remove_service` leaves config instances
pointing at a template it deleted, and `add_config_fragment` appends instead of
replacing. Both had been reported. Both were checked against a live app, and
both are **fixed already** — `collectInstancesToRemove` covers apps, xvms and
buses, and RUMI-442 made the fragment editor replace in place, at the named
scope only, leaving the profile copies alone and returning a `reason` that says
it "replaced the existing `<app>` … it differed from the fragment supplied".

Worth writing down because a stale bug report costs almost as much as a real
bug. It is indistinguishable from a live one until someone spends the afternoon
reproducing it, and it keeps costing that afternoon until somebody records the
verification. Notes about behaviour expire; the fix does not announce itself to
the note.

### Reading the room: what a cold agent actually did

The other half of this work was the MCP surface itself, and it got its proof
from an experiment rather than an argument.

The server had just been given two things it did not have before: annotations on
every one of its 59 tools — 27 read-only, 19 write-and-idempotent, 12
destructive, and exactly one write that is honestly *not* idempotent
(`next_factory_id`, since every call reserves a fresh id) — and a single
resource, `rumi-dev://guide/web-tier`, carrying the guidance about the web tier
that would otherwise have been pasted into the Sutra and Support Agent prompts.

The annotations are derived from each tool's name rather than hand-written,
which deserves a sentence of its own: 59 hand-maintained annotation blocks is 59
chances to drift, and this surface's naming convention is already load-bearing
and already tested — a tool whose verb disagrees with its HTTP method fails a
test. Deriving from the name makes the annotation a *restatement* of something
enforced, rather than a second, unenforced copy of it. A tool the convention
does not describe gets the conservative answer, because a wrong `readOnlyHint`
is worse than no hint: it invites a client to freely call something that writes
to the user's app.

The resource was the gamble. A resource is only useful if a client goes looking
for it, and nothing makes it. So: a cold Sutra box, the agent's memory emptied,
and a request to build a web tier. The agent called `ListMcpResourcesTool`,
read the guide, and applied it — **15 calls before its first project write.**

That single data point changes the economics of everything behind it. If an
agent will enumerate resources unprompted, then **one pointer in a prompt serves
the entire resource surface**, forever, and every guide added later is free. It
is what makes RUMI-523 worth doing — ~450 tokens of server-owned prose currently
paid for on every turn of every conversation, web tier or not, in two repos that
can drift from the surface they describe. The server owns that text. It should
hand it over on request, not have it recited at the top of every conversation.

⚠️ One distinction to get right, because it is easy to get wrong and the names
sound interchangeable: **annotations are per-tool; prompts and resources are
separate server-level primitives**, listed through `prompts/list` and
`resources/list`. You cannot attach a prompt to a tool. (This server currently
has zero prompts — RUMI-524.)

### The section of the guide that did the work was the one about absence

The guide tells the agent what the REST endpoint tools cover. It also has a
short section headed **what it does not cover** — static assets, streaming,
auth filters, the browser app itself — with the instruction not to go looking
for a command.

That is the section that earned its keep. Asked for a browser page, the agent
did not spend ten calls hunting for `add_static_asset`; it wrote the page. **A
guide that lists only capabilities sends the model shopping for commands that do
not exist**, and a model shopping for a non-existent command does not conclude
it is absent — it concludes it is searching badly, and tries harder. Documenting
the edge of a surface is not an apology for the surface. It is the most
actionable thing in the document.

And then the agent did something better than the guide told it to. The guide
says to add a static-content registration to `HttpServer.java`. The agent served
the page from a JAX-RS resource at `@Path("/")` and left `HttpServer.java`
**byte-identical** — which is the better shape, because the standing hazard with
that file is that rewriting it loses the engine wiring and reintroduces a
`127.0.0.1` bind, making the app unreachable through a preview with a 502. The
agent's route removes the hazard instead of warning about it. RUMI-526 moves the
guide to recommending it.

Guidance you wrote gets read by someone with no stake in your assumptions. Worth
watching what they do with it, because sometimes the advice is the thing that
needs fixing.

### The app that only worked from where you created it (RUMI-531)

`rumi quickstart app` defaults its target to `.`, and App Builder wrote that
`"."` into the app's `.rumi` file exactly as typed. Every later call read the
file back and rebuilt the app's location from it, resolving `.` against
whatever directory the caller happened to be standing in. So the app worked
perfectly from the folder you created it in, and from nowhere else.
`cd my-app/rumi-quickstart && rumi dev service add probe -a "$PWD"` failed with
`.../my-app/rumi-quickstart/my-app/rumi-quickstart is not a valid Rumi
application root`: the location doubled, because the caller had already walked
into the app. The read-only commands kept working, which is what hid it. They
list what is in the folder they were handed and never ask the record where
that folder is.

Making the stored value absolute fixes new apps and nothing else. An app that
is moved, cloned onto another machine or has its folder renamed carries a
perfectly absolute path to somewhere it no longer is. The real mistake was
asking the record where the app lives when the caller had just told us: you
cannot read `.rumi` without already knowing which folder it is in. `AppParams.read`
now remembers the root it was read from, and that root *is* the app's location.
The stored `appDir` is still written, absolute now, but nothing in App Builder
trusts it any more.

The pattern is worth recognising elsewhere. **A record that stores its own
location is a cache, and it goes stale the moment anyone runs `mv`.** When the
location is already in your hand, because it is how you found the record,
that is the authority. The defect was found by the CLI developer, proving
something unrelated in a clean-room run, which is the usual way: a path that
only fails from somewhere other than where the author stands is invisible to
the author.

### The question with no right answer (RUMI-534)

`create_app` required a `rumi_version` and gave no hint what to put there. A
person would ask a colleague. A clean-room agent went searching the docs, found
a version number in an old example, and scaffolded against Rumi 4.0.4. That app
would have compiled against a Rumi from years ago, while every template was
written and gated against the current milestone.

The App Builder already knew the right answer: it was built against one Rumi
version, and both release gates prove the templates on exactly that version.
RUMI-443 had made the Management version default to the build's own pin for the
same reason. The Rumi version now does too, read from the same `BuildVersions`
resource, and the tool description says so in so many words: leave it unset,
and don't go looking.

The lesson is about required parameters. **A required argument the caller cannot
know is not a safety measure, it is an invitation to guess.** When the system
already holds a better answer than any caller could invent, make that the
default and say where it came from.

### A README you could not paste (RUMI-535)

The generated README showed every command with `-a .`, and the `rumi` CLI
refuses a relative app root with "must be an absolute path". So the first
command a new user pasted failed, from the right folder, exactly as written.
Readers also put the module folder (`demo-demo-web`) where the short service
name (`web`) belongs, because the README said "the service names you chose" and
never said where to find them.

The fix is boring: `-a "$PWD"`, and point at `rumi dev service list`, whose
`NAME` column is the name every other command takes. The lesson isn't. **Docs
that contain commands are code, and deserve a test.** `SampleFreeScaffoldTest`
now checks every `rumi dev` command the README shows, in either scaffold mode,
names the app root as `-a "$PWD"`. It is a text check, not a run: review found
two `get` commands with no `-a` at all, which a check for the literal `-a .`
would never have seen.

### Code that works is not the same as code we should generate (RUMI-533)

Our sample handlers fetched state like this:

```java
final Repository repository = _engine.<Repository>getApplicationState(request);
```

It compiles, it runs and it passed every gate. It is also not how a Rumi handler
is meant to read state. A state-replication handler can declare the state as a
second parameter, `onEcho(final EchoRequest request, final Repository repository)`,
and Rumi hands it over. Nothing caught this, because nothing was broken. A
clean-room docs run noticed the generated code didn't match the docs, and Girish
made the call. The lesson isn't really about Rumi: **a scaffolder teaches.** Every
generated handler becomes the example the next developer, or the next agent,
copies. "It works" is the floor for generated code, not the bar.

The fix had to reach further than the templates. `add_handler` fixes a
handler's signature when it writes it, and `update_handler` deliberately
replaces only the body, so an agent that got the one-parameter form had no tool
that could correct it. The editor now reads two facts off the class, the
`@AppHAPolicy` and what `createState` returns, and writes the second parameter
when both say state replication.

Then a small change broke something out of sight: `HandlerIntrospector` took a
handler's message from its *only* parameter, and gave up on any method with two.
Every handler the new editor wrote would have been listed with no message type.
Worse, the check that stops you removing a message a handler still takes would
quietly have stopped seeing them. When you change the shape of something you
generate, find everything that *reads* that shape.

### A default is a decision you make for everyone (RUMI-532)

The REST service was configured to listen on `0.0.0.0`, every network
interface. Nobody chose that for a reason. It was the value in the template
the service was modelled on, and it never got a second look, because the
service worked and every caller talked to it on `127.0.0.1` anyway.

That was also the argument for changing it. Before flipping a default you have
to know who depends on the old one, so the first step was finding every
caller: the Dev MCP's default URL, both installers, and the Sutra and Support
agent installers. All of them use loopback. A local tool now listens on loopback, and the Rumi acceptor that the stop
command connects to does too.

Two habits made the change safe. The default is checked where it is
*declared*: `config.xml` and the code fallback, which had to agree and
previously could drift apart unnoticed. And it is checked where it *takes
effect*: the install smoke reads the sockets of the really installed REST and MCP processes,
then proves `xvm.sh stop` still reaches the process over the loopback-only
acceptor before cleanup's `pkill` could hide a hang. A test that only reads
configuration would have passed on a service that could no longer be stopped.

### The fix that was right in the wrong module (RUMI-581)

RUMI-569 fixed a Jackson version with known advisories. The webservice template
imported Jackson's BOM, the webservice module's dependency tree showed 2.18.11,
and every check passed. Two releases later Sutra's developer scaffolded a fresh
app, ran the same dependency tree on the **-system** module, and found 2.15.3.

The -system module is the one that matters. It is what the XAR is built from,
and what the in-process runner puts on its classpath: it *is* the running app.
It depends on the webservice, but Maven resolves each module's versions with
that module's own `dependencyManagement`, so a BOM imported in the webservice's
pom manages the webservice and nothing downstream of it. It's a parking permit
that's valid in one garage: the car that actually parks elsewhere gets ticketed.

Why did the release gate stay green? Its app's first-listed agent service
declared `jackson-databind` directly, and Maven takes the nearest declaration.
The gate's app got the right version through a dependency nobody had looked at.

The fix moves the pin to the app's parent pom, first in its
`dependencyManagement`, so every module (the Rumi kernel's included) resolves
one version. Apps generated earlier get the import when a webservice or an
agent is added to them. And the gate now checks where the version takes effect
rather than where it is declared: every module's dependency tree, the jars inside
the XAR, and an app whose only service is a webservice, the case that failed.

Moving the kernel's Jackson ahead of Rumi core's own upgrade was a real decision,
so it was measured rather than assumed. A probe message with an enum, an embedded
entity, arrays and binary data writes byte-identical JSON on the kernel's
2.12.7.1, on 2.15.3 and on 2.18.11, and a 16 MB binary field reads back on both
ends. Building that probe also turned up an unrelated bug: App Builder's model
validator didn't know enum types, so it refused a field typed with one (RUMI-582, since fixed: see "The type the validator had never heard of").
