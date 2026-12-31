# CLAUDE.md

This file provides guidance to Claude Code when working in this repository.

## Project Overview

The **Rumi App Builder** is the library + service + MCP surface for
scaffolding and incrementally building Rumi applications (Rumi is an N5
product). Three sibling modules at the repository root, each a thin
layer on the one beneath it:

| Module | Language | Role |
|---|---|---|
| `nvx-rumi-appbuilder-sdk/` | Java | The library. All scaffolder logic lives here — `ApplicationBuilder`, `ServiceBuilder`, `ConfigInjector`, etc. Consumed directly by `nvx-rumi-cli` (no runtime dependency on the REST service). |
| `nvx-rumi-appbuilder-rest/` | Java | A canonical Rumi REST service (Mgmt-Agent-style lifecycle, Datafye-API-REST-style resource classes) that wraps the SDK and exposes every scaffolder operation as a REST endpoint. Consumed by Sutra, the Rumi Support Agent, CI jobs, and anything else that wants app-building via HTTP. |
| `nvx-rumi-appbuilder-mcp/` | Python | A Model Context Protocol server that wraps the REST service. Each MCP tool is a typed call to one REST endpoint, with a single deliberate exception: `tool_usage_report` (RUMI-415) reports on tool adoption from counters held in this process, because what is worth counting is which *tool* was reached for and REST sees only endpoints. It is named in `LOCAL_ONLY_TOOLS` in the coverage tests; a second such tool needs the same justification. Consumed by external coding assistants (Claude Code, Cursor, etc.) and optionally by agents that prefer the MCP interface for tool-call visibility. |

## Scope

**In scope — strictly app-building "do" operations.** Scaffold apps, add
and remove services, handlers, message types, state entities, config
fragments. Inspect what's there. **Compile what's there and return a verdict**
(RUMI-416) — see the process rule below.

**Out of scope — explicitly.**
- Learning about Rumi (docs, API reference, schema lookup). Served by
  docs-on-disk + the GitBook-hosted Rumi Docs MCP server.
- Environment lifecycle, cloud provisioning, analytics tooling — all of
  which stay in the `rumi` CLI.
- **Owning a long-lived process.** Running an app, holding a port, tailing
  logs, writing keep-warm markers, restarting a preview: all of it belongs to
  the consumer's own harness, never here.

### ⚠️ The process rule, and why it moved (RUMI-416)

This list used to read "**Package / build orchestration — consumers run `mvn`
directly**", which ruled out a build call outright. That line was replaced
deliberately on 2026-10-28, because it drew the boundary in the wrong place: it
separated *build* from *not-build*, when the distinction that actually matters
is **transient versus long-lived**.

- A **transient** process — one this service starts, waits for, and reaps within
  the call — is in scope. A compile is the example.
- A **long-lived** one is not, and that is the hard line. The moment something
  here owns a port, a log file or a liveness marker, two components believe they
  own the same running app. That is not hypothetical: it is the split DAT-221 had
  to untangle on the Datafye side, and the warm-signal ownership SUT-74 had to
  repair on Sutra's.

The argument for moving it is **attribution**, not convenience. `javac` reports
`OrderProcessor.java:84`; only this service knows that line came from a field
added to the `Order` state entity, because it wrote the file. That mapping exists
nowhere else in the stack, so without it every caller reverse-engineers it from a
log, every time. "Wrap `mvn` and hand back its output" was never worth the
boundary change and still is not — scaffolding a `run-in-process.sh` into the
generated app (RUMI-426) is the right answer whenever the caller just needs to
run something, and it keeps execution on the caller's side of the line.

## Consumer story

| Consumer | Path | Why |
|---|---|---|
| `rumi` CLI | SDK (direct Maven dependency) | CLI stands alone — no runtime requirement on the REST service. |
| Sutra / Rumi Support Agent | REST (direct) or MCP | Both are localhost-local on the sandbox. REST for simpler Python code; MCP for better tool-call visibility in the Claude Agent SDK UI. Agents typically use MCP. |
| External coding assistants (Claude Code, Cursor) | MCP | Native to these tools. |
| Scripts, CI, IDE plugins, anything non-MCP | REST | No MCP client machinery needed. |

## Tech Stack

- **SDK**: Java 11+ (builds with Java 17). Dependencies: ClassGraph, Gson.
- **REST service**: Java, canonical Rumi REST stack — Rumi-managed
  lifecycle (provision/deploy/configure/launch), HK2 DI, AepEngine
  accessible to resource classes for stateful ops or outbound publishing.
  Resource class structure modelled on `datafye-api-rest`.
- **MCP**: Python 3.11+, official MCP SDK. Hand-written or
  auto-generated from the REST service's OpenAPI spec (TBD).
  **`mcp` is pinned `>=1.10,<2`** in `nvx-rumi-appbuilder-mcp/pyproject.toml`:
  `mcp 2.0.0` removed `mcp.server.fastmcp` (the FastMCP entrypoint `server.py`
  imports) and `<=1.9.x` has an older `Tool.from_function` that crashes on
  union/`Optional` tool params. The prior unbounded `mcp>=1.4.0` let AMI bakes
  resolve `mcp 2.0.0`, crash-looping the Dev MCP on every baked agent box.
  `httpx`/`pydantic` are likewise capped (`<1`/`<3`).

## Project Structure

```
nvx-rumi-appbuilder/
├── pom.xml                         # Parent + aggregator for the two Java modules
├── CLAUDE.md / PROJECT.md / LICENSE
├── nvx-rumi-appbuilder-sdk/        # Java library (the original appbuilder)
│   ├── pom.xml
│   └── src/
├── nvx-rumi-appbuilder-rest/       # Java REST service (canonical Rumi stack)
│   ├── pom.xml
│   └── src/
└── nvx-rumi-appbuilder-mcp/        # Python MCP wrapper
    ├── pyproject.toml              # Not in the Maven reactor
    └── src/
```

The root `pom.xml` is both **aggregator** (its `<modules>` list is
`nvx-rumi-appbuilder-sdk` and, once it lands, `nvx-rumi-appbuilder-rest`)
and **parent** (the two Java modules inherit from it). The Python MCP
module has its own `pyproject.toml` and is not a Maven module.

## Build

```bash
# Build both Java modules (SDK and, when it lands, REST service)
mvn clean install

# Build only the SDK
mvn -pl nvx-rumi-appbuilder-sdk -am clean install

# Python MCP has its own build
cd nvx-rumi-appbuilder-mcp
pip install -e .
```

### Release / distribution

The full release is orchestrated by `ci/release.sh <downloads_root>` —
it builds the REST per-arch tarballs, the MCP wheel-in-tarball, and the
combined bundle, then publishes each by copying into the build agent's
local downloads tree (`${DOWNLOADS_ROOT}/rumi/appbuilder{,-rest,-mcp}/`)
and flipping a `latest` symlink. There is **no `aws s3 cp`** — it's the
same local-copy mechanism every other N5/Rumi/Datafye installer uses.

The release runs **inside a build-toolchain container** (`ci/Dockerfile`:
`python:3.11-bookworm` + OpenJDK 17 + Maven + the PEP 517 `build`
frontend), so a TeamCity agent needs only Docker. `ci/release-in-docker.sh`
is the local/manual convenience wrapper. `RELEASE_ARCHES` defaults to
**`linux-x86-64 osx-x86-64`** (x86 only — no arm build machine, and the
arm sandbox bases aren't published). See `ci/README.md` for the full
TeamCity build config and published-artifact layout.

Maven repositories (`<repositories>` and `<pluginRepositories>`) point at
`https://nexus.n5corp.com/repository/maven-public/`. This must be **https**:
the release builds inside a Maven 3.9 container whose default
http-blocker (Maven 3.8.1+) refuses plain-http repos. Parent of the App
Builder parent POM is `com.neeve:nvx-os-parent:1.1.6`.

## Conventions

- **Maven group**: `com.neeve` throughout.
- **Parent POM**: `com.neeve:nvx-os-parent:1.1.6` directly, not an
  inherited higher-level POM.
- **Sub-module naming**: `nvx-rumi-appbuilder-<role>` (e.g. `-sdk`,
  `-rest`, `-mcp`).
- **Language-mixed reactor**: the Python MCP sub-module has its own
  `pyproject.toml` and sits alongside the Maven children; it is not
  listed in the parent POM's `<modules>`.

## Model validation (RUMI-376/377/378/379)

- **Schemas are not checked in.** `x-ddl.xsd`, `x-adml.xsd` and `x-asml.xsd` are
  unpacked at `generate-resources` from the `nvx-rumi-ddl` / `nvx-rumi-adm` /
  `nvx-rumi-client` artifacts matching `${nvx.rumi.version}`. Load them through
  `Schemas`; never add a copy back to `src/main/resources/schemas`.
- **Every model write goes through `ModelWriter.saveValidated`**, which
  validates first and writes only if valid, so a rejected edit leaves the file
  untouched. A new model editor must use it rather than calling
  `XmlDomUtils.saveXmlDocument` directly. Dry runs validate too.
- **Validation is two layers.** The schema does *not* catch the ADML rules —
  `field/@type` is `xs:string` and XSD does no cross-referencing, so
  `type="long"`, a non-`asEmbedded` entity used as a field type, and an
  undefined type all pass. `ModelValidator`'s semantic layer covers those, and
  is conservative: it stays silent when an `<import>` could not be read.
  Its type inventory is entities, messages, collections **and enums**
  (`<enumerations>/<enum>`, local and imported; RUMI-582). Before that, a field
  typed with an enum the model declared was refused as undefined. A new ADML type
  kind has to be added to `collectTypes` **and** `collectImportedTypes`, or every
  field of that kind is refused.
- **`ModelValidationException` extends `IllegalStateException`**, which is what
  gives it the REST layer's 422 mapping. Do not change that hierarchy.
- **A new mutating operation needs a test in `MutatingOperationValidityTest`.**
  `MutatingOperationCoverageTest` derives the operation set by scanning for
  public static methods returning `ChangeSet` **or `BatchResult`**, and fails the
  build otherwise. ⚠️ The scan keys on the *return type*, so an operation that
  returns something else is invisible to it — `ModelBatch.apply` (RUMI-412) was,
  until `BatchResult` was added to the scan. A new result type needs adding there
  or the guard silently stops covering the thing it exists to cover.
- **A new REST resource must be registered in `Main.ResourceConfig`.** Registration
  is explicit rather than a package scan, so a resource class that is written but
  not registered serves 404 with no error anywhere. `ResourceRegistrationTest`
  compares the `@Path` classes on disk against what the config registers.
- **A new MCP tool needs adding to `EXPECTED_TOOLS`**, and a new *verb* prefix needs
  adding to `test_mutating_tools_use_a_mutating_http_method`. Both lists are
  hand-maintained and both have gone stale: `update_` (RUMI-411) and `apply_`
  (RUMI-412) each arrived with the guard blind to them.
- ⚠️ **ADML has no `key` attribute on a field — it is `isKey`.** The SDK passes
  `FieldDef` attributes through verbatim, so a wrong name reaches the model and
  fails at codegen.
- **Reserved field names live in `ReservedNames` and are PINNED to the milestone**
  (RUMI-387). A generated type extends `RogNode` → `MessageViewImpl`, which
  between them declare ~70 `final public` no-arg getters; a field named
  `message`, `messageKey`, `createTs`, `parent` or `metadata` generates a getter
  that cannot override one. **Re-derive the list on a milestone bump** — the
  grep is in the class javadoc. Only **no-arg** getters count: `getTag(int)` and
  `setTag(int, Object)` take arguments, so a field named `tag` produces legal
  overloads and is NOT reserved, despite folklore to the contrary.
- ⚠️ **`ReservedNames` has TWO sources, and the second one is invisible to the
  inherited-getter grep** (RUMI-520). Every generated `Pojo` also carries a
  lifecycle bitmask whose private `setX`/`isX`/`clearX` accessors are generated
  **into** the class, so a derivation that reads only `RogNode` and
  `MessageViewImpl` never sees them: `created`, `pooled`, `private`, `wasRun`,
  `wasSet`, `onlyPojos` (`FLG_CREATED FLG_POOLED FLG_PRIVATE FLG_WASRUN
  FLG_WASSET FLG_ONLY_POJOS` at 4.0.667). `created` is the one that bites —
  `createTs` was already covered while `created` was not, and `created` is the
  obvious name both for a timestamp and for the did-this-create-a-record flag on
  an upsert response. The two sets are kept **separate** so a refusal can name
  the right one: `ReservedNames.collisionSourceOf(name)` returns the clause to
  quote, and blaming an inherited final method for a generated flag accessor
  sends the author to read the wrong file. Re-derive the flag names on a
  milestone bump too:
  ```bash
  grep -oE 'FLG_[A-Z_]+' <module>/target/generated-sources/rumi/adm/**/*.java | sort -u
  ```
- ⚠️ **A rejection from the validator is trustworthy; an acceptance is not.** It
  knows about name collisions, not about everything the ADM generator can
  refuse. **Compile after a model change, before writing the Java that depends
  on it** — otherwise the model's defect surfaces as a javac error in the
  handler you just wrote.
- **An api.xml operation is validated against the model the api.xml NAMES**
  (RUMI-393), read from its `<messages modelFile>` — never assumed to be ROE,
  since the file is the user's and can point anywhere. It resolves that path
  against *every* module's `src/main/models`, because the shared ROE model lives
  in a different Maven module (at build time the generator finds it on the
  classpath, where module boundaries are already flattened). Imports are
  deliberately NOT followed: `AsmModel.resolveMessage` does a local lookup, so
  a validator that accepted more than the generator resolves would let the bad
  edit through. **Mirror the generator** — broader lets a bad edit through,
  narrower rejects a legitimate one.
- ⚠️ **Do not declare `maven-enforcer-plugin` in a module's `<plugins>`.** That
  activates `nvx-os-parent`'s release-only `enforce-no-snapshots` execution and
  fails every SNAPSHOT build.

## Where an app is (RUMI-531)

- **An app is wherever it was found.** `AppParams.read(appRoot)` records the root it was handed,
  and `getAppRoot()` / `getAppDir()` return that root and its parent. Never rebuild the location
  from the `appDir` stored in `.rumi`: it is what the creator typed (the CLI quickstart default is
  `"."`) or where the app used to be before it was moved, cloned or renamed. Resolving it again
  makes every write depend on the caller's working directory.
- `.rumi` still records `appDir`, absolute and normalised for apps created since RUMI-531. Apps
  created earlier keep whatever was typed (often `"."`), because reading never rewrites the file.
  So the stored value is informational only, never a location to resolve: `read()` also overwrites
  the `AppDir` token with the real parent. `AppLocationTest` pins this.

## Sample-free scaffolds (RUMI-382)

- **Two modes from one template tree.** Templates mark their demo regions inline
  with `// @sample-begin` / `// @sample-end` (and `<!-- ... -->` in XML);
  `// @bare-begin` / `// @bare-end` is the mirror, for content that appears only
  in the sample-free mode. `SampleMarkers.resolve` drops whichever side the
  caller did not ask for. **Never add a parallel "bare" template tree** — the two
  would drift, which is the failure this design exists to prevent.
- **Markers are only honoured under `templates/<tool>/app/` and
  `templates/<tool>/service/`**, the two trees `TemplateProcessor.applyTemplate`
  materializes. `ConfigInjector`, `ScriptInjector` and `ConnectorEditor` render
  the other trees and know nothing about the mode; worse, `ServiceRemover`
  re-renders script snippets to work out what to delete, so a marker there would
  let a service be scaffolded in one mode and un-scaffolded as the other.
  `SampleMarkerBalanceTest` enforces this, along with marker balance.
- **Defaults differ per layer, deliberately.** SDK and REST default to
  samples-**on**, so the `rumi` CLI and existing REST callers are unchanged. The
  **MCP tools default to bare** — that is the agent-facing surface, and the whole
  point is that an agent should not have to delete demo code first.
- **The mode is a property of the app.** It is recorded in `.rumi` at creation
  and `ServiceParams` inherits it, so services added later stay consistent.
  ⚠️ **Inheritance needs the caller to send null** (RUMI-608). The MCP
  `add_service` defaulted `include_samples` to `False` and always sent it, which
  overrode the app's choice: a service added to a samples app came bare, and the
  quickstart's endpoint then named an `EchoRequest` that did not exist. It now
  defaults to `None`. Only `create_app` has a per-layer default; a service-level
  `False`/`True` is an explicit departure from the app. The CLI already sent null
  (`false` only with `--no-samples`). `verify-mcp-end-to-end.sh` checks both.
  ⚠️ `AppParams.includeSamples` is a nullable `Boolean`, not a primitive: Gson
  leaves an absent key as `false` on a primitive, which would silently flip every
  pre-existing app to bare. Null means "not recorded" and reads as true.
- ⚠️ **Generated `Main.java` imports single types, not packages** (RUMI-389), so
  a sample-only type's import sits inside the `@sample-begin` region with the
  code that uses it. The wildcard imports it replaced made a name defined in two
  models ambiguous. The load-bearing consequence: `JavaSourceEditor.addHandler`
  now has to **add the import for the message it handles**, resolving the
  namespace from the model that declares it (service model, then ROE) — the
  wildcards used to cover that for free. A type no model declares gets no
  import rather than a guessed one.
- ⚠️ **The handled message was not the only type the body names** (RUMI-520).
  Importing just the handler's parameter left the *response* type unimported, and
  a request handler almost always builds one — so the generated `Main.java` named
  a type it had not imported and would not compile. `add_handler` had no
  `imports` parameter either, unlike `add_rest_endpoint`, so there was no way to
  supply it from the call. Now `addHandler` **resolves the model types the body
  names from the models and imports them**, and takes an `imports` list for types
  outside the models (a `java.util` collection, say). Same rule as above: a name
  that resolves to no model is **skipped, never guessed**. The 7-arg overload is
  the one with `imports`; the 6-arg form is preserved for existing callers, and
  the field is wired through `AddHandlerRequest`, `Handlers.add()` and the MCP
  tool.
- ⚠️ **`addHandler` writes the caller's body as given, comments included** (RUMI-715). `LexicalPreservingPrinter`
  prints a method built in code WITHOUT any of its comments, so from the start every comment in an `add_handler`
  body was dropped, and so was the guidance RequestReplyEditor writes into each generated reply and timeout handler
  (every app of 1.0.36 and 1.0.37 got empty `if` blocks). The method is now built around a one-off placeholder
  statement and, after printing, `spliceBody` replaces that line with the caller's text, indented as the placeholder
  was; the text is parsed first, so a bad body is still caught. `update_handler` always spliced text and was
  unaffected. ⚠️ Parse a body as `"{" + body + "\n}"`: with `"}"` a body ending in a line comment put the brace
  inside the comment and did not parse.
- ⚠️ **A state-replication handler receives its state; it never fetches it** (RUMI-533).
  Rumi passes an SR service's state root to a handler as an optional second parameter,
  `onX(final X message, final Repository repository)`, and that is the only form we generate
  or teach. **Never generate `_engine.<Repository>getApplicationState(message)`**: it works,
  but it is not how a Rumi handler reads state (Girish, 2026-12-01). `addHandler` adds the
  parameter when the `@AppHAPolicy` **value expression** names `StateReplication` (not a text
  match: a comment saying it must not count) and the `@AppStateFactoryAccessor` method's
  factory has a `createState`, typed as what that returns; anything else (driver, connector,
  event-sourced, hand-written) gets `message` only. Both are read off the class, never
  assumed from the service type. A body that declares `repository` or calls
  `getApplicationState` is **refused** for such a handler, naming the fix: old-style bodies
  live in agents' memories and would otherwise fail javac minutes later. The sample handlers
  use the same form. The processor still injects `AepEngine`, for what a body needs beyond its
  parameters (scheduling a message); removing it broke such bodies (review of #36).
  ⚠️ `HandlerIntrospector` reads the message from one parameter, or the first of two when
  the second is the state root: when it required exactly one, every two-parameter handler
  was listed without a type, and the check that refuses to remove a message a handler still
  takes could not see it. `HandlerStateParameterTest` pins all of this.
- **Bare keeps the wiring and the javadoc**, and drops only compilable sample
  artifacts. The webservice keeps a `/health` endpoint on purpose — a JAX-RS
  resource stripped to zero resource methods is not a shape worth shipping, and
  it gives `BareWebserviceTest` something to prove.
- `ci/verify-generated-app.sh` builds and runs **both** modes. `MODES="bare"`
  narrows it for local iteration; the release always runs both.
- ⚠️ **Values read out of Maven must be colour-proofed** (RUMI-384). `mvn -q
  -DforceStdout help:evaluate` appends ANSI codes when stdout is a TTY, which it
  is under TeamCity's Docker wrapper and is not when you pipe it locally. A
  contaminated `nvx.rumi.version` gets stamped into the generated app's POM and
  every dependency 404s at `4.0.637<ESC>[0m`. The capture disables colour, strips
  escapes, and validates the shape — keep all three if you touch it, and test
  with a TTY (`script -q /dev/null …`), not just a pipe.
- ⚠️ **The same goes for any grep over Maven's output** (RUMI-464). The RUMI-457
  check that `RestEndpointTest` ran read a coloured log, where the result line is
  `Tests run: <ESC>[0;1;32m1<ESC>[m, …` and the class name is wrapped in bold, so a
  **passing** test failed the gate and blocked the 1.0.26 release. It runs only in
  `release.sh`, never in the snapshot build, so nothing caught it before a release.
  The script now exports `MAVEN_ARGS="-B -Dstyle.color=never"` once, which covers
  every `mvn` it starts, including the generated `run-in-process.sh` (a per-call
  flag is what RUMI-457 forgot after RUMI-384). Every reader of Maven output also
  goes through the one `strip_ansi` helper; a new grep over a Maven log must too,
  and one that passes on *no* match (the Jersey check) needs it most, since an
  escape inside the text it looks for makes it pass silently. Two traps when you check this:
  TeamCity's *downloadable* build log replaces ESC with a space, so it is not the
  bytes the gate saw; and under `set -o pipefail`, `sed … | grep -q` can fail on a
  match (grep exits early, sed takes SIGPIPE), so feed grep by process substitution.

## Event sourcing (RUMI-597)

A processor or webservice can be **event-sourced** (`haModel` `EVENT_SOURCING`; an agent cannot). The templates
are `service/{processor,webservice}/es` and `config/{processor,webservice}/es`. Before RUMI-597 the enum value
existed (since 2025-04) but no `es` template ever did, so choosing it failed inside the SDK with a 500 while every
surface advertised it. Girish chose (2026-12-18) to build it, because the quickstart and getting-started tutorials
need it.

- **State is plain Java**, the fields of `Main.java`. There is no `state.xml`, no state factory, no
  `StateFactory` in config and no state-model code generation in the pom; handlers take the message only
  (`stateTypeForHandlers` already gave a non-`StateReplication` class one parameter). Rumi replicates and logs the
  INBOUND messages, so a backup runs the same handlers on the same messages. The template javadoc states the
  determinism rules (no clock but `getEngineTime()`, no random, no I/O, engine thread only); keep them there.
- ⚠️ **An event-sourced processor has no `state.xml`, which is what used to mark a processor.**
  `AppIntrospector.resolveServiceType` now also takes a `Main.java` with an `@AppHAPolicy` as a processor (drivers
  and connectors carry none), so without it the service was listed as a DRIVER. `JavaSourceEditor.haPolicyOf`
  reads the annotation, falling back to a text match when the file does not parse, so a syntax error mid-edit
  does not change a service's type. `ServiceInfo.getHaModel()` (REST/MCP `haModel`, absent for a driver or a
  connector) reports it.
- **State-model edits are refused, naming where the state lives** (`refuseStateModelIfEventSourced`, a 400),
  instead of "state.xml not found ... (is this a processor service?)" for a service that is one. Only for a
  service that exists: any other name keeps its old error.
- ⚠️ **No `<compaction>` in the `es` config.** An event-sourced log IS the state (the inbound messages), and
  event-sourced transaction logs are not compacted (Girish, 2026-12-21). Do not copy it back from `sr`.
- Gate: `verify-generated-app.sh` builds a third app (`Build ... event-sourcing`) in both modes, a clustered
  `ledger` and a `gateway`, and runs `EventSourcingTest` in its own JVM: a builder-added operation, handler and
  client over HTTP; with samples both echoes, then the BACKUP's own `_echoCount` must equal the primary's, which
  only replaying the replicated messages produces.

## ⚠️ A lookup must accept the name the CALLER used (RUMI-520)

`ServiceBuilder` derives a service's Maven module through
`TokenUtils.toKebabCase`, so a service added as `Greeting` is **listed** as
`greeting`. `ServiceIntrospector.getService` matched `name.equals(serviceName)`,
so a lookup on the name the caller had just supplied found nothing.

That is not a cosmetic miss, because `Services.add()` does exactly that lookup
immediately after creating the service. The chain:

```
add_service(name="Greeting")
  → service created on disk, as module "greeting"
  → Services.add() returns getService(root, "Greeting") → null
  → JAX-RS maps null to 204 with an empty body
  → MCP tool (declared `-> dict`) fails validating its own result:
      1 validation error for DictModel … input_value=None
```

**Every `add_service` call failed after succeeding** — the worst shape, because
the natural response is to retry and the retry fails identically. `GET
/v1/services/{name}` had the same miss, as a 404 for a service plainly present
in the listing. An already-kebab name did not reproduce it, which made it read
as intermittent.

Two rules fall out, both wider than this one method:

- **Match the caller's name OR its derived form**, and fix it in the **SDK** so
  REST, MCP and the CLI all benefit. Any introspector that looks up a name the
  builder transformed on the way in has this bug latent.
- ⚠️ **A read that can return null is a trap directly after a write.** JAX-RS
  turns null into a **204 with no body**, and every MCP tool here is declared
  `-> dict`, so an empty body becomes a validation error inside the tool rather
  than a clean failure. A write endpoint that reads back its own result must
  treat "not found" as a bug, not as a 404 to pass along.

**Already handled — do not re-report these two.** Verified live on a generated
app: `remove_service` *does* remove the config instances that reference the
removed template (`collectInstancesToRemove` covers apps, xvms and buses), and
`add_config_fragment` *does* replace in place rather than appending (RUMI-442) —
it returns a `reason` saying it "replaced the existing `<app>` … it differed from
the fragment supplied", and it replaces only at the named scope, leaving the
profile copies alone.

## REST endpoints and service clients (RUMI-457)

Two separate operations, deliberately:

- **`add_rest_endpoint` / `update_rest_endpoint`** (`RestEndpointEditor`) take the endpoint's **body as
  Java code**, the way `add_handler` does: the editor writes the JAX-RS method around it (path params as
  `@PathParam String`, `UriInfo uri`, `String body` for POST/PUT/PATCH, returns `Response`) and the caller
  decides what it does. `get_rest_endpoint` hands the body back verbatim.
- **`add_service_client`** (`ServiceClientEditor`) is the **explicit prerequisite** for a body that does
  request-reply with ANOTHER service: client class, Maven dependency, client bus and client config. Calling
  the webservice's own engine (`injectRequestAndWaitForReply`) needs no client, and a one-way message needs
  only the shared model. A body naming `<Service>Client` before its client exists is refused, naming the
  step: client names are predictable, so it is a text check, and RUMI-416's compile catches the rest.

The quickstart (RUMI-459) uses both: a webservice starts with `/health` only, and a **sample**
processor carries an `echo` api.xml operation whose `<Service>EchoRequest/Response` live in the
**shared ROE model**. Because that model is shared, `ServiceBuilder` refuses a sample processor whose
echo names are already taken (adding a message is a noop on an existing name), and `ServiceRemover`
removes the two messages only while no file outside the processor's module uses them.

`list_service_clients` takes `webservice`, `service`, or both. `service` alone is the reverse lookup
(`listClientsOf`, `GET /v1/service-clients?service=`): who calls it. Its own root resource,
`ServiceCallers`, because the webservices are what it finds, not what it is given. With neither, the
REST service refuses it, not the MCP layer: `test_tool_coverage` requires every tool to reach REST.

Rules that fail silently if broken:

- ⚠️ **The client is keyed with the target's ENGINE name, `<service>-<partition>` (`demo-orders-1`),
  read from the `<app template="...-template">` instance in config.xml** (`ServiceClientEditor.engineName`).
  The client sends on the `requests` channel keyed with the name it is given; the engine subscribes
  with its own. The bare service name times out with **nothing logged on either side**. This was a
  customer's failure, reproduced on a generated app (RUMI-458). The client bus is
  `<engine>_client_bus` for the same reason.
- **A partitioned target is refused**, not called on partition 1: one client calls one engine.
- **A client bus the developer already declared is used AS DECLARED** (verified on a hand-wired
  customer app): its own descriptor expression and, if the bus pins a `requests` `<key>`, a
  `requestsChannelKey` of that key. Such a bus is never removed.
- **What removal takes is only what the editor added**: the dependency carries a marker comment, the
  client config sits under its own client name `<web>-rest`, and the generated descriptor variable is
  `REST_CLIENT_BUS_DESCRIPTOR`, so a developer's own `CLIENT_BUS_DESCRIPTOR` is never taken for ours.
- **A client in use is not removed** unless forced, and `ServiceRemover` refuses to remove a service
  some webservice holds a client for.
- **Generated support (`RestJson`) and client classes live in `<web>.rest`**, and a file there without
  the `// @rest-endpoint-client` marker is refused rather than overwritten.
- ⚠️ **A scaffold's runtime Java must be at least its compile target** (RUMI-466). The build side
  (`maven.compiler.release`, 17 since RUMI-429) and the runtime side (`<javaHome>` in every
  `templates/maven/config/*/profiles/cloud/xvms/templates/config.xml`, and `NVJRE` in the system's
  `wrapper.env.vars`) live in different files. RUMI-429 moved only the first, so 1.0.26/1.0.27 apps
  compiled for 17 and launched on `%JAVA_HOME_11%`. Move them together; `verify-generated-app.sh`
  fails if any runtime Java the scaffold names is below its release, or if it names none.
- ⚠️ **Snippets must compile at Java 8.** Older scaffolds pin `<release>8</release>`;
  `String.isBlank()` in a snippet broke a real app's build. Unit tests never compile the snippets.
- **The client bus gets its own descriptor.** On loopback an engine may bind a namespace once, so the
  test profile uses `loopback://<app>-client` (else `<engine> already connected` at startup). Declared
  in `<buses>` only: the engine joins it by itself, so it is NOT added to `<messaging>`.
- **One resource class per path**, with the path at class level. JAX-RS picks a root resource by its
  longest literal prefix and does not backtrack, so a shared `@Path("/")` class would be shadowed by
  `WebMain`'s `/<svc>/v1`. Equivalent routes (`/orders/{id}` vs `/orders/{orderId}`) are refused.
- Endpoints are found by the `// @rest-endpoint` marker comments, so hand-written resources are never
  listed or removed.
- ⚠️ **A generated app's tests must start from empty stores** (RUMI-573). The test profile puts each XVM's
  store under `${ROOT_DIR}/store/<xvm>` (`SERVICE_STORE_LOCATION`), not under `rdat`, and the generated
  `AbstractTest` used to wipe only `rdat`. So every run without `mvn clean` recovered the previous run's
  state: a count read old totals, and recovered stores triggered a platform sequence-number reset (log
  compaction drops the outbound sno) that made peers drop messages as duplicates. The harness now wipes
  `store` as well, and pins `ROOT_DIR` to the testbed it wipes. ⚠️ **Pin the BARE `ROOT_DIR`, never
  `x.env.ROOT_DIR`:** the test profile's own `<ROOT_DIR>` wins over the `x.env.` form, so that pin is
  silently ignored. It was why `InProcessRun`'s previews used `target/testbed/store`, the TESTS' stores,
  despite its javadoc (verified on a generated app: `storeRoot=` in its log). Without a pin, the relative
  `target/testbed` follows the JVM's working directory (an IDE or a parent-project run). Both are fixed,
  and `TestHarnessStoreWipeTest` pins the wipe, both bare pins, and the absence of `x.env.ROOT_DIR`.
- ⚠️ **In tests, a service restarted in the same JVM on loopback stops receiving client requests**
  (RUMI-460, cause unproven). The release gate runs `RestEndpointTest` in a JVM of its own for that
  reason; do not fold it back into the shared `mvn test`.
- ⚠️ **Generated code reads its configuration when the app LOADS, never later on the engine thread**
  (RUMI-583). Rumi's `Config` is one per JVM, and `EmbeddedXVM.create` resets it for every container, so
  when several containers share a JVM (the in-process runner, the tests) a read on the engine thread after
  `start()` returns can land on the NEXT container's environment. The webservice read its HTTP port in
  `onMessagingPrestart` and got the 8080 default about one run in five, which failed whenever something
  else held 8080. It is now a `@Configured` field, injected during app load while the container's own
  environment is in effect; `webserviceReadsItsPortWhenTheAppLoads` pins it. A new template setting goes
  the same way. In production one container is one JVM, so this only bites in-process, but there it
  bites the developer who moves a port exactly as `run-in-process.sh` tells them to.
- **The gate's failure paths stop the runner** (RUMI-583): `stop_runner` sends SIGTERM, waits, then
  kills the gate's own process tree. It used to send one SIGTERM and exit, leaving the runner JVM, and
  the Maven process under it, running after a failed gate.

## Async request-reply between services (RUMI-666)

`enable_request_reply_with` (`RequestReplyEditor`, REST `POST /v1/services/{svc}/request-reply-targets`) prepares ANY
service, an agent included, to send requests to another service and get the replies **without blocking**, with Rumi's
own request-reply. It is the service-to-service counterpart of `add_service_client` (a webservice's BLOCKING client
for its HTTP threads), and a separate operation on purpose: it adds no client (Girish, 2026-12-23). Undo with
`disable_request_reply_with`; `list_request_reply_targets` lists a requester's targets. The mechanism was proven on
4.0.669 before it was built (RUMI-642's spike, details on that ticket).

What it writes, for a requester and a target:
- ⚠️ **On loopback an engine can bind a namespace ONCE per connection user name**, which defaults to the engine's name
  (`LoopbackBus` keys agents and their guaranteed queues by user name). Every request-reply bus shares the targets'
  client-bus namespace, with each other and with the requester's own client bus, so a requester with two targets, or a
  service that is both requester and target (every RUMI-642 agent), stopped at startup: "already connected ... an
  engine can bind a loopback bus once" (reproduced on 4.0.669, review of #63). Fix, from n5-rumi-core-developer: an
  `@AppInjectionPoint` in Main (marker `// @request-reply-buses`) calls `RequestReply.configureBuses`, which sets
  `user_name` = `<engine>-<bus>` on each of the service's request-reply buses, ONLY when the bus is loopback (a broker
  may use the user name as client name or login), stable across restart and failover. No DDL element sets bus
  connection properties, so it is code. Lifting the rule in core is 1-2 days and not needed.
- ⚠️ **Replies come back on ONE bus per requester, `<requester>-replies`** (responses joined, filter
  `clientId=<engine>`); the per-target buses carry requests only. A responses channel joined on each target's bus
  delivered each reply once per bus (the replies topic is the same whatever the target). A developer-declared target
  client bus at an address of its own is answered on its own bus instead.
- **A bus `<requester>-to-<target>`**, named so it reads in the Rumi Monitor, at the target's client bus address plus
  `sma_metadata_version=3` (`REQUEST_REPLY_BUS_DESCRIPTOR` per profile, derived from `REST_CLIENT_BUS_DESCRIPTOR`;
  on Solace also `use_default_queue_name_as_default_client_id=true`). `requests`: id 1, Guaranteed, keyed by the
  target's ENGINE name, listed `join="false"`. `responses`: id 2, Guaranteed, key `${clientId}`, joined with the
  filter `clientId=<requester engine name>`. A developer-declared client bus whose address is one `${VAR}` has the
  variable's value read per profile into `<REQUESTER>_TO_<TARGET>_BUS_DESCRIPTOR` (only a value shows Solace). The
  target's `<engine>_client_bus` is declared when missing
  (`ServiceClientEditor.ensureClientBus`, shared with service clients).
- **`<service>.requests.RequestReply`** (once per requester, marker `// @request-reply-support`, never rewritten):
  request ids from the engine's clock at first use then counting up (unique across restarts; an event-sourced backup
  replays the same clock), `setRequestId` + `setRequestorIdAsRaw(<engine name>)`, `sendMessage(bus, "requests", req)`,
  a scheduled `RequestReplyTimeout`, and `onReply`/`onTimeout` that drop a repeat. Both are keyed by request id alone
  (unique per requester, so one call covers every target), and an entry leaves when its counterpart arrives, so nothing
  in flight is evicted under load (review of #63: a capped map keyed by bus reported answered requests as timed out).
  Each send is numbered and its timeout carries the number (`send`), so a timeout scheduled by an earlier send of a
  re-sent id is ignored rather than settling the re-send.
- **`<service>.requests.<Target>Requests`** (marker `// @request-reply target=<engine> bus=<bus>`): a method per api.xml
  operation with a response, `op(request, timeoutMillis)` and `op(request, requestId, timeoutMillis)` (a re-sent
  request reuses its id, so an idempotent target can tell). Enabling again adds the methods of operations the target
  gained since.
- **Handlers in Main**: `on<Reply>` per operation, calling `RequestReply.onReply` and NEVER the target's class (a reply
  type can be shared by targets, and disabling deletes the class, which left Main uncompilable: review of #63);
  typed FULLY QUALIFIED to the ROE message; skipped when Main already handles that exact type (the reason then says that
  handler must call `RequestReply.onReply`); named `on<Reply>`, or `on<Reply>From<Target>` when that name is taken.
  A handler that already passes a reply to RequestReply is reported as "written for another target" only when one of
  the requester's OTHER targets replies with its type (RUMI-715): the target named in its generated comment was the
  only sign before, and that comment never reached the file in 1.0.36 and 1.0.37.
  A requester whose own model has a message of the reply's simple name is refused: Main imports single types, so two
  imports of one name would not compile. Everything that can refuse (handlers, names, the injection point) is planned
  before anything is written;
  `onRequestReplyTimeout`; the shared ROE message `RequestReplyTimeout` (bus, targetEngine, operation,
  `forRequest`, timeoutMillis, `send`, the send's number; never `requestId`, which is reserved).

Rules that fail silently or worse if broken (each found by the spike):
- ⚠️ **Without metadata version 3 the TARGET engine stops** at its first `sendReply` ("not a request message"), and on
  Solace the queued request keeps stopping it on every start. A poison-message bug in core; Girish decides whether to file.
- ⚠️ **Keyed with the bare service name, a request reaches no one and nothing is logged** on either side (RUMI-458's
  warning lives only in the client library). So every request has a timeout, and its WARNING names the bus, the key
  and the engine expected; the gate requires that line.
- ⚠️ **Send with `sendMessage(bus, "requests", msg)`, never `sendMessageThroughBus`**, which uses the bus's default,
  type-routed channel.
- **The requester's client id is its ENGINE name**, stable across failover: a reply to the old primary's request matches
  the new primary's filter. A Guaranteed responses channel holds replies while the requester is down, on loopback too
  (Girish). The new primary then re-sends its in-doubt requests and stops on RUMI-584 (open).
- **Operation messages must be in ROE**: a requester builds against ROE, not the target's own model (`add_operation`
  already enforces it; the editor guards hand-edited api.xml). **A partitioned requester or target is refused.**
- **The app keeps its context in its own state, keyed by request id, in the same transaction as the send**; the
  generated classes keep nothing a failover needs. Removing a target is refused while a requester calls it, with the
  other refusals and before anything is written; removing a requester takes its buses (`ServiceRemover`). Disabling
  is refused while any code, Main included, names the target's class, unless forced.
- Gate: `verify-generated-app.sh` builds a `request-reply` app in both modes; `RequestReplyTest` (own JVM) has the
  caller send three requests to one target and one to a second from one handler; the caller is also a target, so its
  engine holds four connections to one loopback namespace. Each reply must come back exactly once with the id its
  request went out with, and the one the processor never answers must time out.

## The credential service (RUMI-644)

A service type, `credential` (one per app; state-replicated, one partition), that SOURCES each user's connector
credentials, stores them, and publishes them to the services that use them. Design and Girish's decisions:
**`docs/design/credential-service.md`**. App Builder does only this; the app's login, users, roles and admin page are
Sutra's (SUT-431), and so is carrying the user on the app's own messages.

- **Connectors** (an external API or MCP server, NOT App Builder's `connector` service type): `add_credential_connector`
  (`CredentialConnectorEditor`, REST `PUT /v1/credential-connectors/{id}`) writes the credential service's
  `src/main/resources/credentials/<service>/connectors.json`, checked whole before anything is written. It never holds a
  secret: an OAuth app's own client id and secret are NAMED (`clientIdEnv`/`clientSecretEnv`) and read from the service's
  settings or environment when the app loads. Auth types: header, bearer, basic, none, oauth_client_credentials (Q2
  recipe, SVS token style), oauth_user (PKCE), oauth_dcr (MCP discovery + registration).
- **The API** is api.xml operations on the credential service, messages in ROE (`ServiceBuilder.CREDENTIAL_MESSAGES`):
  `setCredential`, `deleteCredential`, `getCredentialStatus`, `startConnect`, `finishConnect`. A user is a long id. No
  reply carries a secret. A request that needs a provider call is answered from a later transaction.
- **Provider calls never run on the engine thread**: one worker thread per service, results injected as the private
  `CredentialCallResult`, applied only to the credential VERSION they were made for. Ported from N5 Cloud accounts'
  connector code (port map in team memory): `ProviderHttps` is accounts' `PublicHttps` (https only, every resolved
  address public, connect to the checked address with SNI and hostname verification, no redirects, 256 KB, 30 s);
  `OAuthClient` the token calls; `McpSignIn` discovery and registration. `CREDENTIAL_ALLOW_LOCAL` (test profile only) lets
  http on loopback through for stubs.
- **Soft state** (Girish): every credential is published on `credentials-<connector>` (BestEffort) on the
  `<app>-credentials` bus every 30 s, at once on a change, as a revocation on a delete or a failed renewal, with an age
  limit (3 intervals, never past the token's expiry). Headers travel as `Name: value` lines (values printable ASCII), so
  a subscriber needs no JSON library. Tokens are renewed 5 min before expiry.
- **Users of credentials**: `enable_credentials` (`CredentialUseEditor.useCredentials`) joins a service to each
  connector's channel and writes `<service>.credentials.Credentials` (marker `// @credentials-cache`, in memory only) and
  `onCredentialUpdate`. `Credentials.get(userId, connector)` is null until the next publish after a start or failover.
- **Agents**: `set_agent_connections` (`AgentConnectionsEditor`, REST `PUT /v1/services/{agent}/connections`) writes
  `agent/<agent>/connectors.txt` (REST: HTTP methods; MCP: tools or `*`) and enables the credentials. `AgentTurn` carries
  the turn's `userId`; the agent's CONNECTOR adds that user's connections to the turn line it writes to the process, from
  the in-memory cache, so **no Rumi message, and so no agent transaction log, carries a secret**. In the process an MCP
  connection is an MCP server with the allowed tools, a REST one a `call_<connector>` tool limited to the allowed methods
  and to paths under its own URL, with redirects never followed. Stub prompt: `connections:` (names only).
- ⚠️ **On disk, secrets are in the credential service's store, transaction log and retained outbound messages**,
  protected by disk encryption until the app key (RUMI-649). ⚠️ **And in the CALLER's, for what a user enters**
  (review of #66): `setCredential` carries the entered key or client secret in `CredentialSet.fieldsJson`, an ordinary
  request, so a calling engine may keep it in its own outbound messages until they are acknowledged. Call it from the
  admin page's REST code through the webservice's client, and treat that webservice's disk like the credential
  service's. Event-sourced services are refused as USERS of credentials (they log every inbound message).
- **Every reply is guarded** (`replyTo`): an API message sent one way is logged, never `sendReply`'d, which would stop
  the engine. Provider calls run on a pool of 8; versions come from `Repository.versionCounter`, never reused; an MCP
  server's registration is kept per connector AND redirect address, on the pending sign-in, and with each credential. Never logged: errors carry a provider's error CODE and HTTP
  status, never a body.
- ⚠️ **Several services' jars share one classloader in-process**, so every per-service resource is under the service's
  own name (`credentials/<service>/`, `agent/<agent>/`).
- Gate: `CredentialTest` (own JVM): user 42's bearer token set through the gateway's client, held by the gateway as a
  header, never in the status read, given to the assistant's turn by header NAME only, and dropped on delete.

## A container's cloud host is its own name (RUMI-701)

Decided by Girish (2026-12-28, for N5 Cloud's deploy-from-XAR, SUT-473): in every service type's CLOUD profile a
container's host (`SERVICE_HOST`, and the replicator's local address) is the container's name plus the zone,
`{{ServiceName}}-{{ServicePartition}}-{{ServiceInstance}}.${<app>.zone::rumi.local}` (a driver or connector has no
instance number). A deployment launches one server per host, named after it, and Hetzner and Civo refuse a dotted name
on a server that publishes a port. `CloudHostNamesTest` holds every container's host to its name. ⚠️ Generated config
writes `<xvm enabled=... name=...>` (attributes come out alphabetically): match `name` anywhere in the tag. The standalone
profile keeps its dotted replicator address: a separate decision.

## The REST service listens on loopback (RUMI-532)

- **`127.0.0.1` by default**, for both the HTTP port (`rumi.appbuilder.rest.host`, env
  `RUMI_APPBUILDER_REST_HOST`) and the Rumi acceptor (`RUMI_APPBUILDER_ACCEPTOR_HOST`). It is a
  local tool, and every consumer reaches it on loopback: the Dev MCP's
  default `RUMI_APPBUILDER_REST_URL`, the bundle and MCP installers, and the Sutra and Support
  agent installers. Do not widen it to a network interface. ⚠️ The acceptor default is not
  profile-scoped: a profile whose discovery spans hosts must set `RUMI_APPBUILDER_ACCEPTOR_HOST`,
  or remote admin cannot connect.
- The default lives in **two** places, `conf/config.xml` and `Main.DEFAULT_HOST`;
  `LoopbackDefaultTest` checks both. `install-bundle/install_smoke.sh` checks the live sockets
  (every listener of the installed REST and MCP processes on loopback), and that the uninstall's `xvm.sh stop`, which reaches the
  process through discovery and the acceptor, still stops it.
- ⚠️ **A test's cleanup kills only what that test started.** The smoke's EXIT trap was
  `pkill -9 -f "com.neeve.server.Main\|rumi_appbuilder_mcp"`. On macOS `\|` is not alternation,
  so it matched nothing and leaked the service it meant to kill; where it does match, it kills
  **every** Rumi container on the box, other sessions' included. All three install smokes now
  kill by the run's own install prefix (REST) or module plus port (MCP, whose command line
  does not carry the prefix), and the bundle smoke inspects only processes it started.

## ⚠️ Two release gates, neither with a skip flag

`ci/release.sh` runs both before publishing anything.

- `ci/verify-generated-app.sh` — proves the **templates** produce apps that build and run.
- `ci/verify-mcp-end-to-end.sh` — proves the **three modules agree with each other**. Every
  MCP test mocks the HTTP layer, so the suite asserts what the MCP *would have sent* and never
  that the service accepts it; the REST tests drive resources directly. Nothing put the two
  together until this existed, which is how RUMI-412 shipped a `scope` that was accepted and
  then ignored while 365 unit tests passed. It boots the REST layer on an ephemeral port,
  drives the real MCP tools, then builds a model entirely through `apply_model` and compiles
  the generated app.

⚠️ **Prove a gate change in the release container, not on your machine** (RUMI-595). The container
(`ci/Dockerfile`) runs **Maven 3.8.7**; a developer Mac runs 3.9. A goal run with no lifecycle phase across a
generated app (`mvn dependency:tree`) resolves the app's unpublished sibling modules from their `target/` under
3.9 but only from the local repository under 3.8, so RUMI-581's Jackson check passed locally and failed the 1.0.32
cut ("Could not find artifact com.example:test-demo-roe") after parent/sdk/rest had already deployed. It now runs
in the same session as `package`. Reproduce as TC does: `docker build --platform linux/amd64 -t
appbuilder-build-tools:amd64 ci`, then run the gate in it against an EMPTY scratch `.m2` (never the shared one: the
gate installs the SDK).

**A failed test puts its evidence in the build log** (RUMI-613): `report_test_failure` prints every surefire
report under the app that records a failure or error, the tail of that run's Maven log (through `strip_ansi`), and
the tail of every agent's `agent-process.log`. The app's `target/` goes with the build agent's work dir, so before
this the 1.0.32 failure took a local reproduction in the release container. A new test step in the gate calls it on
both failure paths (Maven failed, and "did not run and pass").

Neither carries a `SKIP_` flag, deliberately: skipping either lets through exactly the defect
it exists to catch. The MCP gate is proven to gate — reintroducing the RUMI-412 scope bug
makes it fail.

## The Dev MCP surface: tools, annotations, resources, prompts

Verified over the wire, not read off the source:

| Primitive | Count | Notes |
|---|---|---|
| Tools | **78** | all 78 annotated |
| — read-only | 34 | `list_`/`get_`/`inspect_`/`validate_`/`describe_`, plus `tool_usage_report` |
| — write, idempotent | 27 | `add_`/`apply_`/`create_`/`update_`/`set_`/`rename_`/`deprecate_`/`snap_`/`compile_`/`enable_` |
| — destructive | 15 | `remove_`/`delete_`/`disable_` |
| — write, NOT idempotent | 2 | `next_factory_id` (each call reserves a new id); `send_xar` (a single-use link) |
| Resources | **4** | `rumi-dev://guide/web-tier`, `rumi-dev://guide/agents` (RUMI-593), `rumi-dev://guide/request-reply` (RUMI-643), `rumi-dev://guide/credentials` (RUMI-713) |
| Prompts | **0** | RUMI-524 |

- **Annotations are derived from the tool NAME**, in `_annotations_for`, not
  written per tool: 60 hand-written blocks is 60 chances to drift, and the verb
  convention is already enforced by
  `test_mutating_tools_use_a_mutating_http_method`. A new verb belongs in **both**
  prefix lists (`server.py` and that test) — neither can derive itself. A tool
  outside the convention gets the conservative answer (not read-only, not
  idempotent): a wrong `readOnlyHint` invites a client to freely call something
  that writes to the user's app. `openWorldHint` is `False` for every derived
  annotation: those tools act on one app directory on this machine. `send_xar`
  (RUMI-711) is the one that reaches beyond it, annotated by hand and named in
  `OPEN_WORLD_TOOLS`.
- ⚠️ **Annotations, prompts and resources are different kinds of thing.** This is
  easy to get wrong. Annotations are **per-tool** metadata. Prompts and resources
  are **server-level primitives**, listed through `prompts/list` and
  `resources/list`. **You cannot attach a prompt to a tool.**
- **Guidance belongs in a resource, not in the consumer's prompt.** The web-tier
  guide was headed for the Sutra and Support Agent prompts (SUT-187): two copies,
  in two repos, of something this server owns, paid for on every turn whether or
  not the turn builds a web tier, and free to drift. It is a **summary with
  pointers** on purpose — the full covered/not-covered table lives in every
  generated app's README (RUMI-417), and a test asserts the two agree on the
  load-bearing claims. Do not copy that table into the resource.
- **Discovery by listing is proven.** On a cold Sutra box with the agent's memory
  emptied, the agent called `ListMcpResourcesTool`, read
  `rumi-dev://guide/web-tier` 15 calls before its first project write, and applied
  it. So **one prompt pointer serves the whole resource surface** — new guides need
  no prompt change in the consumers. That is what unblocks RUMI-523 (move ~450
  always-on tokens of server-owned prompt blocks into resources).
- ⚠️ **A guide must say what it does NOT cover.** The web-tier guide's
  "what it does not cover" section is why the agent stopped hunting for a
  static-asset tool and wrote the page itself. A guide that lists only
  capabilities sends the model looking for commands that do not exist.
- **`rumi-dev://guide/request-reply` (RUMI-643)** is the one place that says which of the six request-reply kinds to
  use (own engine, webservice client, `enable_request_reply_with`, calling an agent, `ask_engine`, `ask_peer`). The
  tools that start request-reply point to it. `test_request_reply_guide.py` fails if it names a tool that does not
  exist, or a generated method the snippets do not have; keep both true when either side changes.
- **`rumi-dev://guide/credentials` (RUMI-713)** is the one source on the credential service for coding agents (Sutra's
  SUT-437 points at it rather than keeping a copy). `add_credential_connector`, `enable_credentials` and
  `set_agent_connections` point to it. `test_credentials_guide.py` reads `CREDENTIAL_OPERATIONS` and
  `CREDENTIAL_MESSAGES` out of `ServiceBuilder.java` and the `Credentials.java` snippet, so a renamed operation, field
  or method fails it; keep the guide's table in step.
- ⚠️ **The generated README must not contradict a guide** (RUMI-712): it said handlers could not do request-reply
  between services for two releases after `enable_request_reply_with` shipped, and Sutra reads the README. A test in
  `test_request_reply_guide.py` now holds it to the guide. A new capability that changes what a service can do needs
  a look at the README template too.
- **Serve a browser page from a JAX-RS resource at `@Path("/")`**, leaving the
  scaffolded `HttpServer.java` byte-identical. The guide's own advice to add a
  static-content registration is worse: rewriting `HttpServer` is how the
  `127.0.0.1` bind gets reintroduced (502 through a preview), and this shape
  removes that hazard entirely. RUMI-526 fixes the guide.

Open work on this surface is **epic RUMI-521 (AppBuilder MCP Tuning)**:
RUMI-523 (prompt blocks → resources), RUMI-524 (add prompts), RUMI-525 (more
guides), RUMI-526 (the `@Path("/")` recommendation). RUMI-522, under RUMI-514,
covers `apply_model` discarding a whole batch for one bad key and reporting only
the first.

## Compile verdict (RUMI-416)

`compile_app` (MCP) → `POST /v1/compile` (REST) → `AppCompiler.compile` (SDK) runs the app's Maven
`test-compile` (code generation, main and test code; tests are not run), for the app or one service with
`-pl <module> -am`, and returns a verdict **in terms of the model**: `success`, or `errors` with
module/file/line/column/message/details, each with an `attribution` (model file, kind, type, field, note)
where it traces to a model element. It is App Builder's only process execution, and it is transient:
started, waited for and reaped (process tree killed on timeout) inside the call. `mvn` comes from the PATH
or `$RUMI_APPBUILDER_MVN`.

- **Attribution covers three cases, each taken from a real failure:** an error inside generated code
  (`target/generated-sources/rumi/adm/<ns>/<Type>.java` → the model type; a generated accessor such as
  `clearCreated()` → the field); hand-written code using a model type (javac's `location: ... of type <fqn>`,
  and a missing getter → a field that may no longer exist, with the fields it does have); and the code
  generator rejecting a model (`messages.xml [9:57]: ... for field 'qty' defined in message 'NewOrder'`).
  An error that traces to nothing is left unattributed, **never guessed**.
- **The parser is tested against REAL Maven output** (`src/test/resources/compile/*.log`, captured from a
  generated app with its path replaced by `@APP@` and the host anonymised). Add a fixture when a new
  failure shape turns up, rather than writing the regex from memory.
- ⚠️ **Compare CANONICAL paths.** Maven prints `/private/var/...` on macOS while a caller may name the app
  through a symlink (`/var/...`); comparing the two unresolved put every file "outside" the app, so the
  module came back null and Maven's repeated goal-failure line was not recognised as the same module
  (found by the end-to-end gate, not by the unit tests). `MavenOutputParser.canonical` resolves the nearest
  existing ancestor, because the file named in an error (generated code) may not exist.
- Maven prints every javac error **twice**; errors are de-duplicated. A failure with no structured error
  returns `outputTail`, so a failure is never reported with nothing to go on.
- `verify-mcp-end-to-end.sh` checks the whole path through the real service: it compiles the app it built,
  breaks a handler with `rename_field`, and requires one error attributed to that field.
- **Transient on every exit path** (review of #42): the Maven process tree is killed on timeout AND when the
  caller is interrupted. **One compile per app at a time** (a lock on the canonical root), because two builds
  sharing `target/` produce half-written generated classes that would be attributed to the model. Output is
  read leniently (a non-UTF-8 byte never costs the verdict). An inherited `MAVEN_ARGS` is kept. Model
  indexing skips `target/`, `.git` and `node_modules`, tests paths RELATIVE to the app, and survives an
  unreadable directory. Maven's `on project X` names the artifactId, not the directory. `CompileProcessTest`
  pins these with a fake Maven (`-Drumi.appbuilder.mvn=<script>`); the interrupt and lock tests are
  mutation-checked.
- **A caller can watch the build (RUMI-634):** `compile(appRoot, service, timeoutMillis, onLine)` passes each line
  of Maven's output to a listener as it is written (the `rumi dev compile` progress, RUMI-587). The javadoc is a
  contract agreed with n5-rumi-cli-developer; keep every promise in it. ⚠️ **The listener must never be able to hold
  Maven back** (review of #62): a READER thread drains the pipe into the verdict's lines and a queue, and never calls
  the listener; a DELIVERER thread calls it, one call at a time, under a lock that `close()` takes (bounded, 5 s)
  before closing delivery, so no call starts after `compile` returns. Called inline, a slow listener filled the pipe,
  stalled Maven into its timeout and cut the verdict's output; a stuck one hung `compile` for ever with the per-app
  lock held. After Maven ends the listener gets up to 10 s to take what is left, then the rest is dropped, and
  **never silently**: `CompileResult.getUndeliveredLines()` counts what the listener missed (the CLI prints it). It
  is an `Integer`, null without a listener, so the REST service's NON_NULL JSON never shows it. A listener's
  `Throwable`, an `Error` included, only stops its own delivery. An interrupt while the listener catches up closes
  delivery and throws at once. **With a listener Maven runs WITHOUT `-q`**, or a working build prints nothing to
  watch; the verdict is read from `quietLines` (no `[INFO]`/`[WARNING]`), what `-q` would have printed, so the
  footer never pushes a failure's cause out of `outputTail` (structured errors checked identical on a real generated
  app). Bounds, each mutation-checked by a timing test: ONE 10 s budget for both joins (1 s after a timeout, which
  has spent the caller's budget); `close()` waits 5 s once (finish closes, the caller's finally closes again) on a
  FAIR lock (unfair, the deliverer barged ahead of it for the whole wait); a listener still in its call is never
  interrupted, only an idle deliverer is. A null listener keeps the old file-based
  path, and the reader splits lines exactly as `readLines` does, so the verdict is identical. `CompileProcessTest`
  pins each promise; the slow and stuck listener tests fail on the inline design (the stuck one hangs).
- **The MCP tool is `async`**, with the HTTP call on a worker thread: a sync tool runs on FastMCP's event
  loop, so a build would have stalled every other call and ping for minutes.
- ⚠️ **`/v1/compile` runs Maven, and so runs the plugins of whatever pom.xml it is pointed at.** That is
  acceptable only because the REST service listens on loopback by default (RUMI-532, above). Do not widen
  the listener without access control in front of it.

## Sending a built app to N5 Cloud (RUMI-711)

`send_xar` (MCP) → `POST /v1/xar-uploads` (REST) → `XarSender` (SDK) PUTs an app's built XAR to a one-time N5 Cloud
upload link, so an app built here with the Dev MCP can be deployed with the N5 Cloud connector: a XAR cannot pass
through the model as a tool argument. The link comes from the N5 Cloud connector's `begin_xar_upload(cloudAccountId)`
(SUT-489, n5-accounts-developer, N5 Accounts 1.0.99): 15 minutes, single use, an upload must START before it expires.
N5 Cloud's reply (`xar` = `sha256:<hex>`, `system`, `version`, `size_bytes`) is returned unchanged.

It is the one place App Builder talks to another system, which the scope above otherwise rules out. It is a
transient call (the process rule): started and finished inside the request, owning nothing afterwards. It deploys
nothing; deploying stays N5 Cloud's.

- ⚠️ **The link IS the credential.** It travels in the request BODY, never a query string, so it stays out of URLs and
  access logs. It is never logged, returned, or put in an exception: a failure names only the link's HOST, a network
  failure only the exception's type (its message can carry the URI) and no cause, and N5 Cloud's own message has
  the link, its path and its last segment (the token, when 8+ characters) replaced with `<upload link>` in case one
  ever carried any of them (`withoutLink`; review of #76: replacing only the whole link let a bare token through).
- **https only, no user info, no redirect followed** (`Redirect.NEVER`), so the file cannot go anywhere but the host
  the link names. No `Authorization` header. `X-Content-SHA256` (lowercase hex) is always sent; N5 Cloud refuses a
  mismatch. The body is streamed from disk (`BodyPublishers.ofFile`).
- **Which XAR:** without `xar_path`, the one `*.xar` under `<SystemArtifactId>/target`; none is refused with "run
  `mvn -B package -DskipTests`", several with their names and "pass xar_path". `xar_path` must be absolute and, after symlinks, inside the app: the
  file goes wherever the link points, so a prompt-injected caller must not be able to send another project's XAR.
- **Any 2xx is a success**, never a refusal: N5 Cloud kept the file and the link is used. A 2xx with no JSON reply
  returns `status` and a `note` saying not to send again with that link.
- ⚠️ **Refusals are a 422 `UploadFailed`** through their own type, `XarSender.UploadFailedException`, mapped before
  the `IllegalStateException` heuristic: that reads message TEXT, so N5 Cloud saying "conflict" or "already exists"
  turned it into a 409 (review of #76). It gives N5 Cloud's status, code and message and the next step:
  `UploadLinkExpired` (410: expired or used, call `begin_xar_upload` again), `XarTooLarge` (413), `ChecksumMismatch`,
  `InvalidRequest` (400, N5 Cloud cannot read the XAR), `NotPermitted` (403).
- ⚠️ **Gson reads JSON numbers as doubles** unless told otherwise: `size_bytes` would come back `12.0`. The reply is
  parsed with `ToNumberPolicy.LONG_OR_DOUBLE` so it is returned unchanged.
- `XarSenderTest` runs against a real https server (a keystore made by `keytool` at test time); the package-private
  constructor takes only the test's `SSLContext`, so redirects and timeouts are the production client's. Mutation-
  checked: redirects followed, checksum header dropped, redaction removed (link, and token), numbers as doubles,
  http accepted, only 200/201 as success, a XAR outside the app, the mapper's 422 branch.
  `verify-mcp-end-to-end.sh` checks that `upload_url` reaches REST under the name REST reads.

## The agent service type (RUMI-554)

A new service type that embeds the Claude Agent SDK, driven by Rumi messages. The design, Girish's
decisions and what the spike proved are in **`docs/design/agent-service.md`**. Read it before touching
RUMI-556..563. The load-bearing points: messages are untyped and addressed by agent name; a custom
connector owns the Python agent process; `requestId` is a reserved field name, so use `turnId`; the
connector's settings ride its `connector://` descriptor; and the acknowledgement chain only works if the
agent waits for each stored ack.

**The generated agent service (RUMI-557)** is `ServiceType.AGENT` (state replication only; event sourcing is
refused), templates `service/agent/sr` and `config/agent/sr`. Rules learned building it:

- **A collection is a TYPE.** `<collection name="AgentSessions" ...>` plus a state field
  `<field name="sessions" type="AgentSessions">`; a collection with no field is invisible to the code.
- ⚠️ **Never read a BACKUP's state with the generated getters.** `getSessions()` CREATES the collection when it
  is absent; on a backup that collides with the primary's replicated creation ("attempt to set an already set
  collection field") and stops the engine. And a running PRIMARY refuses `getApplicationState` ("invalid
  messaging state 'Started'"). `AgentServiceTest` reads backups reflectively (`_usrSessions`).
- **`ConfigInjector` now injects EVERY element of a fragment**, each de-duplicated: the agent's `buses/`
  fragment declares its private connector bus AND the shared `<app>-agents` bus. A second agent's identical
  agents-bus fragment is skipped, so the app has one. The test profile gives that bus its own loopback
  (`AGENT_BUS_DESCRIPTOR`), since two buses may not share a loopback namespace.
- **The agent process script and system prompt ship in the service jar** (`src/main/resources/agent/<agent>/`); the
  connector extracts them to the agent's workspace on every open. `AppIntrospector` recognises an agent by
  that script. ⚠️ **Under the agent's own name since RUMI-671:** at the shared `agent/` path, several agents' jars
  in one classloader (the in-process runner, the tests) all read the first jar's prompt. Agents generated before
  1.0.38 keep `agent/<file>`, which their own connector still reads, so `AppIntrospector.agentResource` finds either
  (own name first) and `AgentEditor` edits whichever is there. The gate gives each agent its own prompt and the
  stub's `whoami:` reports the first line of the prompt it loaded; `AgentServiceTest` requires each agent's own. The
  layout is chosen once per agent, from where its SCRIPT is (the connector reads every file from one directory), so a
  half-moved agent is never edited where it does not read (review of #78). `requirements.txt` stays at the shared
  `agent/` path on purpose: nothing reads it from the classpath; the agent image build reads it from the module.
- **The connector refuses to start unless the host has exactly the pinned claude-agent-sdk** (it asks the
  Python it will run). Python resolves: `agent_python` setting, `$RUMI_AGENT_PYTHON`, the agent worker image's
  `/opt/rumi/agent-runtime/bin/python` (RUMI-563), then `python3`. Moving the pin (requirements.txt and
  `AgentConnector.AGENT_SDK_VERSION`, kept equal by `AgentServiceScaffoldTest`) means rebaking the agent image.
- **Gates never need the SDK, a model or a key:** `AGENT_STUB=true` (a DDL variable, so `-DAGENT_STUB=true` on
  the in-process runner works too) runs the stub process. `verify-generated-app.sh` scaffolds two clustered
  agents and runs `AgentServiceTest` (turns, resume, refusal, stop, discovery, no orphan process) in its own JVM.
- **Every turn ends, whatever happens** (review of #43): a stray non-JSON stdout line is skipped, not fatal;
  a reopened connector resets its state; a request without `turnId`/`requester` is refused. (Since RUMI-559 a
  turn a previous process left in flight is RE-DRIVEN, not ended: see below.) Turns are keyed by **sessionId + turnId** in both the
  connector and the Python process (a turn id is unique only within its session). ⚠️ **Split payloads in the
  CONNECTOR**, before the inbound message exists: Rumi refuses a string over 32767 bytes there
  ("maximum length supported by an XString"), so splitting in `Main` came too late. A cut never falls inside
  a surrogate pair. Since RUMI-558 a turn resumes when the session has a **stored transcript**
  (`transcriptParts > 0`): the SDK loads only from the store, so a session with nothing stored starts afresh,
  whether or not an earlier turn completed.
- **Scaffolding rules:** one partition only (each would answer every request); launch/shutdown scripts under
  `scripts/agent`; `ServiceRemover` also takes `{service}-agent`; an existing ROE `Agent*` message missing a
  field is refused before anything is written; `ConfigInjector` matches a `<bus>` by name and an env variable
  by tag, so a customised shared bus is never duplicated.
- **Conversations are replicated state (RUMI-558).** The process's `RumiSessionStore` is the SDK's
  `session_store`: `append` goes through the connector into `AgentSession.transcript` (a `LongMap` of
  `TranscriptPart`s keyed 0..n-1, an entry split across parts with `more`), and returns only on `stored`. With a
  store set, the SDK ALWAYS resumes from it. The store ignores `project_key` (derived from the cwd, which differs
  between members). ⚠️ Entities and collections share ONE id space in a factory.
- **Nothing is written ahead of its store commit (RUMI-559).** Every process line carries an `ackId` and waits
  for `{"op":"stored"}`; a turn opens with a `started` event so the request's transaction completes after one
  store commit, not after the model's first token. The connector HOLDS the `AgentTurn`'s acknowledgement until
  the next `AgentStored` (release held, then its own). Main acknowledges EVERY event, current turn or not, or the
  process waits for ever.
- **A new process is recovered the same way, whatever started it** (`recoverOnNewProcess`): the FirstMessage on a
  new primary, or `AgentProcessRestarted` when the connector replaced a process that died (at most 3 within
  60 s). Past that, or when a new process cannot be started or reading it throws, the connector GIVES UP:
  `AgentProcessRestarted` with `failed` makes Main end every turn in flight with an error and refuse requests
  (`processFailed`, cleared by the next recovery), then the binding fails. ⚠️ **Only once Main has HANDLED it**
  (RUMI-620): Main answers with `AgentProcessRestarted` (`failed`) through the connector, which Rumi sends only after
  that transaction commits, and the connector waits for it (`GIVE_UP_HANDLED_WAIT_MILLIS`, 30 s) before
  `callback.fail`. Failing at once stopped the primary before the ended turns were replicated or replied to, so a
  backup taking over could re-drive the turn into the same crash loop. A dead process's children are tracked
  while it runs and killed with it (once it has exited they are no longer its descendants). Ack ids start at a
  random point per process, a re-sent `AgentStored` is dropped, and a wait for `stored` times out after 120 s, so
  no answer meant for a dead process can release a live one's. A stop is recorded (`stopRequested`), so a turn
  stopped just as its process died is ended, not re-driven. Order, in one transaction: transcripts, re-driven in-flight turns (prompt kept
  in state, `redrive` set), then `AgentProcessReady`; the process starts no turn before `ready`. A re-sent
  (possible duplicate) `AgentTurn` is dropped; notification `seq` lives in state so it keeps rising.
- ⚠️ **The forced-failover test is unreliable until RUMI-584 ships** (a new primary that re-sends an in-doubt
  outbound message stops itself: the retained copy's metadata is read-only). Don't treat a failure there as an
  agent defect. Girish chose (2026-12-17) to ship RUMI-558..561 and the Dev MCP tools on 4.0.669 and stress-test
  failover once the patched Rumi is out.
- ⚠️ **The crash-loop step (`die-always:`) fails over too** (RUMI-616). Giving up fails the connector's binding,
  which stops the primary, and the backup takes over within milliseconds; under RUMI-584 that new primary then
  stops itself re-sending the in-doubt error reply. A primary will not hand out its state (nor a stopped engine
  even `isPrimary()`), so the give-up can be read on the backup only in that window. Reading it unconditionally
  failed two 1.0.34 cuts out of two on the release container, while 15 of 15 runs passed on a Mac. The step polls
  tightly through `whileBackup`. Since RUMI-620 the backup holds the give-up before the primary starts to stop, so
  a poll usually reads it there, but it is held only for the milliseconds before the takeover, so a takeover seen
  first is still accepted (review of #61). The handshake itself is required by the gate instead: it fails unless
  AgentServiceTest's log has the connector's "the service has handled the agent process's failure". What follows
  the takeover is asserted only with `-Dagent.failoverTest=true`. The wait is released by `close()` (no
  `callback.fail` on a closing connector), and a possible-duplicate answer, re-sent for an earlier give-up, does not
  release it.
- **The process's stderr goes to a file (RUMI-613):** `logs/agent-process.log` in the agent workspace, appended,
  with a `--- agent process starting at` line per process, rolled to `.1` past 10 MB at open. Its last 40 lines are
  logged with the restart WARNING and the give-up SEVERE. The stub prints its last words before `die-once:` and
  `die-always:` exits, and `AgentServiceTest` requires them in the file. (Inherited, it interleaved with the
  container's console and was lost in a daemonized run.)
- **The user on a turn (RUMI-642):** `AgentRequest.userId` (a long, 0 = none; `AgentCalls.send`/`ask` take it) is
  recorded in `AgentSession.activeUserId` before the turn starts, and every ask the turn makes, to a peer or an engine,
  takes it from there, never from the model.
- **Engines (RUMI-642):** an engine is a service with no agent in it.
  - **What an agent may call:** `set_allowed_engines` (`EngineAccessEditor`, REST `PUT /v1/services/{agent}/allowed-engines`)
    writes the agent's `src/main/resources/agent/<agent>/engines.txt` (`engine: Request -> Reply, OneWay`; under the agent's own name, since agents can share a classloader). Each message must be in ROE and
    taken by the engine: an api.xml operation's request, or a handler's message. The same call enables request-reply
    agent→engine and writes copy steps into the agent's pom, between `@agent-engines` markers.
  - **No drift:** at every build those steps copy each engine's `src/main/purpose.txt` and api.xml, and the ROE
    `messages.xml`, into `agent/<agent>/engines/`.
  - **Purpose:** each service's purpose (`ServicePurposeEditor`, `add_service purpose` / `set_service_purpose`; Girish's
    option b) is the only hand-written part. It is at most 500 characters, one paragraph, refused if it looks like a
    secret, never stored cut. The rest comes from the models.
  - **The tools:** the process has `list_engines` / `describe_engine` / `ask_engine` / `send_engine`, an in-process
    MCP server beside the peer tools. They reach `Main` through the connector (`engines`/`engine`/`engine_ask`/`engine_send`).
    `ask_engine` builds the ROE message by name from the model's JSON (`create()` + `deserializeFromJson`) and sets
    `userId` from the turn. It sends on `<agent>-to-<engine>` with metadata stamped inline, and records an `EngineAsk`
    (a LongMap keyed by request number).
  - **Replies:** an engine's reply reaches `answerEngineReply`, which RequestReplyEditor's generated handlers call for
    an agent requester. It is recorded with the turn and passed to the tool call as a peer answer.
  - **Re-drive:** a re-driven turn's same ask (same message and payload hash) gets the recorded reply, or is re-sent
    with the same request number. `send_engine` goes out at most once per turn.
  - **Timeouts and caps:** timeouts are ask_peer's. Replies and descriptions are capped at 30 000 BYTES of UTF-8
    (`clipUtf8`, never inside a character; a Rumi string holds 32767 bytes, and 30 000 characters of non-Latin text is
    far more). `list_engines` drops whole entries instead, so what the process reads stays JSON.
  - ⚠️ **`message` is a RESERVED field name**: use `messageName`.
  - The gate's `AgentCallerTest` asks the assistant to run `engine:order-processor:LookupOrderRequest:{...}` for user 42.
- **Peers (RUMI-560):** `list_peers` / `ask_peer` are in-process SDK MCP tools. An ask is an ordinary
  `AgentRequest` with this agent as requester, in one peer session per conversation and peer
  (`nameUUIDFromBytes(self/session/peer)`), so asks to one peer from one conversation run one at a time; an unknown
  or silent peer (three of ITS broadcast intervals, learned from its last two broadcasts) is refused at once, an
  ask from a turn that has ended is refused, the peer table is capped to fit one Rumi string, and
  `askTimeoutMillis` stops a peer that never answers. ⚠️ The SDK's final transcript flush is shielded from
  cancellation: on stdin EOF the process fails every pending wait AND refuses new sends, or it never exits.
- ⚠️ **Calling an agent IS Rumi request-reply (RUMI-642, Girish 2026-12-23: one mechanism, not two).** Each agent's
  api.xml declares `startTurn` (AgentRequest → AgentReply). `AgentCallers` now ENABLES request-reply (RUMI-666's
  `enable_request_reply_with`) for every service with every agent and between agents (peers), on the same triggers
  as the joins below, and removing an agent disables its callers first (`AgentCallers.leave`, before `ServiceRemover`'s
  refusals). The agent records the turn's requestor id and request number in `AgentSession` and answers with
  `sendReply(requestorId, requestNumber, msg)` from any later transaction: each AgentNotification is an intermediate
  reply, the AgentReply closes it (several replies to one request PROVEN on 4.0.669); a refused request is answered
  through the request itself, and one that is not a request is logged, never `sendReply`'d (that stops the engine).
  `AgentCalls` and the agent's peer asks keep their session+turn correlation and send on `<service>-to-<agent>` with
  the metadata stamped inline (no dependency on `RequestReply`, which a single-agent app's agent lacks); replies come
  back on `<service>-replies`. The agents bus now carries ONLY `agent-broadcast`. ⚠️ **A caller's AgentCalls handlers
  must be in Main BEFORE request-reply is enabled**: enabling adds a generic reply handler for any reply type Main does
  not handle yet, which took AgentReply from AgentCalls, so every webservice ask timed out (the gate caught it).
  ⚠️ `AgentServiceTest` reads results from replicated state, so it never proved replies reach a caller:
  `AgentCallerTest` does. The text below describes the RUMI-591 calling helper, still current except where it names
  the agents bus.
- **Every service is an agent caller (RUMI-591), with NO operation** (Girish, 2026-12-18): `AgentCallers` runs
  inside `add_service`/`remove_service`. The first agent joins every other service to `<app>-agents`
  (`agent-replies`, filter `requester=<service>`); a service added later joins on creation; the last agent's removal
  takes the joins out (`isCallerJoin`: exactly `agents` unjoined plus `agent-replies`, so an agent's own join, which also has `agent-broadcast`, is never touched) and leaves the
  code. Generated per caller: `<service>.agents.AgentCalls` (marker `// @agent-calls`, never overwritten) and
  handlers in `Main`. ⚠️ **Rumi rule (Girish): a service SENDS only on channels listed under that bus in its app
  config's `<messaging>`, and RECEIVES only on channels it also JOINS.** The caller's join therefore lists `agents`
  with `join="false"` (send only; joining would deliver every agent's requests to it) and `agent-replies` joined
  with its `requester=` filter. Listing only `agent-replies` failed at send time with "outbound channel cannot be
  null" (the gate caught it). **What the joins change is REPORTED (RUMI-594):**
  `ServiceBuilder.getOtherServicesChanged()` (the most recent `createService` call; absolute paths; a noop when nothing
  else changed), REST `add_service`'s `otherServicesChanged` (the service's fields stay at the top level through
  `@JsonUnwrapped`; absent for a noop, UNLESS its reason names what was `Left out:` (RUMI-642, review of #65); a service that cannot be read back is an error, never `{}`), passed through by the
  Dev MCP. ⚠️ The CLI does NOT print it yet: `rumi dev service add` discards the builder; n5-rumi-cli-developer
  adds it at the 1.0.33 pin. Only adding an agent
  changes OTHER services; a service added later changes no other module, but the shared config.xml gains its buses to
  every agent, and the report says so (RUMI-691; it used to report nothing). A second agent's report also says it was
  enabled for request-reply with the agents already there. ⚠️ A webservice sends THROUGH THE ENGINE (`ask` injects; `onAgentRequest` forwards) never from
  the REST thread. Gate: `AgentCallerTest` (a 40000-char answer whole, a call to no agent times out).
- **Configuration (RUMI-561):** `AgentEditor` (REST `GET/PUT /v1/services/{name}/agent`) edits model,
  maxTurns, allowedTools (global env entries whose keys it reads from the connector descriptor), purpose
  (`AGENT_PURPOSE`) and the system prompt (Dev MCP `get_agent_config` / `update_agent_config`, and
  `add_service type=agent`), refusing bad values before writing, and reading everything that can
  fail before writing any file. `ServiceRemover` removes those env entries with the agent. The gate configures its assistant
  through it and a stub `whoami:` turn proves the process received the settings. Stub prompts the gate uses:
  `slow:` `pause:` `big:` `noise:` `die-once:` `die-always:` `peers:` `ask:<peer>:<q>` `whoami:`.

## Key Design Decisions

- **Three modules, not one.** Each serves a different consumer shape.
  Bundling them would force the CLI to pull unused REST/MCP dependencies.
- **SDK is the source of truth.** REST and MCP are both thin layers on
  the SDK — no logic lives in them that isn't in the SDK.
- **CLI consumes the SDK directly.** No "CLI calls REST" pattern; the
  CLI must work offline and without a running service.
- **REST service is canonical Rumi stack.** Mgmt-Agent-style packaging
  and lifecycle, Datafye-API-REST-style resource classes. This gives us
  AMI-bake, systemd, auto-upgrade, HK2 DI, AepEngine access for free.
- **MCP wraps REST, not the SDK directly.** Keeps the Python code tiny
  (optionally auto-generated from OpenAPI) and lets any consumer choose
  REST-direct or MCP without feature asymmetry.
- **Runtime tool namespace `rumi-dev`.** The MCP server registers itself
  under that short prefix so tools appear as `mcp__rumi-dev__<tool_name>`.
  The directory name `nvx-rumi-appbuilder-mcp` is engineering convenience;
  the runtime namespace is for prompt readability.

## Relationship to Sister Projects

- **`nvx-rumi-cli`** — direct consumer of the SDK via Maven dependency
  (`nvx-rumi-appbuilder-sdk`).
- **Rumi Support Agent** (`nvx-rumi-agents/nvx-rumi-support-agent`) —
  consumes the MCP (or can go REST-direct if it wants). Agent installer
  fetches and installs both the REST service and the MCP server as
  sibling systemd units.
- **Sutra Agent** (`nvx-sutra/nvx-sutra-agent`, future) — same Dev MCP
  consumer, but framed as a primary build surface rather than a fallback
  tool.
- **Rumi Management Agent** (`nvx-rumi-management/rumi-agent`) —
  architectural template for the REST service's packaging, lifecycle, and
  deployment surface.
- **Datafye API REST service** (`github/datafye-platform/datafye-api/
  datafye-api-rest`) — architectural template for the REST resource
  class structure and HK2 wiring.
- **Rumi Docs MCP server** (GitBook-hosted, separate product) — the
  "learn about Rumi" complement. Not a dependency; called out here so
  the scope boundary is explicit.

## Branch Strategy

- `develop` — active development
- `main` — stable releases
- `1.0` — the current release line; 1.0.x releases are cut here
  (released `1.0.28` as of this writing). Release tags are
  `rumi-appbuilder-<version>`.
- **The three branches are kept in lockstep.** After pushing to `develop`,
  fast-forward `1.0` and `main` to it and push both.
- ⚠️ **The snapshot build tracks `1.0`, not `develop`.** The VCS root for
  `RumiGroup_Dev_..._10snapshot` resolves `build.appbuilder.branch = 1.0`,
  so a push to `develop` alone triggers **nothing** — no build, no error,
  silence. Always fast-forward `1.0` (and `main`) after pushing `develop`.
- `feature/connector-and-webservice-services` — **merged (fast-forward) into
  both `1.0` and `main`, deleted, and pushed.** Its work is now on `1.0` and
  `main`: webservice + generic `connector` service types (csvwriter renamed),
  connector snap-in, the in-process test harness + `/test-the-builder` skill,
  and the **complete model-editing epic** (slices 1–4). Model-editing operations
  shipped: field and api-operation editing; ROE-scoped message add/remove;
  embedded `<entity>` CRUD in ROE & service-message models; collections;
  entity-level attributes (`asEmbedded`); field-type normalization (canonical
  ADML scalar names); referential-safety-on-remove (blocks dangling
  field/collection/operation/handler references unless forced); and app-global
  factory-id never-reuse via the `.rumi-factory-ids` ledger. Ids are never
  reused — removals leave an `id=N reserved` tombstone (`ModelIdAllocator`).

## Milestone Version Bumps

When picking up a new Rumi milestone, **only `nvx.rumi.version` in the root
`pom.xml` changes.** It lives in the parent `<properties>` because it drives
two things now: the REST service's Rumi dependency, and the SDK's build-time
unpack of the `x-ddl`, `x-adml` and `x-asml` schemas (RUMI-377). The schemas
are no longer checked in, so they follow that one line automatically and
cannot drift.

`mvn -Pneeve versions:update-properties` makes that edit correctly — the root
POM configures the plugin so it updates this property and nothing else. Confirm
the line actually moved before committing; see the caveats below for why.

Everything else in `nvx-rumi-appbuilder-rest/pom.xml`'s `<properties>` block
is effectively locked:

| Property | Locked at |
|---|---|
| `jetty.version` | `12.0.36` |
| `jersey.version` | `3.1.11` |
| `jackson.version` | `2.18.11` |
| `swagger.version` | `2.2.36` |
| `slf4j.version` | `2.0.16` |

"Locked" means *a milestone bump does not touch these*, not *these never
move*. A deliberate security bump is a different thing and is expected: jetty
and jackson were bumped for RUMI-381 to clear 14 Dependabot alerts. Two rules
make that safe. Stay within the same minor line, so the bump cannot cross a
Jakarta baseline the way jersey `4.0.0-M2` would. And edit the properties by
hand — `versions:update-properties` is now configured so it *cannot* reach
them, for the reason below.

⚠️ **The webservice service template has its own `jetty.version`**, in
`nvx-rumi-appbuilder-sdk/src/main/resources/templates/maven/service/webservice/sr/{{ServiceArtifactId}}/pom.xml`.
That one is the POM of *generated apps*, so it ships to users and needs
bumping too — it had drifted nine patch releases behind the REST service's own
pin before anyone noticed. `ci/verify-generated-app.sh` is what proves such a
bump has not broken generated apps: it boots a scaffolded webservice and
exercises the HTTP round trip.

⚠️ **Jackson is pinned in the app's PARENT pom, not in a service** (RUMI-569, then RUMI-581). The generated
parent declares `jackson.version` and imports `jackson-bom` **first** in its `dependencyManagement` (when two
imported BOMs manage the same artifact, the first wins). Without a pin a generated webservice took whatever
Jersey's JSON module brought (2.15.3 with Jersey 3.1.5), which carried known advisories that **Dependabot
cannot see**, because the dependency is transitive. The BOM aligns every Jackson module, not just databind.
**`TemplatePinSyncTest` fails the build if the parent template's `jackson.version`, or
`ServiceBuilder.JACKSON_VERSION`, differs from the REST service's, or if a service template pins Jackson
again**, so a security bump has to move the REST pom, the parent template and that constant together. The
webservice template's `jetty.version` is synced the same way. (Its `jersey.version`, 3.1.5, is not: it has
drifted from the REST service's 3.1.11 and is a separate decision.)

⚠️ **A BOM imported in one module manages that module only** (RUMI-581). RUMI-569 put the import in the
webservice's pom. The webservice module then showed 2.18.11, but the **-system module**, which depends on it
and is what the XAR and `run-in-process.sh` build their classpath from, resolves its own versions and took
Jersey's 2.15.3. So the app that ran still carried the advisories. The release gate missed it because its app's
agent services declared `jackson-databind` directly, and Maven takes the nearest declaration: databind came out
right by luck, while **jackson-annotations stayed at 2.15.3 beside it**, a mixed set nobody looked at. Now
`verify-generated-app.sh` reads **every** module's dependency tree and the jars in the XAR, scaffolds an app
whose only service is a webservice (the case that failed), and runs `JacksonJsonTest` in the -system module.
**Check a version where it runs, not where it is declared.** ⚠️ `dependency:tree -DoutputFile=<one file>` with
`-DappendOutput=true` still leaves only the LAST module's tree (each module rewrites it), so a check over it
reads -system alone while claiming to read them all. The gate writes one file per module and requires as many
trees as the app has modules plus its parent.

**Apps generated before RUMI-581:** adding a webservice or an agent adds the import to the app's parent
(`ServiceBuilder.ensureParentManagesJackson`), keeping a developer's own `jackson.version`. It must: those
templates declare Jackson with no version, so an agent's `jackson-databind` would not even resolve. A
processor, driver or connector leaves the parent's Jackson alone.

⚠️ **What resolves where.** `nvx-rumi-kernel` declares `jackson-databind` **2.12.7.1** (with core 2.12.7). The
parent's import moves the kernel to 2.18.11 in **every** module of a generated app, ahead of Rumi core's own
move (RUMI-402, whose floor is also 2.18.11). Measured on Rumi 4.0.669 (`JacksonJsonTest`): a message with an
enum, an embedded entity, arrays and binary data writes **byte-identical JSON** on 2.12.7.1, 2.12.7, 2.15.3 and
2.18.11, reads back, and a 16 MB binary field round-trips on both 2.12.7.1 and 2.18.11. Jackson 2.15+
enforces `StreamReadConstraints` (string length, nesting depth, number length), so a kernel JSON path given a
very large *string* could still throw `StreamConstraintsException` where 2.12 did not; a binary field did not.

### Why the versions plugin is configured the way it is

The root POM's `pluginManagement` constrains `versions-maven-plugin` to a
single property. Both halves of that configuration are load-bearing.

⚠️ **Auto-linking cannot find `nvx.rumi.version` on its own.** The property is
declared in the root POM, but the dependency that uses it
(`com.neeve:nvx-rumi`) is declared in `nvx-rumi-appbuilder-rest`. The plugin
associates properties with dependencies *within a project*, so at the
aggregator it saw a property with nothing to link and skipped it — silently,
with `BUILD SUCCESS` and no mention of the property at all. The failure mode is
nasty precisely because it is quiet: on the 4.0.640 milestone the bump appeared
to succeed while leaving App Builder pinned to 4.0.637, and only a manual check
of the diff caught it. The explicit `<properties>` association is that missing
link. **A silent no-op looks exactly like a no-op that was correct** — after a
milestone bump, confirm the property actually moved rather than trusting the
exit code.

⚠️ **`versions-maven-plugin` is pinned at 2.1 by `nvx-os-parent`**, which
predates `ignoredVersions`, so it cannot be told to skip pre-releases and will
happily select milestone and alpha artifacts. On the 4.0.637 run it proposed
jersey `4.0.0-M2` (a **milestone**) and slf4j `2.1.0-alpha1` (an **alpha**),
alongside jetty `12.1.11`, jackson `2.22.1`, and swagger `2.2.52`; on 4.0.640 it
proposed the same again. `<includeProperties>nvx.rumi.version</includeProperties>`
is the fix available at 2.1 — rather than filtering out bad *versions*, it
narrows the plugin to the one *property* a milestone is allowed to move. The
locked pins are now unreachable by the goal, so they can no longer be swept into
a bump commit by accident.

The trade-off: `versions:display-property-updates` honours the same parameter,
so it will no longer report available jetty/jackson/etc. updates. Dependabot is
the mechanism for that visibility, and it is what drove RUMI-381.

**Review the full `git diff` before committing a version bump** — the bump
commit should touch exactly one line.

## Git Commits

Do not include `Co-Authored-By` trailers in commit messages.
