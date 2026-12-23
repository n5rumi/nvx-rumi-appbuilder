"""RUMI-593: rumi-dev://guide/agents tells a coding agent how to call an agent service.

The tools can scaffold and configure an agent, but how to call one lives only in the generated code, and the Rumi
docs reach a box only after a release. The guide is a summary with pointers, like the web-tier guide; these tests
keep its load-bearing claims true, and its message fields in step with the SDK that defines the messages.
"""

from __future__ import annotations

import pathlib
import re

import pytest

from rumi_appbuilder_mcp.server import build_server

pytestmark = pytest.mark.anyio

URI = "rumi-dev://guide/agents"
REPO = pathlib.Path(__file__).resolve().parents[2]
SERVICE_BUILDER = REPO / "nvx-rumi-appbuilder-sdk/src/main/java/com/neeve/appbuilder/ServiceBuilder.java"


@pytest.fixture
def mcp():
    return build_server(base_url="http://test")


async def _body(mcp) -> str:
    chunks = list(await mcp.read_resource(URI))
    return "".join(getattr(c, "content", "") or "" for c in chunks)


def _shared_agent_messages() -> dict[str, list[str]]:
    """ServiceBuilder.SHARED_AGENT_MESSAGES, the source of truth: message name -> field names."""
    source = SERVICE_BUILDER.read_text(encoding="utf-8")
    block = source[source.index("SHARED_AGENT_MESSAGES = {"):]
    block = block[: block.index("};")]
    messages = {}
    for row in re.findall(r"\{([^{}]*)\}", block):
        names = [n.split(":")[0] for n in re.findall(r'"([^"]+)"', row)]
        messages[names[0]] = names[1:]
    return messages


async def test_the_guide_is_discoverable(mcp) -> None:
    rs = {str(r.uri): r for r in await mcp.list_resources()}
    assert URI in rs, f"the agents guide is not listed: {sorted(rs)}"
    assert rs[URI].mimeType == "text/markdown"
    assert rs[URI].description and "calling" in rs[URI].description


async def test_the_guide_names_the_tools(mcp) -> None:
    body = await _body(mcp)
    for tool in ("add_service", "get_agent_config", "update_agent_config", "list_peers", "ask_peer"):
        assert tool in body, f"the guide does not name {tool}"


async def test_every_message_the_guide_lists_has_the_sdks_fields(mcp) -> None:
    body = await _body(mcp)
    messages = _shared_agent_messages()
    # Every caller-facing message the SDK defines. AgentBroadcast is agent-to-agent discovery, and AgentCallTimeout a
    # calling service's own timer (RUMI-591): neither is sent to or by an agent on a caller's behalf.
    caller_facing = [name for name in messages if name not in ("AgentBroadcast", "AgentCallTimeout")]
    assert set(caller_facing) == {"AgentRequest", "AgentStop", "AgentNotification", "AgentReply"}, (
        f"the SDK's shared agent messages changed ({caller_facing}): decide whether a caller needs the new one")
    for name in caller_facing:
        row = next((line for line in body.splitlines() if line.startswith(f"| `{name}` |")), None)
        assert row is not None, f"the guide has no row for {name}"
        listed = [f.strip() for f in row.split("|")[2].split(",")]
        assert listed == messages[name], f"{name}: the guide lists {listed}, the SDK defines {messages[name]}"


async def test_the_guide_states_what_every_caller_must_handle(mcp) -> None:
    body = await _body(mcp)
    assert "`part`" in body and "LAST piece" in body, "a caller that reads AgentReply.text alone shows only the end"
    assert "belongs to the next event" in body, (
        "every long event is split, not only the reply: joining all of a turn's parts glues tool output onto the answer")
    assert "no `requester` gets no reply" in body, "an invalid reply keyed by an empty requester reaches no one"
    assert "ignored with no reply" in body, "only a stop of the running turn is answered"
    assert "timeout" in body, "a request no agent receives gets no reply; a caller must time out"
    assert "UUID" in body


async def test_the_guide_says_what_it_does_not_cover(mcp) -> None:
    body = await _body(mcp)
    assert "## What it does not cover" in body
    assert "RUMI-584" in body
    assert "enabled for request-reply with every agent" in body, "RUMI-591/642: callers are wired for them; say so"
