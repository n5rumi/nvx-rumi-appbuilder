"""RUMI-643: rumi-dev://guide/request-reply tells a coding agent which of the six request-reply kinds to use.

A summary with pointers, like the other guides. These tests keep it honest: every tool it names exists, every
generated method it names is in the snippet App Builder writes, and it covers each kind.
"""

from __future__ import annotations

import pathlib
import re

import pytest

from rumi_appbuilder_mcp.server import build_server

pytestmark = pytest.mark.anyio

URI = "rumi-dev://guide/request-reply"
REPO = pathlib.Path(__file__).resolve().parents[2]
SNIPPETS = REPO / "nvx-rumi-appbuilder-sdk/src/main/resources/templates/maven/snippets"
AGENT_TOOLS = {"list_engines", "describe_engine", "ask_engine", "send_engine", "list_peers", "ask_peer"}


@pytest.fixture
def mcp():
    return build_server(base_url="http://test")


async def _body(mcp) -> str:
    chunks = list(await mcp.read_resource(URI))
    return "".join(getattr(c, "content", "") or "" for c in chunks)


async def test_the_guide_is_discoverable(mcp) -> None:
    rs = {str(r.uri): r for r in await mcp.list_resources()}
    assert URI in rs, f"the request-reply guide is not listed: {sorted(rs)}"
    assert rs[URI].mimeType == "text/markdown"
    assert rs[URI].description and "which" in rs[URI].description.lower()


async def test_every_tool_it_names_exists(mcp) -> None:
    body = await _body(mcp)
    tools = {t.name for t in await mcp.list_tools()}
    named = set(re.findall(r"`([a-z]+(?:_[a-z]+)+)`", body)) - AGENT_TOOLS
    named = {n for n in named if n.split("_")[0] in {"add", "set", "get", "list", "enable", "disable", "remove"}}
    assert named, "the guide names no tools"
    assert named <= tools, f"the guide names tools that do not exist: {sorted(named - tools)}"
    for tool in ("enable_request_reply_with", "add_service_client", "add_operation", "set_allowed_engines",
                 "set_service_purpose", "list_request_reply_targets", "disable_request_reply_with"):
        assert f"`{tool}`" in body or f"`{tool}(" in body, f"the guide does not name {tool}"


async def test_it_covers_every_kind(mcp) -> None:
    body = await _body(mcp)
    for kind in ("injectRequestAndWaitForReply", "Client.get()", "<Target>Requests.of(_engine, _messageSender)",
                 "AgentCalls", "ask_engine", "send_engine", "ask_peer", "sendReply(request, reply)"):
        assert kind in body, f"the guide does not cover {kind}"


async def test_the_generated_methods_it_names_exist(mcp) -> None:
    body = await _body(mcp)
    request_reply = (SNIPPETS / "requests/RequestReply.java").read_text(encoding="utf-8")
    target = (SNIPPETS / "requests/TargetRequests.java").read_text(encoding="utf-8")
    for method in ("onReply(", "onTimeout(", "of("):
        assert method in body and method in request_reply, method
    assert "public static {{ClassName}} of(final AepEngine engine, final AepMessageSender sender)" in target
    assert "onRequestReplyTimeout" in body
    assert "<asker>-replies" in body and "-replies" in request_reply


async def test_it_says_what_it_does_not_cover(mcp) -> None:
    body = await _body(mcp)
    assert "## What it does not cover" in body
    for gap in ("Partitioned", "RUMI-584", "before 1.0.36"):
        assert gap in body, gap


async def test_the_tools_that_start_request_reply_point_to_it(mcp) -> None:
    tools = {t.name: t for t in await mcp.list_tools()}
    for name in ("enable_request_reply_with", "set_allowed_engines"):
        assert URI in (tools[name].description or ""), name


async def test_the_agents_guide_points_to_it(mcp) -> None:
    chunks = list(await mcp.read_resource("rumi-dev://guide/agents"))
    agents = "".join(getattr(c, "content", "") or "" for c in chunks)
    assert URI in agents and "ask_engine" in agents


def test_the_generated_readme_does_not_contradict_it() -> None:
    """RUMI-712: every generated app's README said handlers could not do request-reply between services, which
    1.0.36's enable_request_reply_with made untrue. Sutra reads the README, so the stale line steered builds away
    from the tool. The README now points here."""
    readme = (REPO / "nvx-rumi-appbuilder-sdk/src/main/resources/templates/maven/app/{{ParentArtifactId}}/README.md"
              ).read_text(encoding="utf-8")
    assert "is not available: a handler" not in readme
    assert "`enable_request_reply_with`" in readme and URI in readme
