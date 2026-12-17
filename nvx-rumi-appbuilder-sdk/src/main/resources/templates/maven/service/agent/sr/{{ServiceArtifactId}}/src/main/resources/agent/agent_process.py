"""The {{ServiceDisplayName}} agent process, owned by the service's AgentConnector.

Protocol: JSON lines. The connector writes one object per line to stdin; this writes one object per line
to stdout. Anything for humans goes to stderr, never stdout.

  in : {"op": "turn", "sessionId", "turnId", "prompt", "resume": bool}
       {"op": "stop", "sessionId", "turnId"}
  out: {"sessionId", "turnId", "seq", "kind", "payload"}
       kind: text, thinking, tool_use, tool_result, result, error, stopped

Modes:
  --stub  canned events, no model, no network, no API key (tests and the release gate)
  (none)  real turns through the Claude Agent SDK. The Rumi session id IS the SDK session id.

Settings come from the environment, set by the connector from the service's config: RUMI_AGENT_MODEL,
RUMI_AGENT_MAX_TURNS, RUMI_AGENT_ALLOWED_TOOLS (comma-separated), RUMI_AGENT_CWD, ANTHROPIC_BASE_URL.
The system prompt is system_prompt.md beside this file in the service's resources. The API key comes
only from the environment.
"""
import asyncio
import json
import os
import sys

STUB = "--stub" in sys.argv


def emit(session_id, turn_id, seq, kind, payload):
    sys.stdout.write(json.dumps({"sessionId": session_id, "turnId": turn_id, "seq": seq,
                                 "kind": kind, "payload": payload}) + "\n")
    sys.stdout.flush()


_stub_turns = {}


async def stub_turn(req):
    sid, tid = req["sessionId"], req["turnId"]
    count = _stub_turns.get(sid, 0) + 1
    _stub_turns[sid] = count
    prompt = req["prompt"]
    if prompt.startswith("noise:"):
        print("not an event: a library writing to stdout", flush=True)  # the connector must skip this line
    emit(sid, tid, 1, "text", "Thinking about: " + prompt)
    if prompt.startswith("slow:"):
        await asyncio.sleep(30)  # lets a test stop a turn in flight
    if prompt.startswith("big:"):
        emit(sid, tid, 2, "result", "x" * 40000)  # larger than one Rumi string: the connector must split it
    else:
        emit(sid, tid, 2, "result", "stub reply to '%s' (turn %d of this session)" % (prompt, count))


def _system_prompt():
    here = os.path.dirname(os.path.abspath(__file__))
    path = os.path.join(here, "system_prompt.md")
    return open(path, encoding="utf-8").read() if os.path.exists(path) else None


async def real_turn(req):
    from claude_agent_sdk import (AssistantMessage, ClaudeAgentOptions, ResultMessage, TextBlock,
                                  ThinkingBlock, ToolResultBlock, ToolUseBlock, UserMessage, query)
    sid, tid = req["sessionId"], req["turnId"]
    tools = [t.strip() for t in os.environ.get("RUMI_AGENT_ALLOWED_TOOLS", "").split(",") if t.strip()]
    options = dict(
        model=os.environ.get("RUMI_AGENT_MODEL") or None,
        max_turns=int(os.environ.get("RUMI_AGENT_MAX_TURNS", "10")),
        allowed_tools=tools,
        cwd=os.environ.get("RUMI_AGENT_CWD") or None,
        setting_sources=[],  # never load the host's project or user settings into the agent
        system_prompt=_system_prompt(),
    )
    if req.get("resume"):
        options["resume"] = sid
    else:
        options["session_id"] = sid
    seq = 0
    async for msg in query(prompt=req["prompt"], options=ClaudeAgentOptions(**options)):
        if isinstance(msg, AssistantMessage):
            for block in msg.content:
                seq += 1
                if isinstance(block, TextBlock):
                    emit(sid, tid, seq, "text", block.text)
                elif isinstance(block, ThinkingBlock):
                    emit(sid, tid, seq, "thinking", block.thinking)
                elif isinstance(block, ToolUseBlock):
                    emit(sid, tid, seq, "tool_use", json.dumps({"name": block.name, "input": block.input}))
        elif isinstance(msg, UserMessage) and isinstance(msg.content, list):
            for block in msg.content:
                if isinstance(block, ToolResultBlock):
                    seq += 1
                    emit(sid, tid, seq, "tool_result", json.dumps({"id": block.tool_use_id, "content": str(block.content)[:4000]}))
        elif isinstance(msg, ResultMessage):
            seq += 1
            emit(sid, tid, seq, "error" if msg.is_error else "result", msg.result or "")


async def main():
    run_turn = stub_turn if STUB else real_turn
    loop = asyncio.get_running_loop()
    running = {}  # (sessionId, turnId) -> asyncio.Task; a turn id is unique only within its session

    async def run(req):
        try:
            await run_turn(req)
        except asyncio.CancelledError:
            emit(req["sessionId"], req["turnId"], 0, "stopped", "the turn was stopped")
        except Exception as e:  # every failure ends the turn with an error event; never die silently
            emit(req.get("sessionId", ""), req.get("turnId", ""), 0, "error", "%s: %s" % (type(e).__name__, e))
        finally:
            running.pop((req.get("sessionId"), req.get("turnId")), None)

    while True:
        line = await loop.run_in_executor(None, sys.stdin.readline)
        if not line:
            break
        req = json.loads(line)
        key = (req.get("sessionId"), req.get("turnId"))
        if req.get("op") == "turn":
            running[key] = asyncio.create_task(run(req))
        elif req.get("op") == "stop" and key in running:
            running[key].cancel()
    for task in list(running.values()):
        task.cancel()
    print("agent process: stdin closed, exiting", file=sys.stderr)


if __name__ == "__main__":
    asyncio.run(main())
