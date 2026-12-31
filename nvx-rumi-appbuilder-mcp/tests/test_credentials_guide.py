"""RUMI-713: rumi-dev://guide/credentials tells a coding agent how an app's users connect external APIs.

A summary with pointers, like the other guides. These tests keep it honest: every tool it names exists, every
operation and message field it names is what ServiceBuilder generates, and every generated method it names is in
the snippet App Builder writes.
"""

from __future__ import annotations

import pathlib
import re

import pytest

from rumi_appbuilder_mcp.server import build_server

pytestmark = pytest.mark.anyio

URI = "rumi-dev://guide/credentials"
REPO = pathlib.Path(__file__).resolve().parents[2]
SDK = REPO / "nvx-rumi-appbuilder-sdk/src/main"
SERVICE_BUILDER = SDK / "java/com/neeve/appbuilder/ServiceBuilder.java"
CREDENTIALS_SNIPPET = SDK / "resources/templates/maven/snippets/credentials/Credentials.java"


@pytest.fixture
def mcp():
    return build_server(base_url="http://test")


async def _body(mcp) -> str:
    chunks = list(await mcp.read_resource(URI))
    return "".join(getattr(c, "content", "") or "" for c in chunks)


def _java_table(name: str) -> list[list[str]]:
    """Rows of one of ServiceBuilder's String[][] tables, e.g. CREDENTIAL_OPERATIONS."""
    src = SERVICE_BUILDER.read_text(encoding="utf-8")
    block = re.search(name + r" = \{(.*?)\n    \};", src, re.S)
    assert block, f"{name} moved or changed shape in ServiceBuilder.java"
    return [re.findall(r'"([^"]+)"', row) for row in re.findall(r"\{([^{}]+)\}", block.group(1))]


async def test_the_guide_is_discoverable(mcp) -> None:
    rs = {str(r.uri): r for r in await mcp.list_resources()}
    assert URI in rs, f"the credentials guide is not listed: {sorted(rs)}"
    assert rs[URI].mimeType == "text/markdown"
    assert rs[URI].description


async def test_every_tool_it_names_exists(mcp) -> None:
    body = await _body(mcp)
    tools = {t.name for t in await mcp.list_tools()}
    named = set(re.findall(r"`([a-z]+(?:_[a-z]+)+)(?:\(|`)", body)) | set(re.findall(r"\b([a-z]+_credential[a-z_]*)\b", body))
    named = {n for n in named if n.split("_")[0] in {"add", "set", "get", "list", "enable", "disable", "remove"}}
    assert named <= tools, f"the guide names tools that do not exist: {sorted(named - tools)}"
    for tool in ("add_credential_connector", "list_credential_connectors", "remove_credential_connector",
                 "enable_credentials", "set_agent_connections", "get_agent_connections", "add_service_client",
                 "enable_request_reply_with"):
        assert tool in body, f"the guide does not name {tool}"


async def test_its_operations_and_messages_are_the_generated_ones(mcp) -> None:
    body = await _body(mcp)
    operations = _java_table("CREDENTIAL_OPERATIONS")
    assert operations, "no credential operations found"
    for name, request, reply in operations:
        assert f"| `{name}` | `{request}`" in body, f"the guide's table does not have {name} taking {request}"
        assert f"`{reply}`" in body, f"the guide does not name {name}'s reply {reply}"
    fields = {f.split(":")[0] for row in _java_table("CREDENTIAL_MESSAGES") for f in row[1:]}
    for field in ("fieldsJson", "redirectUri", "authorizeUrl", "code", "oauthState", "userId", "connector"):
        assert field in fields, f"{field} is not a field of any credential message"
        assert field in body, f"the guide does not name {field}"


async def test_the_generated_methods_it_names_exist(mcp) -> None:
    body = await _body(mcp)
    snippet = CREDENTIALS_SNIPPET.read_text(encoding="utf-8")
    assert "public static Connection get(final long userId, final String connector)" in snippet
    assert 'Credentials.get(userId, "crm")' in body
    for member in ("url", "headers"):
        assert f"public final" in snippet and f" {member};" in snippet, member
        assert f"crm.{member}" in body, member
    assert "onCredentialUpdate" in body


async def test_it_says_what_it_does_not_cover(mcp) -> None:
    body = await _body(mcp)
    assert "## What it does not cover" in body
    for gap in ("RUMI-649", "Event-sourced", "login"):
        assert gap in body, gap


async def test_the_tools_that_set_up_credentials_point_to_it(mcp) -> None:
    tools = {t.name: t for t in await mcp.list_tools()}
    for name in ("add_credential_connector", "enable_credentials", "set_agent_connections"):
        assert URI in (tools[name].description or ""), f"{name} does not point to {URI}"
