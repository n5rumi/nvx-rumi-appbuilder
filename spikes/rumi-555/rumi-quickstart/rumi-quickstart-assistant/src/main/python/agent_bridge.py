"""Agent process for the RUMI-555 spike, owned by the service's custom connector.

Protocol: JSON lines. The connector writes one object per line to stdin and reads one object per
line from stdout. Anything for humans goes to stderr, never stdout.

  in : {"op": "turn", "sessionId": str, "turnId": str, "prompt": str, "resume": bool}
  out: {"sessionId": str, "turnId": str, "seq": int, "kind": str, "payload": str}
       kind is one of: text, thinking, tool_use, tool_result, result, error

Modes:
  --stub  canned events, no model, no network, no API key (used by tests and the release gate)
  (none)  a real turn through the Claude Agent SDK; the Rumi session id IS the SDK session id
"""
import asyncio
import json
import sys

STUB = "--stub" in sys.argv
# Ack chain: after each event, wait until the connector says it is stored before producing the next.
ACKCHAIN = "--ackchain" in sys.argv
_stored = None  # asyncio.Queue of {"op": "stored", ...} lines, set in main()
MODEL = "claude-opus-5-5"


def emit(session_id, turn_id, seq, kind, payload):
    sys.stdout.write(json.dumps({"sessionId": session_id, "turnId": turn_id, "seq": seq,
                                 "kind": kind, "payload": payload}) + "\n")
    sys.stdout.flush()


async def emit_stored(session_id, turn_id, seq, kind, payload):
    """Emit one event; in ack-chain mode, return only once the service has stored it."""
    emit(session_id, turn_id, seq, kind, payload)
    if ACKCHAIN:
        ack = await _stored.get()
        assert ack.get("seq") == seq, "stored ack out of order: %r for seq %d" % (ack, seq)


_stub_turns = {}


async def stub_turn(req):
    sid, tid = req["sessionId"], req["turnId"]
    count = _stub_turns.get(sid, 0) + 1
    _stub_turns[sid] = count
    await emit_stored(sid, tid, 1, "text", "Thinking about: " + req["prompt"])
    await emit_stored(sid, tid, 2, "text", "This is turn %d of session %s." % (count, sid))
    await emit_stored(sid, tid, 3, "result", "stub reply to '%s' (turn %d)" % (req["prompt"], count))


async def real_turn(req):
    from claude_agent_sdk import (AssistantMessage, ClaudeAgentOptions, ResultMessage, TextBlock,
                                  ThinkingBlock, ToolResultBlock, ToolUseBlock, UserMessage, query)
    sid, tid = req["sessionId"], req["turnId"]
    if req.get("resume"):
        options = ClaudeAgentOptions(model=MODEL, resume=sid, max_turns=3, allowed_tools=[])
    else:
        options = ClaudeAgentOptions(model=MODEL, session_id=sid, max_turns=3, allowed_tools=[])
    seq = 0
    async for msg in query(prompt=req["prompt"], options=options):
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
                    emit(sid, tid, seq, "tool_result", json.dumps({"id": block.tool_use_id}))
        elif isinstance(msg, ResultMessage):
            seq += 1
            emit(sid, tid, seq, "error" if msg.is_error else "result", msg.result or "")


async def main():
    global _stored
    _stored = asyncio.Queue()
    turns = asyncio.Queue()
    run_turn = stub_turn if STUB else real_turn
    loop = asyncio.get_running_loop()

    async def read_stdin():
        while True:
            line = await loop.run_in_executor(None, sys.stdin.readline)
            if not line:
                await turns.put(None)
                break
            msg = json.loads(line)
            if msg.get("op") == "stored":
                await _stored.put(msg)
            elif msg.get("op") == "turn":
                await turns.put(msg)

    reader = asyncio.create_task(read_stdin())
    while True:
        req = await turns.get()
        if req is None:
            break
        try:
            await run_turn(req)
        except Exception as e:  # report the failure as the turn's final event, never die silently
            emit(req.get("sessionId", ""), req.get("turnId", ""), 0, "error", "%s: %s" % (type(e).__name__, e))
    await reader
    print("agent bridge: stdin closed, exiting", file=sys.stderr)


if __name__ == "__main__":
    asyncio.run(main())
