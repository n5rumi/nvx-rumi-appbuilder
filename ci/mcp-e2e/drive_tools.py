"""End-to-end: the REAL MCP tool implementations against the REAL REST service.

Every existing MCP test mocks the HTTP layer, so a field-name mismatch between
what the MCP sends and what the REST DTO expects passes the whole suite. This
is the first thing that would catch it.
"""
import asyncio, json, shutil, sys, tempfile, os
from rumi_appbuilder_mcp.server import build_server

BASE = os.environ.get("BASE", "http://127.0.0.1:13200")
ok = fail = 0

def check(label, cond, detail=""):
    global ok, fail
    if cond:
        ok += 1; print(f"  PASS  {label}")
    else:
        fail += 1; print(f"  FAIL  {label}  {detail}")

async def call(mcp, _tool, **kw):
    r = await mcp.call_tool(_tool, kw)
    payload = r[1] if isinstance(r, tuple) else r
    if isinstance(payload, dict) and "result" in payload:
        payload = payload["result"]
    return payload

async def main():
    workspace = tempfile.mkdtemp(prefix="e2e-ws-")
    mcp = build_server(BASE)
    try:
        root = os.path.join(workspace, "e2e")
        os.makedirs(root, exist_ok=True)
        app = await call(mcp, "create_app", app_name="e2e", app_dir=root,
                         package_name="com.e2e", group_id="com.e2e",
                         artifact_prefix="e2e")
        # create_app puts the app in <app_dir>/<artifact_prefix>-<app_name>.
        root = os.path.join(root, "e2e-e2e")
        check("create_app", os.path.isfile(os.path.join(root, ".rumi")), str(app)[:120])
        # RUMI-534: no rumi_version given, so MCP sends null and REST must
        # default it to the version this App Builder was built against.
        with open(os.path.join(root, "pom.xml")) as f:
            pom = f.read()
        want = os.environ["RUMI_VERSION"]
        check("create_app defaults rumi_version",
              f"<nvx.rumi.version>{want}</nvx.rumi.version>" in pom
              and f"<nvx.rumi.bindings.version>{want}</nvx.rumi.bindings.version>" in pom,
              f"expected {want} in the generated pom")

        await call(mcp, "add_service", app_root=root, name="proc", type="processor",
                   clustered=False, partitions=1)
        check("add_service", True)

        # --- RUMI-412: apply_model, the whole point of this ticket ---
        res = await call(mcp, "apply_model", app_root=root, edits=[
            {"kind": "message", "service": "proc", "name": "PlaceOrder",
             "fields": [{"name": "qty", "type": "Long"}]},
            {"kind": "fields", "service": "proc", "name": "PlaceOrder", "scope": "messages",
             "fields": [{"name": "symbol", "type": "String"}, {"name": "price", "type": "Double"}]},
            {"kind": "state_entity", "service": "proc", "name": "Order",
             "fields": [{"name": "id", "type": "String", "attributes": {"isKey": "true"}}]},
        ])
        check("apply_model applied", res.get("applied") is True, json.dumps(res)[:200])
        check("apply_model reports 3 items", len(res.get("items", [])) == 3, json.dumps(res)[:200])

        msg = await call(mcp, "get_message", app_root=root, service="proc", name="PlaceOrder")
        names = [f.get("name") for f in msg.get("fields", [])]
        check("batch fields really landed", {"qty","symbol","price"} <= set(names), str(names))

        # --- scope must actually reach the editor (RUMI-412 review, finding 1) ---
        # A scope that is accepted and then ignored writes to the wrong model and
        # returns 200. Nothing in the mocked suite could see that, which is how
        # it shipped; asserting the FILE is what makes this gate able to fail.
        await call(mcp, "apply_model", app_root=root, edits=[
            {"kind": "message", "service": "proc", "name": "SharedEvent", "scope": "roe",
             "fields": [{"name": "id", "type": "String"}]},
        ])
        roe_models = []
        svc_models = []
        for d, _sub, files in os.walk(root):
            for fn in files:
                if not fn.endswith(".xml") or "main/models" not in d.replace(os.sep, "/"):
                    continue
                # Classify by MODULE, not by a path fragment: the ROE model dir
                # ends in /roe rather than containing /roe/, and the service's
                # own dirs are .../<pkg>/proc/... - so a substring test on the
                # package path gets both wrong.
                module = d.replace(os.sep, "/").split("/src/main/models")[0]
                (roe_models if module.endswith("-roe") else svc_models).append(
                    os.path.join(d, fn))
        in_roe = any("SharedEvent" in open(f).read() for f in roe_models)
        in_svc = any("SharedEvent" in open(f).read() for f in svc_models)
        check("a roe-scoped message lands in the ROE model", in_roe, f"roe={roe_models}")
        check("and NOT in the service model", not in_svc, f"svc={svc_models}")

        # --- RUMI-412: batch add_field ---
        await call(mcp, "add_message", app_root=root, service="proc", name="Tick",
                   fields=[{"name": "seq", "type": "Long"}])
        await call(mcp, "add_field", app_root=root, service="proc", scope="messages",
                   type="Tick", fields=[{"name": "bid", "type": "Double"},
                                        {"name": "ask", "type": "Double"}])
        tick = await call(mcp, "get_message", app_root=root, service="proc", name="Tick")
        tnames = [f.get("name") for f in tick.get("fields", [])]
        check("add_field batch really landed", {"seq","bid","ask"} <= set(tnames), str(tnames))

        # --- RUMI-411: handler body read/update ---
        await call(mcp, "add_handler", app_root=root, service="proc", method="onOrder",
                   message_type="PlaceOrder", body="long q = message.getQty();")
        h = await call(mcp, "get_handler", app_root=root, service="proc", method="onOrder")
        check("get_handler returns a body", "getQty" in (h.get("body") or ""), str(h)[:160])

        await call(mcp, "update_handler", app_root=root, service="proc", method="onOrder",
                   body="long q = message.getQty();\n        if (q > 0) { }")
        h2 = await call(mcp, "get_handler", app_root=root, service="proc", method="onOrder")
        check("update_handler changed the body", "q > 0" in (h2.get("body") or ""), str(h2)[:160])

        lst = await call(mcp, "list_handlers", app_root=root, service="proc")
        check("list omits bodies by default", all(h.get("body") is None for h in lst), str(lst)[:160])

        # --- RUMI-413: narrowed config read ---
        frags = await call(mcp, "list_config_fragments", app_root=root,
                           scope_path=["xvms", "templates"])
        check("narrowed config read returns only that scope",
              frags and all(f.get("scopePath") == ["xvms","templates"] for f in frags),
              str(frags)[:200])

        # --- rollback, over the real wire ---
        before = await call(mcp, "list_messages", app_root=root, service="proc")
        try:
            await call(mcp, "apply_model", app_root=root, edits=[
                {"kind": "message", "service": "proc", "name": "WouldHaveApplied"},
                {"kind": "fields", "service": "proc", "name": "NoSuchMessage", "scope": "messages",
                 "fields": [{"name": "x", "type": "Long"}]},
            ])
            rolled = False
        except Exception:
            rolled = True
        after = await call(mcp, "list_messages", app_root=root, service="proc")
        check("a failing batch is an error", rolled)
        check("and rolls back over the wire",
              [m.get("name") for m in before] == [m.get("name") for m in after],
              f"{[m.get('name') for m in before]} != {[m.get('name') for m in after]}")

        # --- RUMI-457/459: REST endpoints and service clients over the wire ---
        await call(mcp, "add_service", app_root=root, name="web", type="webservice",
                   clustered=False, partitions=1)
        for name, field in (("Ping", "text"), ("Pong", "echo")):
            await call(mcp, "add_message", app_root=root, service="proc", name=name, scope="roe",
                       fields=[{"name": field, "type": "String"}])
        await call(mcp, "add_operation", app_root=root, service="proc", name="ping",
                   in_message="Ping", out_message="Pong")
        await call(mcp, "add_service_client", app_root=root, webservice="web", service="proc")
        held = await call(mcp, "list_service_clients", app_root=root, webservice="web")
        check("list_service_clients by webservice",
              [c.get("service") for c in held] == ["proc"]
              and any("ping" in m for m in held[0].get("methods", [])), str(held)[:200])
        callers = await call(mcp, "list_service_clients", app_root=root, service="proc")
        check("list_service_clients by service finds its callers",
              [c.get("webService") for c in callers] == ["web"], str(callers)[:200])
        pair = await call(mcp, "list_service_clients", app_root=root, webservice="web", service="nope")
        check("list_service_clients for a pair with no client is empty", pair == [], str(pair)[:200])
        try:
            await call(mcp, "list_service_clients", app_root=root, service="porc")
            refused = False
        except Exception:
            refused = True
        check("a mistyped service is refused, not reported as uncalled", refused)
        try:
            await call(mcp, "list_service_clients", app_root=root)
            refused = False
        except Exception:
            refused = True
        check("list_service_clients with neither webservice nor service is refused", refused)
        body = "return RestJson.reply(ProcClient.get().ping(com.e2e.roe.Ping.create()));"
        await call(mcp, "add_rest_endpoint", app_root=root, webservice="web", method="GET",
                   path="/ping", body=body)
        eps = await call(mcp, "list_rest_endpoints", app_root=root, webservice="web")
        check("add_rest_endpoint landed", [(e.get("method"), e.get("path")) for e in eps] == [("GET", "/ping")],
              str(eps)[:200])
        ep = await call(mcp, "get_rest_endpoint", app_root=root, webservice="web", method="GET", path="/ping")
        check("get_rest_endpoint returns the body verbatim", ep.get("body") == body, str(ep)[:200])
        await call(mcp, "update_rest_endpoint", app_root=root, webservice="web", method="GET",
                   path="/ping", body="return Response.noContent().build();")
        ep = await call(mcp, "get_rest_endpoint", app_root=root, webservice="web", method="GET", path="/ping")
        check("update_rest_endpoint replaced the body",
              ep.get("body") == "return Response.noContent().build();", str(ep)[:200])
        await call(mcp, "remove_rest_endpoint", app_root=root, webservice="web", method="GET", path="/ping")
        await call(mcp, "remove_service_client", app_root=root, webservice="web", service="proc")
        callers = await call(mcp, "list_service_clients", app_root=root, service="proc")
        check("remove_rest_endpoint + remove_service_client leave no callers", callers == [], str(callers)[:200])

        # --- RUMI-666: async request-reply between services over the wire ---
        enabled = await call(mcp, "enable_request_reply_with", app_root=root, service="web", target="proc")
        created = " ".join(enabled.get("filesCreated", []))
        check("enable_request_reply_with wrote the generated classes",
              "requests/ProcRequests.java" in created and "requests/RequestReply.java" in created,
              json.dumps(enabled)[:400])
        targets = await call(mcp, "list_request_reply_targets", app_root=root, service="web")
        check("list_request_reply_targets reports the target, its bus and its operations",
              [t.get("target") for t in targets] == ["proc"] and targets[0].get("bus") == "web-to-proc"
              and any("ping" in o for o in targets[0].get("operations", [])), str(targets)[:300])
        again = await call(mcp, "enable_request_reply_with", app_root=root, service="web", target="proc")
        check("enabling request-reply again changes nothing", again.get("noop") is True, json.dumps(again)[:300])
        await call(mcp, "disable_request_reply_with", app_root=root, service="web", target="proc")
        targets = await call(mcp, "list_request_reply_targets", app_root=root, service="web")
        check("disable_request_reply_with leaves no target", targets == [], str(targets)[:200])

        # RUMI-561: an agent service, configured through the MCP tools and read back through REST.
        added = await call(mcp, "add_service", app_root=root, name="helper", type="agent", clustered=True)
        others = added.get("otherServicesChanged") or {}
        changed = " ".join(others.get("filesCreated", []) + others.get("filesModified", []))
        check("RUMI-594: adding the first agent reports the other services it joined",
              "proc/agents/AgentCalls.java" in changed and "web/agents/AgentCalls.java" in changed
              and "config.xml" in changed, json.dumps(added)[:400])
        # RUMI-644: a credential service, a connector, a service using it and an agent's connections, over the wire
        await call(mcp, "add_service", app_root=root, name="vault", type="credential", ha_model="STATE_REPLICATION")
        await call(mcp, "add_credential_connector", app_root=root,
                   connector={"id": "crm", "name": "CRM", "kind": "rest", "url": "https://api.crm.example", "auth": {"type": "bearer"}})
        listed = await call(mcp, "list_credential_connectors", app_root=root)
        check("add_credential_connector / list_credential_connectors", [c.get("id") for c in listed] == ["crm"], str(listed))
        await call(mcp, "enable_credentials", app_root=root, service="proc", connectors=["crm"])
        uses = await call(mcp, "list_credential_uses", app_root=root, service="proc")
        check("enable_credentials / list_credential_uses", uses == ["crm"], str(uses))
        await call(mcp, "set_agent_connections", app_root=root, agent="helper", connections={"crm": ["GET"]})
        conns = await call(mcp, "get_agent_connections", app_root=root, agent="helper")
        check("set_agent_connections / get_agent_connections", conns == {"crm": ["GET"]}, str(conns))
        try:
            await call(mcp, "add_credential_connector", app_root=root,
                       connector={"id": "bad", "kind": "rest", "url": "http://api.example", "auth": {"type": "bearer"}})
            refused = False
        except Exception:
            refused = True
        check("a connector that is not https is refused", refused)

        # RUMI-642: a purpose for a service, and the engines an agent may call, over the wire
        await call(mcp, "set_service_purpose", app_root=root, service="proc", purpose="Places and answers orders.")
        purpose = await call(mcp, "get_service_purpose", app_root=root, service="proc")
        check("set_service_purpose / get_service_purpose", purpose.get("purpose") == "Places and answers orders.", str(purpose))
        await call(mcp, "set_allowed_engines", app_root=root, agent="helper", engines={"proc": ["Ping"]})
        allowed = await call(mcp, "get_allowed_engines", app_root=root, agent="helper")
        check("set_allowed_engines / get_allowed_engines", allowed.get("engines") == {"proc": ["Ping"]}, str(allowed))
        try:
            await call(mcp, "set_allowed_engines", app_root=root, agent="helper", engines={"proc": ["Pong"]})
            refused = False
        except Exception:
            refused = True
        check("a message the engine does not take is refused", refused)
        cfg = await call(mcp, "get_agent_config", app_root=root, name="helper")
        check("add_service type=agent scaffolds an agent", cfg.get("model") == "claude-opus-5-5", str(cfg)[:200])
        res = await call(mcp, "update_agent_config", app_root=root, name="helper", model="claude-haiku-5-5",
                         max_turns=4, allowed_tools=["Read", "Bash(git status:*)"], purpose="Helps the e2e app.",
                         system_prompt="You help.\n")
        check("update_agent_config applied", res.get("applied") is True, json.dumps(res)[:200])
        cfg = await call(mcp, "get_agent_config", app_root=root, name="helper")
        check("and every setting reads back",
              (cfg.get("model"), cfg.get("maxTurns"), cfg.get("allowedTools"), cfg.get("purpose"), cfg.get("systemPrompt"))
              == ("claude-haiku-5-5", 4, ["Read", "Bash(git status:*)"], "Helps the e2e app.", "You help.\n"), str(cfg)[:300])
        try:
            await call(mcp, "update_agent_config", app_root=root, name="proc", model="claude-haiku-5-5")
            refused = False
        except Exception:
            refused = True
        check("update_agent_config on a processor is refused", refused)

        # --- RUMI-711: send_xar's link reaches REST in the body, under the name REST reads ---
        # Unbuilt, the app has no XAR: REST must say to build it. "upload_url is required" here would mean MCP and
        # REST disagree on the field's name; a link in the message would mean the credential leaked.
        link = "https://cloud.example/api/v1/xar-uploads/e2e-secret-token"
        try:
            await call(mcp, "send_xar", app_root=root, upload_url=link)
            said = ""
        except Exception as e:  # noqa: BLE001
            said = str(e)
        check("send_xar on an unbuilt app says to build it, and never echoes the link",
              "mvn -B package" in said and "e2e-secret-token" not in said, said[:300])
        try:
            await call(mcp, "send_xar", app_root=root, upload_url=link.replace("https:", "http:"))
            said = ""
        except Exception as e:  # noqa: BLE001
            said = str(e)
        check("send_xar refuses a link that is not https", "https" in said and "e2e-secret-token" not in said,
              said[:300])

        # --- RUMI-608: a service follows the app's samples choice unless told otherwise ---
        sroot_dir = os.path.join(workspace, "samples")
        os.makedirs(sroot_dir, exist_ok=True)
        await call(mcp, "create_app", app_name="hello", app_dir=sroot_dir,
                   package_name="com.e2e.hello", group_id="com.e2e",
                   artifact_prefix="demo", include_samples=True)
        sroot = os.path.join(sroot_dir, "demo-hello")
        await call(mcp, "add_service", app_root=sroot, name="greeter", type="webservice",
                   ha_model="EVENT_SOURCING")
        greeter = await call(mcp, "get_service", app_root=sroot, name="greeter")
        check("add_service inherits samples from a samples app",
              "onEchoRequest" in [h.get("methodName") for h in greeter.get("handlers", [])]
              and "EchoRequest" in [m.get("name") for m in greeter.get("messages", [])],
              str(greeter)[:300])
        await call(mcp, "add_service", app_root=sroot, name="plain", type="webservice",
                   include_samples=False)
        plain = await call(mcp, "get_service", app_root=sroot, name="plain")
        check("an explicit include_samples=False still wins",
              "onEchoRequest" not in [h.get("methodName") for h in plain.get("handlers", [])],
              str(plain)[:300])

        print(f"\n{ok} passed, {fail} failed")
        return 1 if fail else 0
    finally:
        shutil.rmtree(workspace, ignore_errors=True)

sys.exit(asyncio.run(main()))
