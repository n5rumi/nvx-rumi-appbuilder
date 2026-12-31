"""Integration-style tests: each tool routes to the expected REST endpoint.

Uses respx to mock the REST service and verifies the tool sends the
right method + path + params/body. Doesn't spin up the full MCP
transport — calls the tool functions directly via the FastMCP tool
manager so we keep the test scope at the HTTP boundary.
"""

from __future__ import annotations

import json

import httpx
import pytest
import respx

from rumi_appbuilder_mcp.server import build_server


BASE = "http://test"


async def _call(mcp, _tool: str, **kwargs):
    """Invoke a tool by name through the FastMCP tool manager.

    The first arg is named with a leading underscore so it doesn't
    collide with tool parameters that happen to be called ``name``
    (e.g. ``add_service(name=...)``).
    """
    result = await mcp.call_tool(_tool, kwargs)
    # FastMCP returns a CallToolResult; strip to the underlying payload.
    return result[0] if isinstance(result, tuple) else result


def _query(request) -> str:
    """Return the request's decoded query string so assertions work uniformly across URL encoders."""
    from urllib.parse import unquote
    return unquote(request.url.query.decode())


@pytest.fixture
def mcp():
    return build_server(BASE)


@respx.mock
async def test_list_apps_routes_to_query_param(mcp) -> None:
    route = respx.get(f"{BASE}/v1/apps").mock(
        return_value=httpx.Response(200, json=["/ws/a"])
    )
    await _call(mcp, "list_apps", under="/ws")
    assert route.called
    assert _query(route.calls.last.request) == "under=/ws"


@respx.mock
async def test_get_app_hits_info_endpoint(mcp) -> None:
    respx.get(f"{BASE}/v1/apps/info").mock(
        return_value=httpx.Response(200, json={"appName": "trading"})
    )
    await _call(mcp, "get_app", app_root="/ws/trading")


@respx.mock
async def test_add_service_posts_typed_body(mcp) -> None:
    route = respx.post(f"{BASE}/v1/services").mock(
        return_value=httpx.Response(200, json={"name": "order-processor"})
    )
    await _call(
        mcp,
        "add_service",
        app_root="/ws/t",
        name="order-processor",
        type="processor",
        clustered=False,
        partitions=1,
    )
    req = route.calls.last.request
    assert b"order-processor" in req.content
    assert b"processor" in req.content


@respx.mock
async def test_create_app_is_sample_free_by_default(mcp) -> None:
    """RUMI-382: the MCP is the agent-facing surface, so bare is its default.

    Agents were scaffolding an app and then burning tokens deleting the worked
    example code before they could add their own. The SDK and REST layers still
    default to samples-on for the CLI's sake, which is precisely why this
    default has to be asserted here rather than assumed to follow from them.
    """
    route = respx.post(f"{BASE}/v1/apps").mock(
        return_value=httpx.Response(200, json={"appName": "trading"})
    )
    await _call(
        mcp,
        "create_app",
        app_name="trading",
        app_dir="/ws",
        package_name="com.example.trading",
        group_id="com.example",
        artifact_prefix="acme",
        rumi_version="4.0.637",
    )
    assert json.loads(route.calls.last.request.content)["includeSamples"] is False


@respx.mock
async def test_create_app_without_rumi_version_leaves_the_default_to_rest(mcp) -> None:
    """RUMI-534: the default lives in REST (BuildVersions), so MCP sends null."""
    route = respx.post(f"{BASE}/v1/apps").mock(
        return_value=httpx.Response(200, json={"appName": "trading"})
    )
    await _call(
        mcp,
        "create_app",
        app_name="trading",
        app_dir="/ws",
        package_name="com.example.trading",
        group_id="com.example",
        artifact_prefix="acme",
    )
    assert json.loads(route.calls.last.request.content)["rumiVersion"] is None


@respx.mock
async def test_create_app_can_opt_back_into_samples(mcp) -> None:
    route = respx.post(f"{BASE}/v1/apps").mock(
        return_value=httpx.Response(200, json={"appName": "trading"})
    )
    await _call(
        mcp,
        "create_app",
        app_name="trading",
        app_dir="/ws",
        package_name="com.example.trading",
        group_id="com.example",
        artifact_prefix="acme",
        rumi_version="4.0.637",
        include_samples=True,
    )
    assert json.loads(route.calls.last.request.content)["includeSamples"] is True


@respx.mock
async def test_add_service_inherits_the_apps_samples_choice_by_default(mcp) -> None:
    """RUMI-608: the app records its samples choice and REST applies it when the field is null.

    Sending False here overrode it, so a service added to an app made with samples came without them.
    """
    route = respx.post(f"{BASE}/v1/services").mock(
        return_value=httpx.Response(200, json={"name": "api"})
    )
    await _call(mcp, "add_service", app_root="/ws/t", name="api", type="webservice")
    assert json.loads(route.calls.last.request.content)["includeSamples"] is None


@respx.mock
async def test_add_service_passes_an_explicit_samples_choice(mcp) -> None:
    route = respx.post(f"{BASE}/v1/services").mock(
        return_value=httpx.Response(200, json={"name": "api"})
    )
    for choice in (True, False):
        await _call(mcp, "add_service", app_root="/ws/t", name="api", type="webservice",
                    include_samples=choice)
        assert json.loads(route.calls.last.request.content)["includeSamples"] is choice


@respx.mock
async def test_remove_service_passes_dry_run_flag(mcp) -> None:
    route = respx.delete(f"{BASE}/v1/services/svc").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(mcp, "remove_service", app_root="/ws/t", name="svc", dry_run=True)
    query = _query(route.calls.last.request)
    assert "app_root=/ws/t" in query
    assert "dry_run=true" in query


@respx.mock
async def test_add_handler_nested_path(mcp) -> None:
    route = respx.post(f"{BASE}/v1/services/svc/handlers").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(
        mcp,
        "add_handler",
        app_root="/ws/t",
        service="svc",
        method="onOrder",
        message_type="OrderRequest",
    )
    assert b"onOrder" in route.calls.last.request.content
    assert b"OrderRequest" in route.calls.last.request.content


@respx.mock
async def test_apply_model_posts_the_whole_edit_list(mcp) -> None:
    route = respx.post(f"{BASE}/v1/model/batch").mock(
        return_value=httpx.Response(200, json={"items": [], "applied": True})
    )
    await mcp.call_tool(
        "apply_model",
        {
            "app_root": "/ws/t",
            "edits": [
                {"kind": "message", "service": "proc", "name": "PlaceOrder",
                 "fields": [{"name": "qty", "type": "Long"}]},
                {"kind": "fields", "service": "proc", "name": "PlaceOrder",
                 "scope": "messages", "fields": [{"name": "symbol", "type": "String"}]},
            ],
        },
    )
    body = route.calls.last.request.content
    # Order matters on the wire: a fields edit following the message that
    # defines it is the normal shape.
    assert body.index(b"PlaceOrder") < body.index(b"symbol")
    assert b"\"kind\": \"message\"" in body or b'"kind":"message"' in body


@respx.mock
async def test_add_field_sends_the_batch_array_when_given_one(mcp) -> None:
    route = respx.post(f"{BASE}/v1/services/svc/fields").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await mcp.call_tool(
        "add_field",
        {
            "app_root": "/ws/t",
            "service": "svc",
            "scope": "messages",
            "type": "Tick",
            "fields": [{"name": "a", "type": "Long"}, {"name": "b", "type": "String"}],
        },
    )
    body = route.calls.last.request.content
    assert b'"a"' in body and b'"b"' in body


@respx.mock
async def test_list_config_fragments_sends_scope_path_and_selector(mcp) -> None:
    route = respx.get(f"{BASE}/v1/config/fragments").mock(
        return_value=httpx.Response(200, json=[])
    )
    await _call(
        mcp,
        "list_config_fragments",
        app_root="/ws/t",
        scope_path=["xvms", "templates"],
        tag="xvm",
        name="inference",
    )
    query = _query(route.calls.last.request)
    # A repeated param per segment is what JAX-RS List<String> expects.
    assert "scope_path=xvms" in query
    assert "scope_path=templates" in query
    assert "tag=xvm" in query
    assert "name=inference" in query


@respx.mock
async def test_list_config_fragments_omits_unset_narrowing(mcp) -> None:
    """An unset selector must not arrive as an empty string, which would
    narrow to fragments whose name really is ""."""
    route = respx.get(f"{BASE}/v1/config/fragments").mock(
        return_value=httpx.Response(200, json=[])
    )
    await _call(mcp, "list_config_fragments", app_root="/ws/t")
    query = _query(route.calls.last.request)
    assert "tag=" not in query
    assert "name=" not in query
    assert "scope_path=" not in query


@respx.mock
async def test_update_handler_puts_the_body_to_the_method_path(mcp) -> None:
    route = respx.put(f"{BASE}/v1/services/svc/handlers/onOrder").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(
        mcp,
        "update_handler",
        app_root="/ws/t",
        service="svc",
        method="onOrder",
        body="int a = 1;",
    )
    assert b"int a = 1;" in route.calls.last.request.content
    assert "app_root=/ws/t" in _query(route.calls.last.request)


@respx.mock
async def test_list_handlers_omits_bodies_by_default(mcp) -> None:
    """The default has to stay cheap: a listing that dumps every body is the
    waste this surface exists to remove."""
    route = respx.get(f"{BASE}/v1/services/svc/handlers").mock(
        return_value=httpx.Response(200, json=[])
    )
    await _call(mcp, "list_handlers", app_root="/ws/t", service="svc")
    assert "include_body=false" in _query(route.calls.last.request)

    await _call(mcp, "list_handlers", app_root="/ws/t", service="svc", include_body=True)
    assert "include_body=true" in _query(route.calls.last.request)


@respx.mock
async def test_add_message_sends_fields_list(mcp) -> None:
    route = respx.post(f"{BASE}/v1/services/svc/messages").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await mcp.call_tool(
        "add_message",
        {
            "app_root": "/ws/t",
            "service": "svc",
            "name": "PlaceOrder",
            "fields": [{"name": "qty", "type": "int"}],
        },
    )
    body = route.calls.last.request.content
    assert b"PlaceOrder" in body
    assert b"qty" in body


@respx.mock
async def test_add_message_forwards_roe_scope(mcp) -> None:
    route = respx.post(f"{BASE}/v1/services/svc/messages").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await mcp.call_tool(
        "add_message",
        {"app_root": "/ws/t", "service": "svc", "name": "SharedEvent", "scope": "roe"},
    )
    assert "scope=roe" in _query(route.calls.last.request)


@respx.mock
async def test_add_message_entity_routes_to_message_entities_path(mcp) -> None:
    route = respx.post(f"{BASE}/v1/services/svc/message-entities").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await mcp.call_tool(
        "add_message_entity",
        {
            "app_root": "/ws/t",
            "service": "svc",
            "name": "Money",
            "fields": [{"name": "amount", "type": "Long"}],
            "scope": "messages",
        },
    )
    body = route.calls.last.request.content
    assert b"Money" in body
    assert b"amount" in body
    assert "scope=messages" in _query(route.calls.last.request)


@respx.mock
async def test_add_collection_sends_is_and_contains(mcp) -> None:
    route = respx.post(f"{BASE}/v1/services/svc/collections").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await mcp.call_tool(
        "add_collection",
        {"app_root": "/ws/t", "service": "svc", "name": "byId",
         "is_": "StringMap", "contains": "Account"},
    )
    body = route.calls.last.request.content
    assert b'"is": "StringMap"' in body or b'"is":"StringMap"' in body
    assert b"Account" in body


@respx.mock
async def test_remove_state_entity_passes_force_flag(mcp) -> None:
    route = respx.delete(f"{BASE}/v1/services/svc/state-entities/Account").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(mcp, "remove_state_entity", app_root="/ws/t", service="svc", name="Account", force=True)
    assert "force=true" in _query(route.calls.last.request)


@respx.mock
async def test_list_config_fragments_omits_profile_when_none(mcp) -> None:
    route = respx.get(f"{BASE}/v1/config/fragments").mock(
        return_value=httpx.Response(200, json=[])
    )
    await _call(mcp, "list_config_fragments", app_root="/ws/t")
    assert _query(route.calls.last.request) == "app_root=/ws/t"


@respx.mock
async def test_add_config_fragment_posts_scope_and_xml(mcp) -> None:
    route = respx.post(f"{BASE}/v1/config/fragments").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(
        mcp,
        "add_config_fragment",
        app_root="/ws/t",
        scope_path=["buses"],
        xml="<bus name='aux'/>",
    )
    body = route.calls.last.request.content
    assert b"buses" in body
    assert b"<bus name='aux'/>" in body


@respx.mock
async def test_validate_config_hits_validate_endpoint(mcp) -> None:
    respx.post(f"{BASE}/v1/config/validate").mock(
        return_value=httpx.Response(200, json={"ok": True, "errors": []})
    )
    await _call(mcp, "validate_config", app_root="/ws/t")


@respx.mock
async def test_factory_ids_next_returns_int_wrapper(mcp) -> None:
    respx.get(f"{BASE}/v1/factory-ids/next").mock(
        return_value=httpx.Response(200, json={"nextAvailableId": 5})
    )
    await _call(mcp, "next_factory_id", app_root="/ws/t")


@respx.mock
async def test_get_config_returns_raw_xml(mcp) -> None:
    respx.get(f"{BASE}/v1/config").mock(
        return_value=httpx.Response(200, text="<config><buses/></config>")
    )
    await _call(mcp, "get_config", app_root="/ws/t")


@respx.mock
async def test_add_rest_endpoint_posts_the_body(mcp) -> None:
    route = respx.post(f"{BASE}/v1/services/gateway/rest-endpoints").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(mcp, "add_rest_endpoint", app_root="/ws/t", webservice="gateway",
                method="GET", path="/orders/{orderId}", body="return Response.ok().build();")
    assert json.loads(route.calls.last.request.content) == {
        "method": "GET", "path": "/orders/{orderId}",
        "body": "return Response.ok().build();", "imports": [],
    }


@respx.mock
async def test_rest_endpoint_is_addressed_by_method_with_the_path_as_a_query(mcp) -> None:
    # the path carries slashes, so it cannot be a path segment of the REST URL
    get = respx.get(f"{BASE}/v1/services/gateway/rest-endpoints/GET").mock(
        return_value=httpx.Response(200, json={"method": "GET"})
    )
    put = respx.put(f"{BASE}/v1/services/gateway/rest-endpoints/GET").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    delete = respx.delete(f"{BASE}/v1/services/gateway/rest-endpoints/DELETE").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(mcp, "get_rest_endpoint", app_root="/ws/t", webservice="gateway",
                method="get", path="/orders/{orderId}")
    await _call(mcp, "update_rest_endpoint", app_root="/ws/t", webservice="gateway",
                method="get", path="/orders/{orderId}", body="return null;")
    await _call(mcp, "remove_rest_endpoint", app_root="/ws/t", webservice="gateway",
                method="delete", path="/orders/{orderId}")
    for route in (get, put, delete):
        assert "path=/orders/{orderId}" in _query(route.calls.last.request)
    assert json.loads(put.calls.last.request.content)["body"] == "return null;"


@respx.mock
async def test_service_client_tools_route_to_the_service_clients_resource(mcp) -> None:
    add = respx.post(f"{BASE}/v1/services/gateway/service-clients").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    remove = respx.delete(f"{BASE}/v1/services/gateway/service-clients/order-processor").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(mcp, "add_service_client", app_root="/ws/t", webservice="gateway", service="order-processor")
    await _call(mcp, "remove_service_client", app_root="/ws/t", webservice="gateway",
                service="order-processor", force=True)
    assert json.loads(add.calls.last.request.content) == {"service": "order-processor"}
    assert "force=true" in _query(remove.calls.last.request)


@respx.mock
async def test_allowed_engines_tools_route_to_the_agent(mcp) -> None:
    got = respx.get(f"{BASE}/v1/services/assistant/allowed-engines").mock(return_value=httpx.Response(200, json={}))
    put = respx.put(f"{BASE}/v1/services/assistant/allowed-engines").mock(return_value=httpx.Response(200, json={}))
    await _call(mcp, "get_allowed_engines", app_root="/ws/t", agent="assistant")
    await _call(mcp, "set_allowed_engines", app_root="/ws/t", agent="assistant", engines={"orders": ["LookupOrder"]})
    assert got.called
    assert json.loads(put.calls.last.request.content) == {"engines": {"orders": ["LookupOrder"]}}


@respx.mock
async def test_service_purpose_tools_route_to_the_service(mcp) -> None:
    got = respx.get(f"{BASE}/v1/services/orders/purpose").mock(return_value=httpx.Response(200, json={}))
    put = respx.put(f"{BASE}/v1/services/orders/purpose").mock(return_value=httpx.Response(200, json={"applied": True}))
    added = respx.post(f"{BASE}/v1/services").mock(return_value=httpx.Response(200, json={"name": "orders"}))
    await _call(mcp, "get_service_purpose", app_root="/ws/t", service="orders")
    await _call(mcp, "set_service_purpose", app_root="/ws/t", service="orders", purpose="Takes orders.")
    await _call(mcp, "add_service", app_root="/ws/t", name="orders", type="processor", purpose="Takes orders.")
    assert got.called
    assert json.loads(put.calls.last.request.content) == {"purpose": "Takes orders."}
    assert json.loads(added.calls.last.request.content)["purpose"] == "Takes orders."


@respx.mock
async def test_request_reply_tools_route_to_the_requesters_targets(mcp) -> None:
    listed = respx.get(f"{BASE}/v1/services/caller/request-reply-targets").mock(
        return_value=httpx.Response(200, json=[])
    )
    enable = respx.post(f"{BASE}/v1/services/caller/request-reply-targets").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    disable = respx.delete(f"{BASE}/v1/services/caller/request-reply-targets/order-processor").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(mcp, "list_request_reply_targets", app_root="/ws/t", service="caller")
    await _call(mcp, "enable_request_reply_with", app_root="/ws/t", service="caller", target="order-processor")
    await _call(mcp, "disable_request_reply_with", app_root="/ws/t", service="caller",
                target="order-processor", force=True)
    assert listed.called
    assert json.loads(enable.calls.last.request.content) == {"target": "order-processor"}
    assert "force=true" in _query(disable.calls.last.request)


@respx.mock
async def test_list_service_clients_routes_by_webservice_by_service_or_both(mcp) -> None:
    held = respx.get(f"{BASE}/v1/services/gateway/service-clients").mock(
        return_value=httpx.Response(200, json=[])
    )
    callers = respx.get(f"{BASE}/v1/service-clients").mock(return_value=httpx.Response(200, json=[]))
    await _call(mcp, "list_service_clients", app_root="/ws/t", webservice="gateway")
    assert "service=" not in _query(held.calls.last.request)
    await _call(mcp, "list_service_clients", app_root="/ws/t", webservice="gateway", service="order-processor")
    assert "service=order-processor" in _query(held.calls.last.request)
    await _call(mcp, "list_service_clients", app_root="/ws/t", service="order-processor")
    assert "service=order-processor" in _query(callers.calls.last.request)
    # with neither, the REST service is the one that refuses it
    await _call(mcp, "list_service_clients", app_root="/ws/t")
    assert "service=" not in _query(callers.calls.last.request)


@respx.mock
async def test_agent_config_tools_route_to_the_services_agent_resource(mcp) -> None:
    get = respx.get(f"{BASE}/v1/services/assistant/agent").mock(
        return_value=httpx.Response(200, json={"model": "claude-opus-5-5"})
    )
    put = respx.put(f"{BASE}/v1/services/assistant/agent").mock(
        return_value=httpx.Response(200, json={"applied": True})
    )
    await _call(mcp, "get_agent_config", app_root="/ws/t", name="assistant")
    await _call(mcp, "update_agent_config", app_root="/ws/t", name="assistant",
                model="claude-haiku-5-5", max_turns=3, allowed_tools=["Read"], dry_run=True)
    assert "app_root=/ws/t" in _query(get.calls.last.request)
    assert "dry_run=true" in _query(put.calls.last.request)
    assert json.loads(put.calls.last.request.content) == {
        "model": "claude-haiku-5-5", "maxTurns": 3, "allowedTools": ["Read"],
        "purpose": None, "systemPrompt": None,
    }


@respx.mock
async def test_send_xar_puts_the_link_in_the_body_never_the_url(mcp) -> None:
    """RUMI-711: the upload link is a credential, so it must not appear in the URL (or an access log)."""
    link = "https://cloud.example/api/v1/xar-uploads/opaque-secret"
    reply = {"xar": "sha256:ab", "system": "demo", "version": "1.0.0", "size_bytes": 12}
    route = respx.post(f"{BASE}/v1/xar-uploads").mock(return_value=httpx.Response(200, json=reply))
    await _call(mcp, "send_xar", app_root="/ws/t", upload_url=link)
    request = route.calls.last.request
    assert "opaque-secret" not in str(request.url)
    assert "app_root=/ws/t" in _query(request)
    assert json.loads(request.content) == {"upload_url": link, "xar_path": None}
