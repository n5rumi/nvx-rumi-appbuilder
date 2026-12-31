"""Smoke test covering tool registration and MCP surface shape.

Confirms every REST endpoint has a matching tool, the names match the
CLI verb convention, and the tool schemas describe the required args.
Does not actually start a server — uses the FastMCP API to list what
got registered.
"""

from __future__ import annotations

import pytest

from rumi_appbuilder_mcp.server import build_server


EXPECTED_TOOLS: set[str] = {
    # Apps
    "list_apps",
    "get_app",
    "create_app",
    # Services
    "list_services",
    "get_service",
    "add_service",
    "remove_service",
    "get_agent_config",
    "update_agent_config",
    # Handlers
    "list_handlers",
    "get_handler",
    "add_handler",
    "update_handler",
    "remove_handler",
    # Connectors
    "list_connectors",
    "get_connector",
    "add_connector",
    "list_rest_endpoints",
    "get_rest_endpoint",
    "add_rest_endpoint",
    "remove_rest_endpoint",
    "update_rest_endpoint",
    "list_service_clients",
    "get_service_client",
    "add_service_client",
    "remove_service_client",
    "list_request_reply_targets",
    "list_credential_connectors",
    "add_credential_connector",
    "remove_credential_connector",
    "list_credential_uses",
    "enable_credentials",
    "disable_credentials",
    "get_agent_connections",
    "set_agent_connections",
    "get_service_purpose",
    "get_allowed_engines",
    "set_allowed_engines",
    "set_service_purpose",
    "enable_request_reply_with",
    "disable_request_reply_with",
    "remove_connector",
    # Messages
    "list_messages",
    "get_message",
    "add_message",
    "remove_message",
    # Message-model embedded entities
    "list_message_entities",
    "get_message_entity",
    "add_message_entity",
    "remove_message_entity",
    # Fields
    "add_field",
    "apply_model",
    "delete_field",
    "deprecate_field",
    "rename_field",
    # API operations
    "list_operations",
    "get_operation",
    "add_operation",
    "remove_operation",
    "rename_operation",
    # State entities
    "list_state_entities",
    "get_state_entity",
    "add_state_entity",
    "remove_state_entity",
    # Collections
    "list_collections",
    "get_collection",
    "add_collection",
    "remove_collection",
    # Config
    "get_config",
    "list_config_fragments",
    "add_config_fragment",
    "remove_config_fragment",
    "validate_config",
    # Factory IDs
    "list_factory_ids",
    "next_factory_id",
    # Compile (RUMI-416)
    "compile_app",
    "send_xar",
    # Instrumentation (RUMI-415) — reports on the surface, is not part of it
    "tool_usage_report",
}


@pytest.mark.asyncio
async def test_server_registers_every_expected_tool() -> None:
    mcp = build_server("http://localhost:3200")
    tools = await mcp.list_tools()
    registered = {t.name for t in tools}
    missing = EXPECTED_TOOLS - registered
    extra = registered - EXPECTED_TOOLS
    assert not missing, f"expected tools missing: {sorted(missing)}"
    assert not extra, f"unexpected tools present: {sorted(extra)}"


@pytest.mark.asyncio
async def test_apply_model_documents_what_a_caller_cannot_guess() -> None:
    """RUMI-427 (and RUMI-424 before it).

    The description is the only place a caller learns the edit shape: these
    tools are loaded on demand, so nothing else is in front of the model. Two
    requirements have now been discovered by having a call rejected instead —
    `attributes`, and `scope` on a fields edit — so both are pinned here.
    """
    mcp = build_server("http://localhost:3200")
    tools = {t.name: t for t in await mcp.list_tools()}
    desc = tools["apply_model"].description or ""

    assert "attributes" in desc, "the edit shape must name attributes (RUMI-424)"

    # Contiguous phrases, not loose tokens. "fields", "messages", "state" and
    # "roe" all occur elsewhere in this docstring (in the edit-shape list and
    # inside message_entity/state_entity), so asserting on them separately
    # passed even with the whole clause deleted.
    assert 'REQUIRED for kind:"fields"' in desc, \
        "the scope requirement for a fields edit must be stated (RUMI-427)"
    assert "scope is messages|state|roe" in desc, \
        "the legal scope values must be named together (RUMI-427)"
    assert "always writes the service state model" in desc, \
        "state_entity/collection scope handling must be stated (RUMI-427 review)"


@pytest.mark.asyncio
async def test_server_name_is_rumi_dev() -> None:
    # The server advertises itself as rumi-dev, which is what clients
    # see as the mcp__rumi-dev__<tool> prefix.
    mcp = build_server("http://localhost:3200")
    assert mcp.name == "rumi-dev"


@pytest.mark.asyncio
async def test_tool_schemas_describe_required_args() -> None:
    mcp = build_server("http://localhost:3200")
    tools = {t.name: t for t in await mcp.list_tools()}

    # list_apps requires 'under'.
    assert tools["list_apps"].inputSchema["required"] == ["under"]

    # add_service requires app_root, name, type.
    add_service_required = set(tools["add_service"].inputSchema["required"])
    assert {"app_root", "name", "type"} <= add_service_required

    # remove_service requires app_root + name; dry_run is optional.
    remove_service_required = set(tools["remove_service"].inputSchema["required"])
    assert {"app_root", "name"} <= remove_service_required
    assert "dry_run" not in remove_service_required
