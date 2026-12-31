"""MCP server registration for the Rumi App Builder.

Each tool is a typed wrapper around one REST endpoint. We deliberately
keep the surface flat — every tool maps 1:1 to a REST call so the
semantics stay identical across CLI, REST, and MCP.

Tool naming convention: ``<verb>_<noun>`` for reads (``list_services``,
``get_app``) and ``<verb>_<noun>`` for writes
(``add_service``, ``remove_handler``), matching the CLI verb shape.
Runtime MCP namespace is ``rumi-dev`` (set via the FastMCP constructor),
so clients see tools as ``mcp__rumi-dev__list_services`` etc.
"""

from __future__ import annotations

import asyncio

from typing import Any

from mcp.server.fastmcp import FastMCP
from mcp.types import ToolAnnotations

from .client import AppBuilderClient
from .usage import ToolUsage


# Verbs that CHANGE the app. Kept in step with the prefix list in
# tests/test_tool_coverage.py::test_mutating_tools_use_a_mutating_http_method --
# that test proves the verb matches the HTTP method on the wire, and these
# annotations then describe the same fact to a client. A new verb belongs in
# both; neither list can derive itself.
# compile_ (RUMI-416) is here because it is not read-only (it writes build output under the app's
# target/ directories) yet is idempotent and destroys nothing.
# enable_/disable_ (RUMI-666): enabling request-reply is an idempotent change; disabling removes generated code.
_MUTATING_PREFIXES = ("add_", "apply_", "create_", "update_", "set_", "rename_",
                      "deprecate_", "snap_", "compile_", "enable_")
_DESTRUCTIVE_PREFIXES = ("remove_", "delete_", "disable_")
_READ_ONLY_PREFIXES = ("list_", "get_", "inspect_", "validate_", "describe_")


def _annotations_for(name: str) -> ToolAnnotations:
    """Derive a tool's annotations from its name.

    The surface's naming convention is load-bearing and already enforced, so it
    is the honest source for this: `list_`/`get_` read, `remove_`/`delete_`
    destroy, `add_`/`update_` change. A tool outside the convention gets the
    conservative answer -- NOT read-only, NOT idempotent -- because a wrong
    `readOnlyHint` is worse than none: it invites a client to call something
    freely that writes to the user's app.

    `openWorldHint` is False for every derived annotation (send_xar, which reaches N5 Cloud, is annotated
    by hand). Every other tool acts on one app directory on this machine.
    """
    read_only = name.startswith(_READ_ONLY_PREFIXES)
    destructive = name.startswith(_DESTRUCTIVE_PREFIXES)
    mutating = name.startswith(_MUTATING_PREFIXES)
    return ToolAnnotations(
        readOnlyHint=read_only,
        # Only meaningful when readOnlyHint is false; stated explicitly rather
        # than left None so a client does not have to infer it.
        destructiveHint=destructive if not read_only else False,
        # Idempotent where this surface genuinely is: a remove of something
        # absent is a no-op, and the add/update operations are documented
        # idempotent (an equivalent edit returns noop rather than duplicating).
        idempotentHint=read_only or destructive or mutating,
        openWorldHint=False,
    )


def build_server(base_url: str | None = None) -> FastMCP:
    """Create and configure the MCP server.

    Exposed as a function so tests and alternate entry points can build
    a server wired to a different REST base URL without touching env
    vars.
    """
    rest = AppBuilderClient(base_url=base_url)
    mcp = FastMCP("rumi-dev")
    usage = ToolUsage()

    def tool(annotations: ToolAnnotations | None = None) -> Any:
        """Register a tool, count its calls, and annotate it.

        Stands in for ``@mcp.tool()`` on every app-building tool below, so
        adoption is recorded centrally rather than at 59 call sites (RUMI-415).

        ANNOTATIONS ARE DERIVED FROM THE NAME, not written per tool, for the
        same reason: 59 hand-written annotation blocks is 59 chances to drift,
        and the naming convention on this surface is already enforced -- a tool
        whose verb disagrees with its HTTP method fails
        ``test_mutating_tools_use_a_mutating_http_method``. Pass `annotations`
        explicitly for a tool the convention does not describe.

        Why annotate at all: a client sees name, description and schema, which
        says nothing about whether a call is safe to try or will delete
        something. ``readOnlyHint`` is what lets an agent explore this surface
        instead of guessing from the prompt, which is the whole of RUMI-415.
        """

        def decorate(fn: Any) -> Any:
            usage.register(fn.__name__)
            return mcp.tool(annotations=annotations or _annotations_for(fn.__name__))(
                usage.counted(fn)
            )

        return decorate

    # ---- Apps --------------------------------------------------------

    @tool()
    def list_apps(under: str) -> list[str]:
        """List every Rumi app scaffolded under the given parent directory.

        Args:
            under: Absolute path to a directory to scan.
        """
        return rest.get("/v1/apps", {"under": under})

    @tool()
    def get_app(app_root: str) -> dict[str, Any]:
        """Return metadata for a scaffolded Rumi app (package, groupId, Rumi versions, encoding, messaging provider)."""
        return rest.get("/v1/apps/info", {"app_root": app_root})

    @tool()
    def create_app(
        app_name: str,
        app_dir: str,
        package_name: str,
        group_id: str,
        artifact_prefix: str,
        rumi_version: str | None = None,
        rumi_bindings_version: str | None = None,
        rumi_mgmt_version: str | None = None,
        encoding_type: str = "QUARK",
        messaging_provider: str = "ACTIVEMQ",
        build_tool: str = "MAVEN",
        include_samples: bool = False,
        artifact_id: str | None = None,
    ) -> dict[str, Any]:
        """Scaffold a new Rumi app. Returns the resolved AppParams so the caller knows where the app landed on disk.

        By default the scaffold contains no worked example code, so you can start
        writing the real application immediately rather than deleting demo
        messages and handlers first. The choice is recorded in the app and
        inherited by every service you add later. Pass include_samples=True only
        if you want the illustrative examples: an echo request answered from
        state, a processor `echo` operation another service can call, a driver's
        sending thread and a connector's alarm loop. Either way a webservice
        starts with /health only; its endpoints come from add_rest_endpoint.

        artifact_id names the Maven artifacts explicitly. Left unset it is derived
        from app_name, which strips punctuation and spaces and so stutters against
        its own prefix: app_name="Paywhere Prospect Portal" with
        artifact_prefix="paywhere" derives `paywhere-paywhereprospectportal`, and
        the only way back is to delete the app and start again. The derived value
        is in this call's result either way -- READ IT before building on the app.

        The scaffold also includes a SUPPORTED WAY TO RUN the app:
        `./run-in-process.sh` at the app root starts every service in ONE process
        under the `test` runtime profile, in seconds, with no broker, no Docker
        and no `mvn install`. Use it to put a running app in front of someone.
        Do not build a launcher of your own -- a plain `java -cp` needs a
        classpath that cannot be assembled without `mvn install`, which is why
        hand-rolled launchers here end up as a JUnit class pretending to be an
        application.

        Pass extra JVM flags straight through, e.g. to move a port something
        else already holds: `./run-in-process.sh -Dmyapp.local.web.http.port=8188`.

        That is ONE of three ways to run, and the names are not interchangeable:
        `in-process` is the above; `local` means `rumi cloud local`, a Docker
        deployment that PROVES the `cloud` profile before promotion and is a
        verification step rather than a preview; `cloud` is the real deployment.
        The generated README states all three. Never call the in-process runner
        "local".

        rumi_version is OPTIONAL and defaults to the Rumi version this App
        Builder was built against, which is the one its templates and release
        gates are proven on. Leave it unset unless the app must match an
        existing Rumi deployment; do not go looking for a version in the docs.
        rumi_bindings_version follows rumi_version when unset.

        rumi_mgmt_version is OPTIONAL and defaults to the Rumi Management
        version this App Builder was built against, which is a published one.
        Leave it unset unless you have a reason. If you do set it, set it to a
        version that EXISTS: the generated `-system` module runs
        nvx-rumi-xar-maven-plugin at this version, so a version that does not
        resolve lets the app compile and then fails it minutes later in
        packaging, with an error that reads like a broken repository and names
        nothing to do with this call.

        The scaffold also carries `./find-class.sh`: Rumi is ~40 jars and the
        package name does not name the artifact, so when a Rumi type will not
        resolve, `./find-class.sh RogXStringMap` prints the artifact and the
        <dependency> block to paste. It reads the local Maven repo and starts no
        build. Do not scan the jars yourself.
        """
        return rest.post(
            "/v1/apps",
            json={
                "appName": app_name,
                "appDir": app_dir,
                "packageName": package_name,
                "groupId": group_id,
                "artifactPrefix": artifact_prefix,
                "rumiVersion": rumi_version,
                "rumiBindingsVersion": rumi_bindings_version,
                "rumiMgmtVersion": rumi_mgmt_version,
                "encodingType": encoding_type,
                "messagingProvider": messaging_provider,
                "buildTool": build_tool,
                "includeSamples": include_samples,
                "artifactId": artifact_id,
            },
        )

    # ---- Services ----------------------------------------------------

    @tool()
    def list_services(app_root: str) -> list[dict[str, Any]]:
        """List every service (processor, driver, connector, webservice, agent) in an app."""
        return rest.get("/v1/services", {"app_root": app_root})

    @tool()
    def get_service(app_root: str, name: str) -> dict[str, Any]:
        """Return a single service with rolled-up handlers, messages, state entities, and collections."""
        return rest.get(f"/v1/services/{name}", {"app_root": app_root})

    @tool()
    def add_service(
        app_root: str,
        name: str,
        type: str,
        ha_model: str | None = None,
        clustered: bool = False,
        partitions: int = 1,
        include_samples: bool | None = None,
        purpose: str | None = None,
    ) -> dict[str, Any]:
        """Scaffold a new service. Type is processor|driver|connector|webservice|agent|credential (the app's one credential service, RUMI-644: it sources each user's connector credentials, state-replicated, one partition). ha_model is STATE_REPLICATION or EVENT_SOURCING. ha_model and clustered/partitions apply to the clusterable types (processor, webservice, agent).

        The two HA models keep state differently. STATE_REPLICATION (the default): state is modelled in the
        service's state.xml, Rumi replicates its changes, and each handler receives the state root as its second
        parameter. EVENT_SOURCING (processor and webservice only): state is plain Java, the fields of the service's
        Main.java, and Rumi replicates the inbound messages instead, so a backup and a restarted member rebuild the
        state by processing them again. Such a service has no state model (the state-entity, state-field and
        collection tools refuse it), its handlers take the message only, and they must be deterministic: no clock
        (use the engine's getEngineTime()), no random numbers, no environment, files, databases or calls out; read
        those outside the handler and put the value in the message. get_service reports each service's haModel.

        An agent is an AI agent (the Claude Agent SDK) driven by Rumi messages: other services and agents send
        it AgentRequest messages addressed by its name, and it answers with AgentNotification and AgentReply. It
        is state replication with one partition (clustered gives it a backup that takes over, conversations
        included). Its agents can list and ask each other for help. Set its model, turns, tools, purpose and
        system prompt with update_agent_config.

        In an app that has an agent, every service can call agents: adding an agent enables every other service
        for request-reply with it and gives each generated calling code (see the rumi-dev://guide/agents
        resource). The result's otherServicesChanged lists those edits to other services, and is absent when
        none were made.

        purpose: what the service is for, in a sentence or two (at most 500 characters, one paragraph, never a
        secret). Agents allowed to call the service are shown it beside what its api.xml and the ROE documentation
        say, so write what it is FOR; what it does with each message belongs in the ROE documentation. Change it
        later with set_service_purpose.

        Whether the service carries worked example code follows the app: create_app records that choice
        and every service added later inherits it, so leave include_samples unset. An app made by
        create_app here has none by default -- just the wiring (injection points, state factory, HTTP
        server lifecycle) and the javadoc explaining each contract. Pass include_samples=True or False
        only to depart from the app's choice for this one service. A sample processor
        also gets an `echo` operation in its api.xml, with <Service>EchoRequest
        and <Service>EchoResponse in the shared ROE model (refused if those names
        are taken), so a webservice can call it through add_service_client. A
        webservice has no REST endpoints beyond /health: add them with
        add_rest_endpoint.
        """
        return rest.post(
            "/v1/services",
            params={"app_root": app_root},
            json={
                "name": name,
                "type": type,
                "haModel": ha_model,
                "clustered": clustered,
                "partitions": partitions,
                "purpose": purpose,
                "includeSamples": include_samples,
            },
        )

    @tool()
    def get_agent_config(app_root: str, name: str) -> dict[str, Any]:
        """Return an agent service's configuration: model, maxTurns, allowedTools, purpose (what it tells the other agents it is for) and systemPrompt. Refused for a service that is not an agent."""
        return rest.get(f"/v1/services/{name}/agent", {"app_root": app_root})

    @tool()
    def update_agent_config(
        app_root: str,
        name: str,
        model: str | None = None,
        max_turns: int | None = None,
        allowed_tools: list[str] | None = None,
        purpose: str | None = None,
        system_prompt: str | None = None,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Change an agent service's configuration; give only what changes. model is a Claude model id (e.g. claude-opus-5-5). max_turns caps the model's turns per request (1-1000). allowed_tools are the Claude Code tools it may use without asking (e.g. Read, WebFetch, "Bash(git status:*)"); an empty list allows none, and its peer tools are always allowed. purpose is one line, at most 500 characters, that other agents see when they list their peers. system_prompt replaces the whole system prompt. An invalid value is refused before anything is written."""
        return rest.put(
            f"/v1/services/{name}/agent",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={
                "model": model,
                "maxTurns": max_turns,
                "allowedTools": allowed_tools,
                "purpose": purpose,
                "systemPrompt": system_prompt,
            },
        )

    @tool()
    def remove_service(app_root: str, name: str, dry_run: bool = False) -> dict[str, Any]:
        """Orchestrated service removal: module dir, parent POM, system POM dep, config fragments, factory IDs. Refused while a webservice holds a client for the service (remove_service_client first). Removing a webservice removes its own service clients. Removing a sample processor removes its echo messages from the ROE model, unless code elsewhere still uses them; the reason then says where."""
        return rest.delete(
            f"/v1/services/{name}",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
        )

    # ---- Handlers ----------------------------------------------------

    @tool()
    def list_handlers(app_root: str, service: str, include_body: bool = False) -> list[dict[str, Any]]:
        """List a service's @EventHandler methods. Bodies are omitted unless include_body is true - a listing answers what handlers exist; ask get_handler for one body rather than dumping every one."""
        return rest.get(
            f"/v1/services/{service}/handlers",
            {"app_root": app_root, "include_body": str(include_body).lower()},
        )

    @tool()
    def get_handler(app_root: str, service: str, method: str) -> dict[str, Any]:
        """Return a single handler's definition AND its body, verbatim and without the enclosing braces. Hand the body back to update_handler unchanged and the file is byte-identical."""
        return rest.get(
            f"/v1/services/{service}/handlers/{method}", {"app_root": app_root}
        )

    @tool()
    def add_handler(
        app_root: str,
        service: str,
        method: str,
        message_type: str,
        body: str | None = None,
        imports: list[str] | None = None,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Add an @EventHandler method. body is the Java method body (without braces); None inserts an empty TODO body. The handler's parameters are `message` (the handled message) and, when the service class is state-replicated and declares its state factory (a scaffolded processor or webservice is), `repository`: the service's replicated state root, which Rumi passes in. Read and mutate state through `repository` in the body; do not fetch it from the engine (a body that declares `repository` or calls getApplicationState is refused). Other services (driver, connector) get `message` only; get_handler shows the signature written. The handled message type and any OTHER type from the app's own models that the body names are imported for you, resolved from the models so nothing is guessed -- a request handler that builds a <Service>Response needs no action. imports is for types outside the models the body uses (a java.util collection, say), same contract as add_rest_endpoint."""
        return rest.post(
            f"/v1/services/{service}/handlers",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={
                "method": method,
                "messageType": message_type,
                "body": body,
                "imports": imports,
            },
        )

    @tool()
    def update_handler(
        app_root: str,
        service: str,
        method: str,
        body: str,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Replace an existing @EventHandler method's body, leaving its signature and the rest of the file untouched. This is how you change what a handler does - do not edit Main.java by hand. Idempotent; an unchanged body is a no-op. Rejects a body that does not parse and leaves the file as it was. body is the Java method body without braces; "" empties the handler. The body can use only the parameters the handler already declares: `repository` exists only in a handler whose signature takes it (handlers added before App Builder 1.0.29 take `message` alone). To give such a handler the state parameter, remove it and add it again with add_handler."""
        return rest.put(
            f"/v1/services/{service}/handlers/{method}",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"body": body},
        )

    @tool()
    def remove_handler(
        app_root: str, service: str, method: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Remove an @EventHandler method from a service's Main.java."""
        return rest.delete(
            f"/v1/services/{service}/handlers/{method}",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
        )

    # ---- Connectors --------------------------------------------------

    @tool()
    def list_connectors(app_root: str, service: str) -> list[dict[str, Any]]:
        """List the custom connectors (Rumi message-bus bindings) snapped into a service."""
        return rest.get(f"/v1/services/{service}/connectors", {"app_root": app_root})

    @tool()
    def get_connector(app_root: str, service: str, name: str) -> dict[str, Any]:
        """Return a single connector with its class, connector bus, and inbound channel."""
        return rest.get(
            f"/v1/services/{service}/connectors/{name}", {"app_root": app_root}
        )

    @tool()
    def add_connector(
        app_root: str, service: str, name: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Snap a custom connector into a service: a Connector class, a connector:// bus binding, and the app messaging reference. Idempotent."""
        return rest.post(
            f"/v1/services/{service}/connectors",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"name": name},
        )

    @tool()
    def remove_connector(
        app_root: str, service: str, name: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Remove a connector: delete its Connector class, the bus binding, and the app messaging reference."""
        return rest.delete(
            f"/v1/services/{service}/connectors/{name}",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
        )

    # ---- REST endpoints and service clients ---------------------------

    @tool()
    def list_rest_endpoints(app_root: str, webservice: str) -> list[dict[str, Any]]:
        """List the REST endpoints on a webservice (method and path). Bodies are omitted; use get_rest_endpoint for one body. Refused if the name is not a webservice."""
        return rest.get(f"/v1/services/{webservice}/rest-endpoints", {"app_root": app_root})

    @tool()
    def get_rest_endpoint(app_root: str, webservice: str, method: str, path: str) -> dict[str, Any]:
        """Return one REST endpoint with its body verbatim. Hand the body back to update_rest_endpoint unchanged and the file is byte-identical."""
        return rest.get(
            f"/v1/services/{webservice}/rest-endpoints/{method.upper()}",
            {"app_root": app_root, "path": path},
        )

    @tool()
    def add_rest_endpoint(
        app_root: str,
        webservice: str,
        method: str,
        path: str,
        body: str,
        imports: list[str] | None = None,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Add a REST endpoint to a webservice: method (GET|POST|PUT|PATCH|DELETE), path (a JAX-RS template such as /orders/{orderId}), and body, the Java code of the method without its braces, like add_handler. The method receives `uri` (UriInfo), each {path parameter} as a String, and `body` (String) for POST/PUT/PATCH, and returns a JAX-RS Response. In the body: `RestJson.read(uri, body, Msg.create())` fills a message from the request; `RestJson.reply(msg)` renders one; request-reply with the webservice's own engine is `_engineProvider.getEngine().injectRequestAndWaitForReply(request, timeoutMs)`; request-reply with ANOTHER service is `<Service>Client.get().<operation>(request)` and needs add_service_client first (a body naming a missing client is refused). imports: fully qualified types the body uses."""
        return rest.post(
            f"/v1/services/{webservice}/rest-endpoints",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"method": method, "path": path, "body": body, "imports": imports or []},
        )

    @tool()
    def update_rest_endpoint(
        app_root: str,
        webservice: str,
        method: str,
        path: str,
        body: str,
        imports: list[str] | None = None,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Replace an existing REST endpoint's body, leaving its signature and the rest of the file untouched. This is how you change what an endpoint does."""
        return rest.put(
            f"/v1/services/{webservice}/rest-endpoints/{method.upper()}",
            params={"app_root": app_root, "path": path, "dry_run": str(dry_run).lower()},
            json={"body": body, "imports": imports or []},
        )

    @tool()
    def remove_rest_endpoint(
        app_root: str, webservice: str, method: str, path: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Remove a REST endpoint from a webservice. Service clients stay; remove them with remove_service_client."""
        return rest.delete(
            f"/v1/services/{webservice}/rest-endpoints/{method.upper()}",
            params={"app_root": app_root, "path": path, "dry_run": str(dry_run).lower()},
        )

    @tool()
    def list_service_clients(
        app_root: str, webservice: str | None = None, service: str | None = None
    ) -> list[dict[str, Any]]:
        """List service clients. With webservice: the clients it holds (the service each calls, its class, and its methods); refused if the name is not a webservice. With service: who calls that service, i.e. every webservice holding a client for it, whose generated client a change to its api.xml (renaming or removing an operation) breaks; methods are omitted there. Give both to check one pair. At least one is required."""
        if webservice:
            params = {"app_root": app_root}
            if service:
                params["service"] = service
            return rest.get(f"/v1/services/{webservice}/service-clients", params)
        # with neither, the REST service refuses it, so the rule lives in one place
        return rest.get("/v1/service-clients", {"app_root": app_root, "service": service})

    @tool()
    def get_service_client(app_root: str, webservice: str, service: str) -> dict[str, Any]:
        """Return a webservice's client for one service: its class and its methods, one per operation of that service's api.xml."""
        return rest.get(f"/v1/services/{webservice}/service-clients/{service}", {"app_root": app_root})

    @tool()
    def get_allowed_engines(app_root: str, agent: str) -> dict[str, Any]:
        """Return the engines an agent may call: engine name to the messages it may send it."""
        return rest.get(f"/v1/services/{agent}/allowed-engines", {"app_root": app_root})

    @tool()
    def set_allowed_engines(
        app_root: str, agent: str, engines: dict[str, list[str]], dry_run: bool = False
    ) -> dict[str, Any]:
        """Set exactly which engines (services with no agent in them) an agent may call, and which messages it may send each: {"orders": ["LookupOrder", "CancelOrder"]}. Each message must be in ROE and taken by the engine: the request of one of its api.xml operations (the agent asks it with ask_engine and gets the reply) or a message one of its handlers takes (sent one way with send_engine). Enables request-reply with each engine; at every build the agent gets each engine's purpose and api.xml. An empty map allows none. Give every engine a purpose (set_service_purpose) and document its messages in ROE: that is what the agent reads. See rumi-dev://guide/request-reply."""
        return rest.put(
            f"/v1/services/{agent}/allowed-engines",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"engines": engines},
        )

    @tool()
    def get_service_purpose(app_root: str, service: str) -> dict[str, Any]:
        """Return a service's purpose: what it is for, in a sentence or two. Absent when it has none."""
        return rest.get(f"/v1/services/{service}/purpose", {"app_root": app_root})

    @tool()
    def set_service_purpose(app_root: str, service: str, purpose: str | None, dry_run: bool = False) -> dict[str, Any]:
        """Set what a service is for, in a sentence or two, for any service type (empty clears it). Agents allowed to call the service are shown it beside its api.xml operations and the ROE documentation of their messages. Refused whole, never stored cut: at most 500 characters, one paragraph, and never a secret."""
        return rest.put(
            f"/v1/services/{service}/purpose",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"purpose": purpose},
        )

    @tool()
    def add_service_client(
        app_root: str, webservice: str, service: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Prepare a webservice for request-reply with another service. Required before any REST endpoint body calls that service. Writes the client class, the Maven dependency, the service's client bus and the client's config. The reason says how to call it, e.g. OrderProcessorClient.get().lookupOrder(request). One-way messages to a service need no client; calling the webservice's own engine needs none either. Idempotent."""
        return rest.post(
            f"/v1/services/{webservice}/service-clients",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"service": service},
        )

    @tool()
    def remove_service_client(
        app_root: str, webservice: str, service: str, force: bool = False, dry_run: bool = False
    ) -> dict[str, Any]:
        """Remove a webservice's client for a service, with its dependency and config. Refused while code in the webservice still uses it, unless force."""
        return rest.delete(
            f"/v1/services/{webservice}/service-clients/{service}",
            params={"app_root": app_root, "force": str(force).lower(), "dry_run": str(dry_run).lower()},
        )

    # ---- Async request-reply between services (RUMI-666) -------------

    @tool()
    def list_request_reply_targets(app_root: str, service: str) -> list[dict[str, Any]]:
        """List the services a service is enabled to send requests to: each target's engine, the bus the requests go out on, the generated class, and the operations it offers."""
        return rest.get(f"/v1/services/{service}/request-reply-targets", {"app_root": app_root})

    @tool()
    def enable_request_reply_with(
        app_root: str, service: str, target: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Prepare a service (any type, including an agent) to send requests to another service and get the replies WITHOUT blocking, with Rumi's own request-reply. Required before a handler sends a request to another service and waits for its answer. Writes the bus to the target, a <Target>Requests class with a method per operation in the target's api.xml, and handlers in Main for each reply type and for timeouts. The target answers with _messageSender.sendReply(request, response). Request-reply pairs must be api.xml operations whose messages are in ROE. A webservice's REST code that must wait for an answer uses add_service_client instead. One-way messages need neither. Which kind to use: rumi-dev://guide/request-reply. Idempotent."""
        return rest.post(
            f"/v1/services/{service}/request-reply-targets",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"target": target},
        )

    @tool()
    def disable_request_reply_with(
        app_root: str, service: str, target: str, force: bool = False, dry_run: bool = False
    ) -> dict[str, Any]:
        """Undo enable_request_reply_with: removes the generated <Target>Requests class and the bus to the target. Reply handlers stay, as the app's code. Refused while other code uses the class, unless force."""
        return rest.delete(
            f"/v1/services/{service}/request-reply-targets/{target}",
            params={"app_root": app_root, "force": str(force).lower(), "dry_run": str(dry_run).lower()},
        )

    # ---- Credentials (RUMI-644) --------------------------------------

    @tool()
    def list_credential_connectors(app_root: str) -> list[dict[str, Any]]:
        """List the connectors of the app's credential service: each one's id, name, kind (rest or mcp), url, auth and the fields a user enters. Never a secret."""
        return rest.get("/v1/credential-connectors", {"app_root": app_root})

    @tool()
    def add_credential_connector(app_root: str, connector: dict[str, Any], dry_run: bool = False) -> dict[str, Any]:
        """Add (or replace, by id) an external API or MCP server the app's users connect to, so the credential service sources their credentials for it. The app needs a credential service first (add_service type=credential). connector: {"id": "crm", "name": "CRM", "kind": "rest" | "mcp", "url": "https://...", "auth": {"type": ...}}. auth.type: header (with "header", its name), bearer, basic, none, oauth_client_credentials ("tokenUrl", optional "scopes", "recipe": "q2" or "tokenStyle": "svs"), oauth_user ("authorizeUrl", "tokenUrl", optional "revokeUrl", "scopes", "clientIdEnv" and "clientSecretEnv" naming the settings that hold the OAuth app's own id and secret) or oauth_dcr (an MCP server that registers apps itself; kind mcp). Never put a secret in it: users enter theirs through the credential service's API. Then enable_credentials for each service that calls it. See rumi-dev://guide/credentials."""
        return rest.put(
            f"/v1/credential-connectors/{connector.get('id', '')}",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json=connector,
        )

    @tool()
    def remove_credential_connector(app_root: str, connector_id: str, dry_run: bool = False) -> dict[str, Any]:
        """Remove a connector from the credential service. Refused while a service uses its credentials (disable_credentials first)."""
        return rest.delete(
            f"/v1/credential-connectors/{connector_id}",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
        )

    @tool()
    def get_agent_connections(app_root: str, agent: str) -> dict[str, list[str]]:
        """The connectors an agent's turns may use, and what they may do with each."""
        return rest.get(f"/v1/services/{agent}/connections", {"app_root": app_root})

    @tool()
    def set_agent_connections(app_root: str, agent: str, connections: dict[str, list[str]], dry_run: bool = False) -> dict[str, Any]:
        """Set exactly which connectors of the credential service an agent's turns may use, and what with each: {"crm": ["GET"], "sybill": ["search_calls"]}. A REST connector lists HTTP methods (its turn gets a call_crm tool limited to them, on the connector's own URL); an MCP connector lists its tools, or ["*"] for all. Each turn gets the connections of the user it acts for (AgentRequest.userId); a user who has not connected one has no tool for it. An empty map allows none. Rebuild the agent to take effect. See rumi-dev://guide/credentials."""
        return rest.put(
            f"/v1/services/{agent}/connections",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json=connections,
        )

    @tool()
    def list_credential_uses(app_root: str, service: str) -> list[str]:
        """List the connectors whose credentials a service uses."""
        return rest.get(f"/v1/services/{service}/credentials", {"app_root": app_root})

    @tool()
    def enable_credentials(app_root: str, service: str, connectors: list[str], dry_run: bool = False) -> dict[str, Any]:
        """Make a service receive its users' credentials for these connectors, as the credential service publishes them. Writes <service>.credentials.Credentials (in memory only, never in state) and an onCredentialUpdate handler. In a handler, Credentials.get(userId, "crm") gives the user's connection (url and headers to send), or null until the credential service has published it (every 30 s, and at once on a change). See rumi-dev://guide/credentials. Idempotent."""
        return rest.post(
            f"/v1/services/{service}/credentials",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"connectors": connectors},
        )

    @tool()
    def disable_credentials(app_root: str, service: str, connectors: list[str], dry_run: bool = False) -> dict[str, Any]:
        """Stop a service receiving the credentials of these connectors. Its cache and handler stay, as its code; what it holds ages out."""
        return rest.delete(
            f"/v1/services/{service}/credentials",
            params={"app_root": app_root, "connectors": ",".join(connectors), "dry_run": str(dry_run).lower()},
        )

    # ---- Messages ----------------------------------------------------

    @tool()
    def list_messages(app_root: str, service: str, scope: str = "messages") -> list[dict[str, Any]]:
        """List X-ADML message types. scope is messages (the service's own model, default) or roe (the shared app-wide model)."""
        return rest.get(f"/v1/services/{service}/messages", {"app_root": app_root, "scope": scope})

    @tool()
    def get_message(app_root: str, service: str, name: str, scope: str = "messages") -> dict[str, Any]:
        """Return a single message type with its fields and local ID. scope is messages|roe."""
        return rest.get(
            f"/v1/services/{service}/messages/{name}", {"app_root": app_root, "scope": scope}
        )

    @tool()
    def add_message(
        app_root: str,
        service: str,
        name: str,
        fields: list[dict[str, Any]] | None = None,
        scope: str = "messages",
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Add a message type. scope is messages (service model, default) or roe (shared app-wide model). fields is a list of {name, type, attributes?} objects; attributes is a string->string map (e.g. {"key": "true"}). The local id is never reused."""
        return rest.post(
            f"/v1/services/{service}/messages",
            params={"app_root": app_root, "scope": scope, "dry_run": str(dry_run).lower()},
            json={"name": name, "fields": fields or []},
        )

    @tool()
    def remove_message(
        app_root: str, service: str, name: str, scope: str = "messages",
        force: bool = False, dry_run: bool = False
    ) -> dict[str, Any]:
        """Remove a message type. scope is messages|roe. Blocked if an api operation or @EventHandler in the service still references it — pass force=true to remove anyway. Its id is reserved (tombstone) so it is never reused."""
        return rest.delete(
            f"/v1/services/{service}/messages/{name}",
            params={"app_root": app_root, "scope": scope, "force": str(force).lower(), "dry_run": str(dry_run).lower()},
        )

    # ---- Message-model embedded entities -----------------------------

    @tool()
    def list_message_entities(app_root: str, service: str, scope: str = "messages") -> list[dict[str, Any]]:
        """List embedded X-ADML entities in a message model (entities used as message field types). scope is messages|roe. (State entities are separate — see list_state_entities.)"""
        return rest.get(f"/v1/services/{service}/message-entities", {"app_root": app_root, "scope": scope})

    @tool()
    def get_message_entity(app_root: str, service: str, name: str, scope: str = "messages") -> dict[str, Any]:
        """Return a single embedded entity from a message model with its fields and local id. scope is messages|roe."""
        return rest.get(
            f"/v1/services/{service}/message-entities/{name}", {"app_root": app_root, "scope": scope}
        )

    @tool()
    def add_message_entity(
        app_root: str,
        service: str,
        name: str,
        fields: list[dict[str, Any]] | None = None,
        scope: str = "messages",
        as_embedded: bool = True,
        attributes: dict[str, str] | None = None,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Add an embedded entity to a message model (a reusable type for message fields). scope is messages (service model, default) or roe (shared app-wide model). fields follow the same shape as add_message. as_embedded defaults true — an entity used as a message field type MUST be embedded (set false only for a standalone type). attributes is extra entity-level attributes. Its local id is never reused."""
        attrs = dict(attributes or {})
        attrs.setdefault("asEmbedded", "true" if as_embedded else "false")
        return rest.post(
            f"/v1/services/{service}/message-entities",
            params={"app_root": app_root, "scope": scope, "dry_run": str(dry_run).lower()},
            json={"name": name, "attributes": attrs, "fields": fields or []},
        )

    @tool()
    def remove_message_entity(
        app_root: str, service: str, name: str, scope: str = "messages",
        force: bool = False, dry_run: bool = False
    ) -> dict[str, Any]:
        """Remove an embedded entity from a message model. scope is messages|roe. Blocked if a field/collection in the model still references it — pass force=true to remove anyway. Its id is reserved (tombstone) so it is never reused."""
        return rest.delete(
            f"/v1/services/{service}/message-entities/{name}",
            params={"app_root": app_root, "scope": scope, "force": str(force).lower(), "dry_run": str(dry_run).lower()},
        )

    # ---- Fields ------------------------------------------------------

    @tool()
    def apply_model(
        app_root: str,
        edits: list[dict[str, Any]],
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Apply a whole model in ONE call. edits is an ordered list of {"kind","service","name","scope","fields","is","contains","attributes"} where kind is message|message_entity|state_entity|collection|fields. scope is messages|state|roe. It is REQUIRED for kind:"fields", because a message and a state entity can share a name and guessing would silently edit the wrong one. It is optional for message and message_entity, defaulting to the service message model. A state_entity or collection always writes the service state model, so a scope there is refused unless it is "state". Reach for this FIRST when building or extending a model - one call instead of one per message, entity, collection and field. Use attributes for entity-level ADM attributes on a state_entity or message_entity, notably {"asEmbedded":"true"} to declare an embedded entity; field-level attributes go on the field itself. Order is preserved, so an edit can add a message and a later edit can add fields to it. All-or-nothing: a rejected edit rolls the whole batch back and the app is left exactly as it was. The result reports each item, including which were no-ops because they already existed, so re-applying a model is safe.

        RESERVED FIELD NAMES. A field whose generated getter would collide with a
        final method on com.neeve.rog.impl.RogNode / com.neeve.sma.MessageViewImpl
        is rejected, because the generated source would not compile. There are ~70;
        the ones anyone naming a business field actually reaches for are
        `message`, `metadata`, `attachment`, `binding`, `parent`, `nodeType`,
        `objectType`, `oid` and `ofid`. Prefix or rename instead -- `payloadMessage`,
        `requestMetadata`. The rejection names the exact field, but it rejects the
        WHOLE call, so one reserved name costs every edit in the batch.
        """
        return rest.post(
            "/v1/model/batch",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"edits": edits},
        )

    @tool()
    def add_field(
        app_root: str,
        service: str,
        scope: str,
        type: str,
        name: str | None = None,
        field_type: str | None = None,
        attributes: dict[str, str] | None = None,
        fields: list[dict[str, Any]] | None = None,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Add one field, or several at once. scope is messages|state|roe; type is the message/entity name. PREFER the fields[] form - [{"name","type","attributes"}] - when adding more than one: it is one call and one write instead of a round trip per field, and a rejected field means none are added. Send either name or fields, not both. Each field gets a stable, never-reused id.

        RESERVED FIELD NAMES. A field whose generated getter would collide with a
        final method on com.neeve.rog.impl.RogNode / com.neeve.sma.MessageViewImpl
        is rejected, because the generated source would not compile. There are ~70;
        the ones anyone naming a business field actually reaches for are
        `message`, `metadata`, `attachment`, `binding`, `parent`, `nodeType`,
        `objectType`, `oid` and `ofid`. Prefix or rename instead -- `payloadMessage`,
        `requestMetadata`. The rejection names the exact field, but it rejects the
        WHOLE call, so one reserved name costs every edit in the batch.
        """
        return rest.post(
            f"/v1/services/{service}/fields",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"scope": scope, "type": type, "name": name, "fieldType": field_type,
                  "attributes": attributes or {}, "fields": fields},
        )

    @tool()
    def delete_field(
        app_root: str, service: str, scope: str, type: str, name: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Delete a field. Its id is reserved forever (tombstone) so it is never reused. (A field's type can't change on the wire, so to 'retype' delete then add.)"""
        return rest.delete(
            f"/v1/services/{service}/fields",
            params={"app_root": app_root, "scope": scope, "type": type, "name": name, "dry_run": str(dry_run).lower()},
        )

    @tool()
    def deprecate_field(
        app_root: str, service: str, scope: str, type: str, name: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Deprecate a field: keep it, mark its accessors @Deprecated. Distinct from delete."""
        return rest.post(
            f"/v1/services/{service}/fields/deprecate",
            params={"app_root": app_root, "scope": scope, "type": type, "name": name, "dry_run": str(dry_run).lower()},
        )

    @tool()
    def rename_field(
        app_root: str, service: str, scope: str, type: str, name: str, to: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Rename a field (id unchanged; wire-safe). Hand-written Java referencing the old accessor still needs fixing: compile_app finds each place, attributed to this field."""
        return rest.post(
            f"/v1/services/{service}/fields/rename",
            params={"app_root": app_root, "scope": scope, "type": type, "name": name, "to": to, "dry_run": str(dry_run).lower()},
        )

    # ---- API operations ---------------------------------------------

    @tool()
    def list_operations(app_root: str, service: str) -> list[dict[str, Any]]:
        """List the request-reply API operations in a service's api.xml."""
        return rest.get(f"/v1/services/{service}/operations", {"app_root": app_root})

    @tool()
    def get_operation(app_root: str, service: str, name: str) -> dict[str, Any]:
        """Return a single API operation (its request and response messages)."""
        return rest.get(f"/v1/services/{service}/operations/{name}", {"app_root": app_root})

    @tool()
    def add_operation(
        app_root: str,
        service: str,
        name: str,
        in_message: str,
        out_message: str,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Add a request-reply API operation. in_message/out_message must be known messages (service or ROE). Idempotent on name."""
        return rest.post(
            f"/v1/services/{service}/operations",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"name": name, "inMessage": in_message, "outMessage": out_message},
        )

    @tool()
    def remove_operation(
        app_root: str, service: str, name: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Remove an API operation (drops its generated client method)."""
        return rest.delete(
            f"/v1/services/{service}/operations/{name}",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
        )

    @tool()
    def rename_operation(
        app_root: str, service: str, name: str, to: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Rename an API operation."""
        return rest.post(
            f"/v1/services/{service}/operations/{name}/rename",
            params={"app_root": app_root, "to": to, "dry_run": str(dry_run).lower()},
        )

    # ---- State entities ---------------------------------------------

    @tool()
    def list_state_entities(app_root: str, service: str) -> list[dict[str, Any]]:
        """List X-ADML state entities defined in the service's state.xml."""
        return rest.get(
            f"/v1/services/{service}/state-entities", {"app_root": app_root}
        )

    @tool()
    def get_state_entity(app_root: str, service: str, name: str) -> dict[str, Any]:
        """Return a single state entity with its fields, keys, and attributes."""
        return rest.get(
            f"/v1/services/{service}/state-entities/{name}",
            {"app_root": app_root},
        )

    @tool()
    def add_state_entity(
        app_root: str,
        service: str,
        name: str,
        fields: list[dict[str, Any]] | None = None,
        attributes: dict[str, str] | None = None,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Add a state entity. fields follow the same shape as add_message; mark a key field with its attributes={"isKey": "true"}. attributes here is entity-level (e.g. {"asEmbedded": "true"} for an entity nested as a field of another state entity)."""
        return rest.post(
            f"/v1/services/{service}/state-entities",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"name": name, "attributes": attributes or {}, "fields": fields or []},
        )

    @tool()
    def remove_state_entity(
        app_root: str, service: str, name: str, force: bool = False, dry_run: bool = False
    ) -> dict[str, Any]:
        """Remove a state entity from a service's state.xml. Blocked if a field/collection in the model still references it — pass force=true to remove anyway."""
        return rest.delete(
            f"/v1/services/{service}/state-entities/{name}",
            params={"app_root": app_root, "force": str(force).lower(), "dry_run": str(dry_run).lower()},
        )

    # ---- Collections -------------------------------------------------

    @tool()
    def list_collections(app_root: str, service: str) -> list[dict[str, Any]]:
        """List X-ADML collections (maps/queues) in the service's state model."""
        return rest.get(f"/v1/services/{service}/collections", {"app_root": app_root})

    @tool()
    def get_collection(app_root: str, service: str, name: str) -> dict[str, Any]:
        """Return a single state collection with its kind, element type, and local id."""
        return rest.get(
            f"/v1/services/{service}/collections/{name}", {"app_root": app_root}
        )

    @tool()
    def add_collection(
        app_root: str,
        service: str,
        name: str,
        is_: str,
        contains: str,
        attributes: dict[str, str] | None = None,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Add a collection to the service's state model. is_ is the kind (StringMap|IntMap|LongMap|…|Queue); contains is the element type (an entity/message name or scalar). Its local id is never reused."""
        return rest.post(
            f"/v1/services/{service}/collections",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"name": name, "is": is_, "contains": contains, "attributes": attributes or {}},
        )

    @tool()
    def remove_collection(
        app_root: str, service: str, name: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Remove a collection from the service's state model. Its id is reserved (tombstone) so it is never reused."""
        return rest.delete(
            f"/v1/services/{service}/collections/{name}",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
        )

    # ---- Config ------------------------------------------------------

    @tool()
    def get_config(app_root: str) -> str:
        """Return the WHOLE rendered config.xml as text. Prefer list_config_fragments with a scope_path and selector when you want one part of it - this returns the entire file however narrow the question."""
        return rest.get_text("/v1/config", {"app_root": app_root})

    @tool()
    def list_config_fragments(
        app_root: str,
        profile: str | None = None,
        scope_path: list[str] | None = None,
        tag: str | None = None,
        name: str | None = None,
    ) -> list[dict[str, Any]]:
        """List config fragments, each carrying its scope path, tag, name and rendered XML. Narrow with profile, an exact scope_path (e.g. ["xvms","templates"]) and a tag/name selector - the same selector remove_config_fragment takes. Use this rather than get_config: a narrowed read answers a specific question, get_config returns the whole file whatever you asked. A selected xvm or app fragment carries its own <env> block in the returned XML."""
        params: dict[str, Any] = {"app_root": app_root, "profile": profile, "tag": tag, "name": name}
        if scope_path:
            params["scope_path"] = scope_path
        return rest.get("/v1/config/fragments", params)

    @tool()
    def add_config_fragment(
        app_root: str, scope_path: list[str], xml: str, dry_run: bool = False
    ) -> dict[str, Any]:
        """Add or UPDATE an X-DDL fragment under the given scope path (e.g. ["apps","templates"], ["buses"]). This is also how you CHANGE an existing fragment: one whose tag and name already exist is REPLACED in place, keeping its position among its siblings. A structurally identical fragment is a no-op. The reason says which of the three happened — added, replaced or no-op — and replacing is destructive, so read it: if it says "replaced" and you meant to add something new, you have overwritten a fragment that was already there under that name. You do not need remove_config_fragment first."""
        return rest.post(
            "/v1/config/fragments",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"scopePath": scope_path, "xml": xml},
        )

    @tool()
    def remove_config_fragment(
        app_root: str,
        scope_path: list[str],
        tag: str | None = None,
        name: str | None = None,
        dry_run: bool = False,
    ) -> dict[str, Any]:
        """Remove fragment(s) matching a selector (tag, name, or both) under a scope path. At least one of tag/name must be set."""
        return rest.delete(
            "/v1/config/fragments",
            params={"app_root": app_root, "dry_run": str(dry_run).lower()},
            json={"scopePath": scope_path, "tag": tag, "name": name},
        )

    @tool()
    def validate_config(app_root: str) -> dict[str, Any]:
        """Run X-DDL schema validation. Returns a ValidationResult envelope with ok flag plus an errors list (each has severity, line, column, message)."""
        return rest.post("/v1/config/validate", params={"app_root": app_root})

    # ---- Factory IDs ------------------------------------------------

    @tool()
    def list_factory_ids(app_root: str) -> dict[str, str]:
        """Return a map of every used factory ID to its owner description."""
        return rest.get("/v1/factory-ids", {"app_root": app_root})

    @tool()
    async def compile_app(app_root: str, service: str | None = None, timeout_seconds: int = 600) -> dict[str, Any]:
        """Compile the app (or one service and what it depends on) and get a verdict IN TERMS OF THE MODEL.

        Use this instead of running mvn yourself. It runs the app's Maven test-compile (code generation,
        main code and test code; tests are not run) and returns `success`, or `errors`: each with
        module, file, line, column, message and javac's details, plus an `attribution` when the error
        traces to a model element: the model file, the kind (message/entity/collection/api), the type,
        the field, and a `note` saying what to change. `generated: true` means the error is in generated
        code: never edit that file, fix the model element named in its attribution. An error with no
        attribution is in hand-written code that does not involve a model type. When the build failed
        and nothing structured could be read, `outputTail` has the end of Maven's output.
        """
        # ASYNC, with the blocking HTTP call on a worker thread: a build takes minutes, and a sync tool runs on
        # FastMCP's event loop, so every other call (and ping) would wait behind it (code review of #42).
        return await asyncio.to_thread(
            rest.post,
            "/v1/compile",
            params={"app_root": app_root, "service": service, "timeout_seconds": timeout_seconds},
            # The HTTP wait must outlast the build itself, which the REST side bounds by timeout_seconds.
            timeout=float(timeout_seconds) + 30.0,
        )

    # Annotated by hand: send_xar reaches N5 Cloud, the one tool here that does (an open world), and a link is
    # single use, so a repeat is not idempotent. It writes nothing in the app.
    @tool(annotations=ToolAnnotations(
        readOnlyHint=False, destructiveHint=False, idempotentHint=False, openWorldHint=True))
    async def send_xar(app_root: str, upload_url: str, xar_path: str | None = None) -> dict[str, Any]:
        """Send the app's built XAR to N5 Cloud, to deploy it with the N5 Cloud connector (RUMI-711).

        First build the app (`mvn -B package -DskipTests` in app_root), then get a one-time upload link from
        the N5 Cloud connector's `begin_xar_upload(cloudAccountId)`, and pass its `upload_url` here unchanged.
        The XAR is streamed over https with its SHA-256; nothing passes through the model. Returns N5 Cloud's
        reply unchanged: `xar` (the digest to deploy with), `system`, `version`, `size_bytes`.

        The link is single use and expires 15 minutes after begin_xar_upload: if it has expired or been used,
        the error says so; get a new one. Without `xar_path`, sends the one XAR under the app's -system
        module's target (give `xar_path`, absolute, when there are several).
        """
        # The link goes in the BODY, never the query string, so it stays out of URLs and logs. ASYNC, like
        # compile_app: an upload can take a while, and a sync tool would hold FastMCP's event loop.
        return await asyncio.to_thread(
            rest.post,
            "/v1/xar-uploads",
            params={"app_root": app_root},
            json={"upload_url": upload_url, "xar_path": xar_path},
            timeout=1860.0,
        )

    @tool()
    def next_factory_id(app_root: str) -> dict[str, int]:
        """Return the lowest unused factory ID as {"nextAvailableId": N}. Not reserved — callers should allocate through the SDK's add endpoints."""
        return rest.get("/v1/factory-ids/next", {"app_root": app_root})

    # ---- Instrumentation ---------------------------------------------

    # Registered directly rather than through `tool()`: this reports on the
    # app-building surface and is not part of it, so it stays out of both
    # halves of the ratio it exists to show.
    @mcp.tool(annotations=ToolAnnotations(
        readOnlyHint=True, destructiveHint=False, idempotentHint=True, openWorldHint=False))
    def tool_usage_report() -> dict[str, Any]:
        """Report which Dev MCP tools have been called in this server process, how often, and which have never been called.

        Use it to check that structural questions are going to the tools
        rather than to shell inspection. `never_called` is the interesting
        half. Counts run from `started_at` (this process's start) and outlive
        any one conversation, so to scope a single build, call this at the
        start and end and diff `by_tool`.
        """
        return usage.report()

    # ---- Resources: guidance that travels with the server -------------
    #
    # Why a resource rather than prompt text. The alternative was to state all
    # of this in the Sutra and Support Agent prompts (SUT-187): two copies, in
    # two repos, of something this server owns -- paid for on every turn of
    # every conversation whether or not the turn builds a web tier, and free to
    # drift from the surface it describes. A resource is read on demand, by the
    # client, from the server that is authoritative for it.
    #
    # WARNING: this is a SUMMARY with pointers, deliberately. The full
    # covered/not-covered table lives in the README of every generated app
    # (RUMI-417), where someone reading the app finds it. Copying that table
    # here would recreate the drift this resource exists to avoid; a test
    # asserts the two agree on the load-bearing claims.
    @mcp.resource(
        "rumi-dev://guide/web-tier",
        name="web-tier-surface",
        title="Web tier: what this surface covers",
        mime_type="text/markdown",
        description=(
            "Read before writing any JAX-RS by hand. What the REST endpoint "
            "tools cover, what they do not, and which generated files are "
            "extended rather than replaced."
        ),
    )
    def guide_web_tier() -> str:
        return """# Web tier: what this surface covers

A webservice's REST endpoints are **added with tools**, not written by hand:

- `add_rest_endpoint` / `update_rest_endpoint` / `remove_rest_endpoint` -- a path
  and method whose body is your code. `list_rest_endpoints` and
  `get_rest_endpoint` read back what is there.
- `add_service_client` FIRST if the body calls another service. This is the step
  most often missed; without it the body has nothing to call.
- `add_operation` declares the operation in the service's `api.xml`.

## What it does not cover

These have no tool and no template shape. Write them yourself, and do not go
looking for a command:

- serving static assets (a browser app's HTML, JS, CSS)
- streaming responses -- SSE, long-poll, websockets
- authentication and authorization filters
- in-memory projections, caches and correlation state
- the browser application itself

## Extend `Main.java` and `HttpServer.java`, never replace them

They carry the engine wiring, the bind host and port, and the JAX-RS
registration the rest of the scaffold depends on. Adding a filter or a
static-content handler means adding a registration to `HttpServer`. Rewriting
either file loses the wiring and usually reintroduces a `127.0.0.1` bind, which
makes the app unreachable through a preview (502).

## Where the detail is

The generated app's own `README.md` carries the full table and worked examples
for each request-reply kind. It ships in every scaffold, in both sample modes.
"""

    # RUMI-593: the same idea for agent services. A coding agent can scaffold and configure an agent with tools,
    # but how to CALL one, and the rules of a conversation, live only in the generated Main.java and the design
    # doc, and the Rumi docs reach a box only after a release. A summary with pointers again; a test keeps its
    # message fields in step with ServiceBuilder.SHARED_AGENT_MESSAGES.
    @mcp.resource(
        "rumi-dev://guide/agents",
        name="agent-services",
        title="Agent services: calling an agent, and how a conversation works",
        mime_type="text/markdown",
        description=(
            "Read before adding or calling an agent service. The messages a caller sends and gets back, the "
            "conversation rules, two things every caller must handle, and what is not covered yet."
        ),
    )
    def guide_agents() -> str:
        return """# Agent services

An agent service is a Rumi service with a Claude model inside (the Claude Agent SDK). Other services and agents
give it work with messages, and get its progress and answer back as messages.

## Add and configure one with tools

- `add_service` with `type="agent"`; `clustered=True` gives it a backup that holds its conversations.
- `get_agent_config` / `update_agent_config`: model, max turns, allowed tools, purpose (the one line other agents
  see) and system prompt (`src/main/resources/agent/<agent>/system_prompt.md` in its module). Rebuild to take effect.

## Calling an agent

Calling an agent is Rumi request-reply: each agent's api.xml declares `startTurn` (AgentRequest answered by
AgentReply), and App Builder enables every service for request-reply with every agent, so a request goes out on the
caller's `<service>-to-<agent>` bus and the answers come back on its `<service>-replies` bus. The messages are in
the app's shared ROE model:

| Message | Fields | Sent as |
|---|---|---|
| `AgentRequest` | agentName, sessionId, turnId, requester, prompt, userId | the request |
| `AgentStop` | agentName, requester, sessionId, turnId | a one-way message to the agent |
| `AgentNotification` | agentName, requester, sessionId, turnId, seq, kind, payload | an intermediate reply |
| `AgentReply` | agentName, requester, sessionId, turnId, status, text | the final reply |

- `userId` is the user the turn acts for (a long; 0 for none). The agent records it with the turn, and every ask
  the turn makes, to another agent or to a service, carries it.

- `sessionId` must be a UUID: it IS the conversation. Reuse it to continue; a new one starts afresh.
- `turnId` and `requester` are required. Replies come back to the calling service by request-reply and are matched by session and turn; `requester` names who asked, for the agent's records.
- One turn per session at a time; the agent also caps turns in flight (4 by default). Either way: `busy`.
- `AgentReply.status`: `ok`; `error` (the turn failed, or the agent process is down and no turn started: see
  the service's log, retrying will not help); `stopped`; `busy`; `invalid` (sessionId not a UUID, or no
  turnId). A request with no `requester` gets no reply at all: there is no one to key it to.
- `AgentStop` acts only on the turn running now (same sessionId and turnId) and is answered by that turn's
  `stopped` reply. Any other stop, for a finished turn or a stale turnId, is ignored with no reply.
- Notification kinds: `text`, `thinking`, `tool_use`, `tool_result`, `resumed` (the agent restarted mid-turn
  and is continuing), `mirror_error` (part of the conversation could not be saved), `part`.

## Two things every caller must handle

1. **Long payloads are split.** Any long notification, and the reply, arrives as notifications of kind `part`
   followed by the event itself, which holds only the LAST piece. A run of `part`s belongs to the next event that
   is not a `part` (a notification, or the `AgentReply`): join that run in `seq` order, then that event's
   payload (or the reply's text). Never join every `part` of the turn.
2. **No agent, no reply.** A request to a name no agent holds gets nothing back. Always wait for the reply with a
   timeout.

## Calling an agent from a processor, webservice, driver or connector

Nothing to wire: in an app that has an agent, every service is enabled for request-reply with every agent
automatically (adding an agent enables the services already there; a service added later is enabled when it is
created). Each gets a generated
`<service>.agents.AgentCalls` helper and `onAgentNotification` / `onAgentReply` / `onAgentCallTimeout` handlers in its
`Main` that pass the messages to it:

- From a handler: `AgentCalls.of(_engine, _messageSender).send(agent, sessionId, turnId, prompt, userId, timeoutMillis)`
  (or without `userId`, for none);
  act on the completed reply in the generated `onAgentReply` (and a timeout in `onAgentCallTimeout`).
- From a webservice's REST code: `AgentCalls.of(_engineProvider.getEngine()).ask(agent, sessionId, prompt, userId,
  timeoutMillis)` returns the whole answer, or status `timeout`. It goes through the engine (never send from the
  REST thread); the generated `onAgentRequest` handler sends it.
- The helper joins each run of `part`s for you, and reports a reply whose start a failover lost as
  `isComplete() == false`.

## Agents calling agents

Needs no code: every agent's turn has `list_peers` and `ask_peer` tools, and asks go through the same messages.

## Agents calling the app's other services

An agent's turn can also call the app's services that are not agents (engines), with `list_engines`,
`describe_engine`, `ask_engine` (request-reply) and `send_engine` (one way). It may call only what
`set_allowed_engines` allows, and is told each service's purpose (`set_service_purpose`) and the documentation of its
messages in the ROE model. The turn's `userId` goes on every message that has one. See
`rumi-dev://guide/request-reply`.

## What it does not cover

- **Failover of an agent service is not verified** until a Rumi fix ships (RUMI-584). Restart of a crashed
  agent process is.
- **Transcripts are kept and never trimmed** (RUMI-585).

## Where the detail is

The agent's generated `Main.java`: its class javadoc and handlers are the contract, and its
`AgentConnector` and `agent_process.py` show what reaches the model.
"""

    # RUMI-643: every way one service asks another and gets an answer, in one place. Six kinds, set up by four
    # different operations (or none), and the choice between them is the question a coding agent gets wrong: a
    # webservice client in a handler, or a hand-built request where enable_request_reply_with writes it. A summary
    # with pointers again; tests keep the tools and generated methods it names real.
    @mcp.resource(
        "rumi-dev://guide/request-reply",
        name="request-reply",
        title="Request-reply between services: which kind, how to set it up, how replies are matched",
        mime_type="text/markdown",
        description=(
            "Read before one service sends another a request and needs the answer, or before letting an agent call "
            "the app's services. Which of the six kinds to use, what sets each up, how a request and its reply are "
            "modelled and matched, and what is not covered yet."
        ),
    )
    def guide_request_reply() -> str:
        return """# Request-reply between services

In Rumi, a request and its reply are an **operation** in the answering service's `api.xml`: a request message in,
a reply message out. The answering service handles the request like any message and answers with
`_messageSender.sendReply(request, reply)`. Rumi carries the request's id and the requester's identity, so the reply
reaches the service that asked, matched to its request. Nothing is shared by calling a method.

## Pick the kind

| Who asks | Whom | Waits? | Set up with | Ask with |
|---|---|---|---|---|
| A webservice's REST code | its own engine | yes | nothing | `_engineProvider.getEngine().injectRequestAndWaitForReply(request, timeoutMs)` |
| A webservice's REST code | another service | yes (the HTTP thread) | `add_service_client` | `<Service>Client.get().<operation>(request)` |
| Any service's handler | another service | no | `enable_request_reply_with` | `<Target>Requests.of(_engine, _messageSender).<operation>(request, timeoutMs)` |
| Any service | an agent | no (or yes from REST code) | nothing: automatic | `AgentCalls` (see `rumi-dev://guide/agents`) |
| An agent's turn | another service | the tool call waits | `set_allowed_engines` | the `ask_engine` tool |
| An agent's turn | another agent | the tool call waits | nothing | the `ask_peer` tool |

A message that needs no answer is not request-reply: send it one way, and the receiving service handles it. An agent
does that with `send_engine`.

**A handler never waits.** It sends the request and returns; the reply is a new message to a handler of its own.
That is why a webservice client, which blocks, belongs only in REST code.

## Model the operation (the answering service)

1. Put the request and reply messages in the shared ROE model (`add_message` with scope `roe`): every service that
   asks builds against ROE, never against another service's own model. Document them there (`<documentation>` on
   the message and its fields); agents read that.
2. `add_operation` on the answering service: name, `in_message`, `out_message`.
3. `add_handler` for the request, answering with `_messageSender.sendReply(request, reply)`. A handler can also
   answer later, from another transaction (with the request's requestor id and request id kept in state).

Never name a field `requestId` (reserved by Rumi). A `userId` an agent should fill must be a `Long`.

## Ask without waiting: enable_request_reply_with

`enable_request_reply_with(service=<asker>, target=<answerer>)` writes, in the asker:

- `requests/<Target>Requests.java`: two methods per operation with a reply, `<operation>(request, timeoutMs)` and
  `<operation>(request, requestId, timeoutMs)`. Each sends at once and returns the request id. Enabling again adds
  the methods of operations the target has gained since.
- `requests/RequestReply.java`: request ids, timeouts, and the rule that a reply or timeout counts once.
- In `Main`: an `on<Reply>` handler per reply type and `onRequestReplyTimeout`, each calling `RequestReply`, whose
  `onReply(requestId)` / `onTimeout(timeout)` return true the first time only.
- The buses and their configuration (requests go out on `<asker>-to-<target>`, replies come back on
  `<asker>-replies`).

How to use it:

- **Keep your context in state, keyed by the request id, in the same handler that sends.** When the reply arrives,
  look it up by `reply.getRequestId()`, act, and remove it. The generated classes keep nothing a failover needs.
- **Every request has a timeout.** A request that reaches no one gets no reply, and nothing is logged on either side.
  The timeout's warning names the bus, the key and the engine expected.
- **Re-sending** with `<operation>(request, sameId, timeoutMs)` lets an answerer that remembers ids answer once.
- `list_request_reply_targets` shows what a service may ask; `disable_request_reply_with` undoes it (refused while
  code uses the class, unless forced). A service that others ask cannot be removed until they stop.

## Agents and the app's services

- **Calling an agent** is request-reply already: its api.xml has `startTurn`, and every service is enabled for it
  automatically. Use the generated `AgentCalls`.
- **An agent calling a service:** give each service a short purpose (`set_service_purpose`, or `add_service` with
  `purpose`), then `set_allowed_engines(agent, {service: [Message, ...]})`. A message with a reply is asked with
  `ask_engine`, and the reply comes back to the tool call. A message without one is sent with `send_engine`. At every
  build the agent gets each service's purpose, api.xml and the ROE definitions, so what it is told cannot drift
  from the models. `list_engines` / `describe_engine` show it all to the model.
- The user the turn acts for (`userId`) is put on every message that has one, never taken from the model.

## What it does not cover

- **Partitioned services** can neither ask nor be asked with request-reply yet. They are left out, with the reason
  given, when the app has an agent.
- **A failover with requests in flight:** the new primary re-sends them and stops (RUMI-584, a Rumi fix).
- **Waiting in a handler:** there is no blocking call for a handler, by design.
- **Agents generated by an App Builder before 1.0.36** cannot be called with request-reply: regenerate them.

## Where the detail is

The generated `RequestReply.java` and `<Target>Requests.java` (their javadoc is the contract), the generated app's
`README.md` (worked examples of the webservice kinds), and an agent's generated `Main.java` for the engine tools.
"""

    # RUMI-713: the credential service (RUMI-644), the last area a coding agent had no guide for. Sutra kept its own
    # copy (SUT-437), which could drift; this is the one source. A summary with pointers again; tests keep the tools,
    # operations and generated methods it names real.
    @mcp.resource(
        "rumi-dev://guide/credentials",
        name="credentials",
        title="Credentials: connecting an app's users to external APIs and MCP servers",
        mime_type="text/markdown",
        description=(
            "Read before an app calls an external API or MCP server with its users' own credentials, or lets an "
            "agent's turns do so. The credential service, connectors and their auth types, how users enter "
            "credentials, how services and agents use them, where secrets live, and what is not covered."
        ),
    )
    def guide_credentials() -> str:
        return """# Credentials: an app's users and external APIs

An app whose users connect their own accounts (a CRM, a bank API, an MCP server) keeps each user's credentials in
one **credential service**. It sources them (a key the user enters, or an OAuth sign-in), stores them, renews
tokens, and publishes them to the services that use them. Users are identified by a `userId` (a long).

## Set it up

1. `add_service` with `type=credential`: one per app, state-replicated, one partition.
2. `add_credential_connector` for each external API or MCP server: `id`, `name`, `kind` (`rest`: a base URL, or
   `mcp`: an MCP server URL), `url`, and `auth`. `list_credential_connectors` reads them back;
   `remove_credential_connector` is refused while a service uses its credentials.
3. `enable_credentials(service, [connector, ...])` for each service that calls it, or `set_agent_connections` for an
   agent (below).

**Auth types:** `header`, `bearer`, `basic` and `none` (the user enters a key, token or user and password);
`oauth_client_credentials` (the user enters a client id and secret; the service gets and renews tokens);
`oauth_user` (the user signs in at the provider, authorization code with PKCE); `oauth_dcr` (an MCP server that
registers apps itself, then as `oauth_user`).

**Never put a secret in a connector.** Users enter theirs through the API below. An OAuth app's own client id and
secret are NAMED in the connector (`clientIdEnv`, `clientSecretEnv`) and read from the credential service's settings
or environment.

## How users enter credentials

The credential service's api.xml operations, with their messages in ROE. Every message carries `userId` and
`connector`. Call them from the app's admin page REST code through the webservice's client (`add_service_client`),
or from a service with `enable_request_reply_with`.

| Operation | Request | Reply |
|---|---|---|
| `setCredential` | `CredentialSet` (`fieldsJson`: what the user entered) | `CredentialStatus` |
| `deleteCredential` | `CredentialDelete` | `CredentialStatus` |
| `getCredentialStatus` | `CredentialStatusRequest` (empty connector = all) | `CredentialStatusList` |
| `startConnect` | `CredentialConnectStart` (`redirectUri`) | `CredentialConnectUrl` (`authorizeUrl`) |
| `finishConnect` | `CredentialConnectFinish` (`code`, `oauthState`) | `CredentialStatus` |

No reply carries a secret: a status says whether a credential is set, its auth type, when it expires, its scopes and
the last error. An operation that calls the provider (a token exchange) answers from a later transaction.

## How a service uses them

`enable_credentials` joins the service to each connector's channel and writes `<service>.credentials.Credentials`
and an `onCredentialUpdate` handler in Main. In a handler:

```java
final Credentials.Connection crm = Credentials.get(userId, "crm");
if (crm != null) {
    // call crm.url with crm.headers; send them only to that URL, never log them
}
```

- **Soft state.** The credential service publishes every credential every 30 seconds, at once on a change, and as a
  revocation on a delete or a failed renewal. Each copy has an age limit (three periods, never past the token's
  expiry); `get` drops an aged-out one.
- **`get` returns null** when the user has not connected, the credential was revoked or aged out, and also **just
  after the service starts or fails over**, until the next publish (up to 30 seconds). Treat null as "not
  connected yet", not as an error to retry in a loop.
- The cache is **in memory only**, never in the service's state or transaction log.

## Agents

`set_agent_connections(agent, {"crm": ["GET"], "notes": ["search", "read"]})` says which connectors an agent's turns
may use, and how: HTTP methods for a `rest` connector, tool names (or `["*"]`) for an `mcp` one. It also enables
the credentials. Each turn gets the connections of the user it acts for (`userId` on the request), added by the
agent's connector from the in-memory cache, so no Rumi message carries a secret. A `rest` connection becomes a
`call_<connector>` tool limited to the allowed methods and to the connector's own URL; an `mcp` connection becomes
an MCP server with the allowed tools. A user who has not connected has no tool for it. `get_agent_connections`
reads it back. See `rumi-dev://guide/agents` for turns and `userId`.

## Where secrets are

- The credential service's store, transaction log and retained outbound messages: protect them with disk
  encryption.
- **The caller's outbound messages, for what a user enters**: `CredentialSet` is an ordinary request, so the
  service that sends it may keep it until it is acknowledged. Send it from the admin page's webservice and protect
  that disk the same way.
- Never in a log line, an exception, a `toString`, a status reply, or the agent's messages.

## What it does not cover

- **The app's login, users, roles and admin page**: the app's own (`userId` is whatever the app uses). So is
  carrying the user on the app's own messages.
- **Encrypting stored credentials with an app key**: planned (RUMI-649).
- **Event-sourced services cannot use credentials** (they log every inbound message); `enable_credentials` refuses
  them.
- **A blocking read in a handler:** there is none; `Credentials.get` reads the local cache.

## Where the detail is

The generated `Credentials.java` (its javadoc is the contract), the credential service's generated `Main.java` and
`api.xml`, and `connectors.json` in the credential service's resources.
"""

    return mcp
