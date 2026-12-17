"""The {{ServiceDisplayName}} agent process, owned by the service's AgentConnector.

Protocol: JSON lines. The connector writes one object per line to stdin; this writes one object per line
to stdout. Anything for humans goes to stderr, never stdout.

  in : {"op": "turn", "sessionId", "turnId", "prompt", "resume": bool}
       {"op": "stop", "sessionId", "turnId"}
       {"op": "stored", "sessionId", "appendId"}          an append is in the service's replicated state
       {"op": "seed", "sessionId", "subpath", "data", "more": bool}
                                                       a stored transcript, pushed to a fresh process (failover)
  out: {"sessionId", "turnId", "seq", "kind", "payload"}
       kind: text, thinking, tool_use, tool_result, result, error, stopped, mirror_error
       {"op": "append", "sessionId", "subpath", "appendId", "entries": [...]}

Conversations (RUMI-558): the Agent SDK's session_store is RumiSessionStore. Its append() forwards the entries to
the service, which stores them in replicated state, and returns only once the service answers "stored". After a
failover the new primary pushes every stored transcript back ("seed") before any turn, and load() serves resumes
from that, so a conversation continues on whichever member is primary.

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
import uuid

STUB = "--stub" in sys.argv


def emit(session_id, turn_id, seq, kind, payload):
    sys.stdout.write(json.dumps({"sessionId": session_id, "turnId": turn_id, "seq": seq,
                                 "kind": kind, "payload": payload}) + "\n")
    sys.stdout.flush()


class RumiSessionStore:
    """The Agent SDK's session store: transcripts live in the service's replicated state, not on this host.

    Keys are (session id, subpath). The SDK's project_key is ignored on purpose: it derives from this process's
    working directory, which can differ between the members of a cluster, and one agent is one project.
    """

    def __init__(self):
        self._entries = {}   # (sessionId, subpath) -> [entry, ...]
        self._uuids = {}     # (sessionId, subpath) -> {uuid, ...}, so a re-sent entry is stored once
        self._partial = {}   # (sessionId, subpath) -> [piece, ...] of a seeded entry still arriving
        self._waiting = {}   # appendId -> Future, resolved by the service's "stored"
        self._next_id = 0

    @staticmethod
    def _key(key):
        return key["session_id"], key.get("subpath") or ""

    def _remember(self, k, entry):
        self._entries.setdefault(k, []).append(entry)
        if entry.get("uuid"):
            self._uuids.setdefault(k, set()).add(entry["uuid"])

    async def append(self, key, entries):
        k = self._key(key)
        seen = self._uuids.get(k, set())
        fresh = [e for e in entries if not e.get("uuid") or e["uuid"] not in seen]
        if fresh:
            for entry in fresh:
                self._remember(k, entry)
            self._next_id += 1
            append_id = self._next_id
            stored = asyncio.get_running_loop().create_future()
            self._waiting[append_id] = stored
            sys.stdout.write(json.dumps({"op": "append", "sessionId": k[0], "subpath": k[1],
                                         "appendId": append_id, "entries": fresh}) + "\n")
            sys.stdout.flush()
            await stored  # returns only once the entries are in the service's replicated state

    async def load(self, key):
        return list(self._entries[self._key(key)]) if self._key(key) in self._entries else None

    async def list_subkeys(self, key):
        return [sub for (sid, sub) in self._entries if sid == key["session_id"] and sub]

    def stored(self, req):
        stored = self._waiting.pop(req.get("appendId"), None)
        if stored is not None and not stored.done():
            stored.set_result(None)

    def seed(self, req):
        k = (req["sessionId"], req.get("subpath") or "")
        self._partial.setdefault(k, []).append(req.get("data") or "")
        if not req.get("more"):
            self._remember(k, json.loads("".join(self._partial.pop(k))))


STORE = RumiSessionStore()


async def stub_turn(req):
    """Canned events, through the same session store as a real turn, so tests prove the transcript's path."""
    sid, tid = req["sessionId"], req["turnId"]
    key = {"project_key": "stub", "session_id": sid}
    history = []
    if req.get("resume"):
        history = await STORE.load(key)
        if history is None:  # as the SDK does: a session that cannot be loaded cannot be resumed
            raise RuntimeError("no stored transcript for session %s to resume" % sid)
    count = 1 + sum(1 for entry in history if entry.get("type") == "user")
    prompt = req["prompt"]
    await STORE.append(key, [{"type": "user", "uuid": str(uuid.uuid4()), "prompt": prompt}])
    if prompt.startswith("noise:"):
        print("not an event: a library writing to stdout", flush=True)  # the connector must skip this line
    emit(sid, tid, 1, "text", "Thinking about: " + prompt)
    if prompt.startswith("slow:"):
        await asyncio.sleep(30)  # lets a test stop a turn in flight
    if prompt.startswith("big:"):
        reply = "x" * 40000  # larger than one Rumi string: the connector must split it, reply and transcript entry
    else:
        reply = "stub reply to '%s' (turn %d of this session)" % (prompt, count)
    await STORE.append(key, [{"type": "assistant", "uuid": str(uuid.uuid4()), "text": reply}])
    emit(sid, tid, 2, "result", reply)


def _system_prompt():
    here = os.path.dirname(os.path.abspath(__file__))
    path = os.path.join(here, "system_prompt.md")
    return open(path, encoding="utf-8").read() if os.path.exists(path) else None


async def real_turn(req):
    from claude_agent_sdk import (AssistantMessage, ClaudeAgentOptions, MirrorErrorMessage, ResultMessage,
                                  TextBlock, ThinkingBlock, ToolResultBlock, ToolUseBlock, UserMessage, query)
    sid, tid = req["sessionId"], req["turnId"]
    tools = [t.strip() for t in os.environ.get("RUMI_AGENT_ALLOWED_TOOLS", "").split(",") if t.strip()]
    options = dict(
        model=os.environ.get("RUMI_AGENT_MODEL") or None,
        max_turns=int(os.environ.get("RUMI_AGENT_MAX_TURNS", "10")),
        allowed_tools=tools,
        cwd=os.environ.get("RUMI_AGENT_CWD") or None,
        setting_sources=[],  # never load the host's project or user settings into the agent
        system_prompt=_system_prompt(),
        # Every transcript entry goes to the service's replicated state as it is written, and the SDK flushes
        # before it yields the turn's result, so a turn's reply never goes out ahead of its transcript.
        session_store=STORE,
        session_store_flush="eager",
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
        elif isinstance(msg, MirrorErrorMessage):
            # The SDK gave up on storing a batch: a failover now would resume this session without it.
            seq += 1
            emit(sid, tid, seq, "mirror_error", msg.error or "a transcript batch could not be stored")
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
        if req.get("op") == "stored":
            STORE.stored(req)
        elif req.get("op") == "seed":
            STORE.seed(req)
        elif req.get("op") == "turn":
            running[key] = asyncio.create_task(run(req))
        elif req.get("op") == "stop" and key in running:
            running[key].cancel()
    for task in list(running.values()):
        task.cancel()
    print("agent process: stdin closed, exiting", file=sys.stderr)


if __name__ == "__main__":
    asyncio.run(main())
