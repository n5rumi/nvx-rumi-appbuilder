"""The {{ServiceDisplayName}} agent process, owned by the service's AgentConnector.

Protocol: JSON lines. The connector writes one object per line to stdin; this writes one object per line
to stdout. Anything for humans goes to stderr, never stdout.

  in : {"op": "turn", "sessionId", "turnId", "prompt", "resume": bool, "redrive": bool}
       {"op": "stop", "sessionId", "turnId"}
       {"op": "stored", "sessionId", "ackId"}           what was sent with ackId is in replicated state
       {"op": "seed", "sessionId", "subpath", "data", "more": bool}
                                                       a stored transcript, pushed to a fresh process
       {"op": "ready"}                                 every transcript is here: turns may start
       {"op": "peer", "askId", "kind", "status", "payload"}
                                                       a peer's notification (kind notification) or the end of an ask
  out: {"sessionId", "turnId", "seq", "kind", "payload", "ackId"}
       kind: started, text, thinking, tool_use, tool_result, mirror_error, and last: result, error, stopped
       {"op": "append", "sessionId", "subpath", "ackId", "entries": [...]}
       {"op": "peers", "sessionId", "ackId"}           the peer table comes back as "stored"'s data
       {"op": "ask", "sessionId", "turnId", "askId", "peer", "prompt", "ackId"}

Nothing is lost (RUMI-559): every line written to stdout carries an ackId, and nothing more is written until the
service answers "stored" for it, so each event and transcript entry is in replicated state before the agent goes on.
A turn starts with a "started" event, which releases the service's request transaction after one store commit.

Conversations (RUMI-558): the Agent SDK's session_store is RumiSessionStore. Its append() forwards the entries to
the service, which stores them, and returns once "stored" comes back. A fresh process (after a failover, or after
the connector replaced one that died) is pushed every stored transcript ("seed"), then "ready"; turns sent before
"ready" wait for it, so a resumed session is never loaded before its transcript is here. A turn the old process was
running arrives again with redrive set, and is continued rather than started afresh.

Peers (RUMI-560): a turn has two tools, list_peers and ask_peer. ask_peer sends the peer an ordinary request on
the turn's behalf; the peer's notifications and its reply come back to the tool call. The service refuses an unknown or
silent peer at once, and fails an ask the peer has not replied to in time.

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

# What a re-driven turn is asked, when the SDK session already holds the interrupted turn.
CONTINUE = ("[The service running you restarted or failed over while you were working on the request below. "
            "Everything you had done and said before that is in this conversation. Continue from where you left off "
            "without repeating work already done, and finish the request.]\n\n")


# How long a line may wait for the service's "stored". Far longer than a store commit takes; reaching it means the
# answer was lost, and the turn ends with an error rather than holding its session for ever.
ACK_TIMEOUT_SECONDS = 120


class Acks:
    """Every line this process writes waits for the service's "stored" before the caller goes on."""

    def __init__(self):
        # Ids start at a random point, so a "stored" meant for a process that died never matches a line of this one.
        # Below 2**53, so they survive any JSON reader as exact integers.
        self._next = int.from_bytes(os.urandom(4), "big") << 20
        self._waiting = {}  # ackId -> Future
        self._closed = False

    async def send(self, line):
        """Writes the line and returns once it is stored, with the answer's data when it carries one."""
        if self._closed:
            raise ConnectionError("the service closed this agent process")
        self._next += 1
        ack_id = self._next
        stored = asyncio.get_running_loop().create_future()
        self._waiting[ack_id] = stored
        line["ackId"] = ack_id
        try:
            sys.stdout.write(json.dumps(line) + "\n")
            sys.stdout.flush()
            data = await asyncio.wait_for(stored, ACK_TIMEOUT_SECONDS)
        finally:
            self._waiting.pop(ack_id, None)
        return data

    def stored(self, req):
        stored = self._waiting.pop(req.get("ackId"), None)
        if stored is not None and not stored.done():
            stored.set_result(req.get("data"))

    def fail_all(self):
        """The service has gone: nothing waiting will ever be answered, so stop waiting (the SDK's last transcript flush
        on shutdown waits here, shielded from cancellation)."""
        for waiting in self._waiting.values():
            if not waiting.done():
                waiting.set_exception(ConnectionError("the service closed this agent process"))
        self._waiting.clear()
        self._closed = True


ACKS = Acks()


async def emit(session_id, turn_id, seq, kind, payload):
    await ACKS.send({"sessionId": session_id, "turnId": turn_id, "seq": seq, "kind": kind, "payload": payload})


class RumiSessionStore:
    """The Agent SDK's session store: transcripts live in the service's replicated state, not on this host.

    Keys are (session id, subpath). The SDK's project_key is ignored on purpose: it derives from this process's
    working directory, which can differ between the members of a cluster, and one agent is one project.
    """

    def __init__(self):
        self._entries = {}   # (sessionId, subpath) -> [entry, ...]
        self._uuids = {}     # (sessionId, subpath) -> {uuid, ...}, so a re-sent entry is stored once
        self._partial = {}   # (sessionId, subpath) -> [piece, ...] of a seeded entry still arriving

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
            # Returns only once the entries are in the service's replicated state. They are remembered only then, so
            # an append whose answer never came is sent again in full when the SDK retries it.
            await ACKS.send({"op": "append", "sessionId": k[0], "subpath": k[1], "entries": fresh})
            for entry in fresh:
                self._remember(k, entry)

    async def load(self, key):
        return list(self._entries[self._key(key)]) if self._key(key) in self._entries else None

    async def list_subkeys(self, key):
        return [sub for (sid, sub) in self._entries if sid == key["session_id"] and sub]

    def seed(self, req):
        k = (req["sessionId"], req.get("subpath") or "")
        self._partial.setdefault(k, []).append(req.get("data") or "")
        if not req.get("more"):
            self._remember(k, json.loads("".join(self._partial.pop(k))))


STORE = RumiSessionStore()

# Longest prompt sent to a peer: it travels as one Rumi string.
MAX_ASK_CHARS = 8000


class Peers:
    """The turn's view of the other agents: list them, and ask one for help."""

    def __init__(self):
        self._asks = {}   # askId -> {"notes": [...], "parts": [...], "done": Future}
        self._lines = {}  # (sessionId, peer) -> Lock: a conversation talks to a peer in ONE peer session, which
                          # runs one turn at a time, so asks to the same peer go one after another

    async def list(self, session_id):
        return json.loads(await ACKS.send({"op": "peers", "sessionId": session_id}) or "[]")

    async def ask(self, session_id, turn_id, peer, prompt):
        """The peer's reply as (ok, text): its notifications first, then what it replied, or why the ask failed."""
        if len(prompt) > MAX_ASK_CHARS:
            raise ValueError("a request to a peer can be at most %d characters; this one is %d" % (MAX_ASK_CHARS, len(prompt)))
        ask_id = str(uuid.uuid4())
        state = {"notes": [], "parts": [], "done": asyncio.get_running_loop().create_future()}
        async with self._lines.setdefault((session_id, peer), asyncio.Lock()):
            self._asks[ask_id] = state
            try:
                await ACKS.send({"op": "ask", "sessionId": session_id, "turnId": turn_id, "askId": ask_id, "peer": peer, "prompt": prompt})
                status, text = await state["done"]
            finally:
                self._asks.pop(ask_id, None)
        notes = "".join("[%s] %s\n" % (kind, payload[:500]) for kind, payload in state["notes"][-20:])
        heading = "%s replied" % peer if status == "ok" else "the request to %s failed (%s)" % (peer, status)
        return status == "ok", ("%s's progress:\n%s\n" % (peer, notes) if notes else "") + "%s:\n%s" % (heading, text)

    def answer(self, req):
        state = self._asks.get(req.get("askId"))
        if state is not None:
            payload = req.get("payload") or ""
            if req.get("kind") == "notification" and req.get("status") == "part":
                state["parts"].append(payload)  # a long payload's earlier pieces; its own kind comes with the last
            elif req.get("kind") == "notification":
                state["notes"].append((req.get("status"), "".join(state["parts"]) + payload))
                state["parts"] = []
            elif not state["done"].done():
                state["done"].set_result((req.get("status"), "".join(state["parts"]) + payload))


PEERS = Peers()


class Engines:
    """RUMI-642: the app's engines (services with no agent in them) this agent's configuration allows it to call."""

    async def list(self, session_id):
        return json.loads(await ACKS.send({"op": "engines", "sessionId": session_id}) or "[]")

    async def describe(self, session_id, engine):
        return await ACKS.send({"op": "engine", "sessionId": session_id, "engine": engine}) or ""

    async def ask(self, session_id, turn_id, engine, message, payload):
        """The engine's reply as (ok, text): its reply message as JSON, or why the ask failed."""
        ask_id = str(uuid.uuid4())
        state = {"notes": [], "parts": [], "done": asyncio.get_running_loop().create_future()}
        PEERS._asks[ask_id] = state  # the service answers an engine ask the way it answers a peer ask
        try:
            await ACKS.send({"op": "engine_ask", "sessionId": session_id, "turnId": turn_id, "askId": ask_id,
                             "engine": engine, "message": message, "json": payload})
            status, text = await state["done"]
        finally:
            PEERS._asks.pop(ask_id, None)
        return status == "ok", text if status == "ok" else "the request to %s failed (%s): %s" % (engine, status, text)

    async def send(self, session_id, turn_id, engine, message, payload):
        text = await ACKS.send({"op": "engine_send", "sessionId": session_id, "turnId": turn_id,
                                "engine": engine, "message": message, "json": payload}) or ""
        return not text.startswith("error"), text


ENGINES = Engines()


def as_json(payload):
    """The message's fields as JSON text: a model often passes an object for a parameter named json (review of #64)."""
    return payload if isinstance(payload, str) and payload.strip() else json.dumps(payload or {})


def _no_redirects(headers=None, timeout=None, auth=None):
    """An HTTP client for a user's MCP connection that never follows a redirect: its headers must not go elsewhere."""
    import httpx
    return httpx.AsyncClient(headers=headers, timeout=timeout, auth=auth, follow_redirects=False)


async def _mcp_call(conn, method, *args):
    """One MCP session to a user's connection: initialize, then list_tools() or call_tool(name, arguments)."""
    from mcp import ClientSession
    from mcp.client.streamable_http import streamablehttp_client
    async with streamablehttp_client(conn["url"], headers=conn.get("headers") or {}, httpx_client_factory=_no_redirects) as (r, w, _):
        async with ClientSession(r, w) as session:
            await session.initialize()
            return await getattr(session, method)(*args)


async def mcp_proxy(conn, name):
    """The user's MCP connection as an in-process MCP server: the tools its configuration allows, each forwarded to the
    remote server with the user's headers, which stay in this process. None when the server cannot be listed."""
    from claude_agent_sdk import create_sdk_mcp_server, tool
    allow = conn.get("allow") or []
    try:
        listed = (await _mcp_call(conn, "list_tools")).tools
    except Exception as e:  # noqa: BLE001 - the turn goes on without this connection
        print("connection %s could not be listed (%s)" % (conn["id"], type(e).__name__), file=sys.stderr, flush=True)
        return None
    made, names = [], []
    for remote in listed:
        if "*" in allow or remote.name in allow:
            def make(remote):
                @tool(remote.name, remote.description or remote.name, remote.inputSchema or {"type": "object"})
                async def forward(args):
                    try:
                        result = await _mcp_call(conn, "call_tool", remote.name, args)
                    except Exception as e:  # noqa: BLE001 - a tool error, never a crash of the turn
                        return {"content": [{"type": "text", "text": "%s could not be reached (%s)" % (conn["id"], type(e).__name__)}],
                                "is_error": True}
                    content = [item.model_dump(exclude_none=True) for item in result.content
                               if getattr(item, "type", None) in ("text", "image")]
                    return {"content": content or [{"type": "text", "text": ""}], "is_error": bool(result.isError)}
                return forward
            made.append(make(remote))
            names.append(remote.name)
    return create_sdk_mcp_server(name, tools=made), names


def call_rest(conn, method, path, query=None, body=None):
    """One call to a REST connection: only its allowed methods, only under its own URL, its headers never logged.
    A 401 or 403 comes back as an error naming the connector and the status; it is not retried."""
    import urllib.error
    import urllib.parse
    import urllib.request
    method = (method or "GET").upper()
    allowed = [m.upper() for m in conn.get("allow") or ["GET"]]
    if method not in allowed and "*" not in allowed:
        return False, "%s may be called with %s only" % (conn["id"], ", ".join(allowed))
    bare = urllib.parse.unquote(path.split("?")[0])
    if (not path.startswith("/") or path.startswith("//") or "://" in path or "\\" in path or "%2f" in path.lower()
            or "%5c" in path.lower() or ".." in bare.split("/") or "." in bare.split("/")):
        # checked DECODED too, so %2e%2e cannot climb out of the connector's base path (review of #66)
        return False, "path must be a path under %s, starting with /" % conn["url"]
    url = conn["url"].rstrip("/") + path
    if query:
        url += ("&" if "?" in url else "?") + urllib.parse.urlencode(query)
    # no body on a read, and none when the model passed an empty one: some APIs refuse a GET with a body (review of #66)
    data = None if body in (None, {}, "") or method in ("GET", "HEAD", "DELETE") else \
        (body if isinstance(body, str) else json.dumps(body)).encode("utf-8")
    headers = dict(conn.get("headers") or {})
    if data is not None:
        headers.setdefault("Content-Type", "application/json")
    request = urllib.request.Request(url, data=data, method=method, headers=headers)

    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *args, **kwargs):
            return None  # never follow: the headers must not go to another address

    try:
        with urllib.request.build_opener(NoRedirect).open(request, timeout=30) as response:
            text = response.read(200000).decode("utf-8", "replace")
            return True, "HTTP %d\n%s" % (response.status, text)
    except urllib.error.HTTPError as e:
        detail = e.read(2000).decode("utf-8", "replace") if e.code not in (401, 403) else ""
        return False, "%s answered HTTP %d%s" % (conn["id"], e.code, (": " + detail) if detail else "")
    except Exception as e:  # noqa: BLE001 - a tool error, never a crash of the turn
        return False, "%s could not be reached (%s)" % (conn["id"], type(e).__name__)


def rest_tools(connections):
    """One call_<connector> tool per REST connection of the turn's user, as an in-process MCP server."""
    from claude_agent_sdk import create_sdk_mcp_server, tool
    made = []
    for conn in connections:
        def make(conn):
            @tool("call_" + conn["id"].replace("-", "_"),
                  "Call the %s API as the user this turn acts for. method: one of %s. path: under %s, e.g. /items. "
                  "query: optional parameters; body: optional JSON." % (conn["id"], ", ".join(conn.get("allow") or ["GET"]), conn["url"]),
                  {"type": "object",
                   "properties": {"method": {"type": "string"}, "path": {"type": "string"},
                                  "query": {"type": "object"}, "body": {"type": "object"}},
                   "required": ["method", "path"]})
            async def call(args):
                ok, text = await asyncio.get_running_loop().run_in_executor(
                    None, call_rest, conn, args.get("method"), args.get("path", "/"), args.get("query"), args.get("body"))
                return {"content": [{"type": "text", "text": text}], "is_error": not ok}
            return call
        made.append(make(conn))
    return create_sdk_mcp_server("rest", tools=made)


def engine_tools(session_id, turn_id):
    """The turn's engine tools, as an in-process MCP server for the Agent SDK."""
    from claude_agent_sdk import create_sdk_mcp_server, tool

    @tool("list_engines", "List the app's services (engines) you may call, each with its purpose and the messages you may "
                          "send it: ask_engine for a message that has a reply, send_engine for one that does not.", {})
    async def list_engines(args):
        return {"content": [{"type": "text", "text": json.dumps(await ENGINES.list(session_id))}]}

    @tool("describe_engine", "Describe one engine from list_engines: what each message you may send it means, its "
                             "fields and their documentation, and its reply.", {"engine": str})
    async def describe_engine(args):
        return {"content": [{"type": "text", "text": await ENGINES.describe(session_id, args["engine"])}]}

    @tool("ask_engine", "Send an engine a message that has a reply, and wait for the reply. message is its name; json is "
                        "its fields as a JSON object (userId is filled in for you).", {"engine": str, "message": str, "json": str})
    async def ask_engine(args):
        ok, text = await ENGINES.ask(session_id, turn_id, args["engine"], args["message"], as_json(args.get("json")))
        return {"content": [{"type": "text", "text": text}], "is_error": not ok}

    @tool("send_engine", "Send an engine a message that has no reply (one way). message is its name; json is its fields "
                         "as a JSON object (userId is filled in for you).", {"engine": str, "message": str, "json": str})
    async def send_engine(args):
        ok, text = await ENGINES.send(session_id, turn_id, args["engine"], args["message"], as_json(args.get("json")))
        return {"content": [{"type": "text", "text": text}], "is_error": not ok}

    return create_sdk_mcp_server("engines", tools=[list_engines, describe_engine, ask_engine, send_engine])


def peer_tools(session_id, turn_id):
    """The turn's peer tools, as an in-process MCP server for the Agent SDK."""
    from claude_agent_sdk import create_sdk_mcp_server, tool

    @tool("list_peers", "List the other agents in this app that you can ask for help, with what each is for.", {})
    async def list_peers(args):
        return {"content": [{"type": "text", "text": json.dumps(await PEERS.list(session_id))}]}

    @tool("ask_peer", "Ask another agent in this app (by its name from list_peers) to do something for you, and wait "
                      "for its reply. Asks to the same peer run one at a time; a reply with status busy means the peer is still "
                      "finishing earlier work, so try again shortly.", {"peer": str, "request": str})
    async def ask_peer(args):
        try:
            ok, text = await PEERS.ask(session_id, turn_id, args["peer"], args["request"])
        except ValueError as refused:
            ok, text = False, str(refused)
        return {"content": [{"type": "text", "text": text}], "is_error": not ok}

    return create_sdk_mcp_server("peers", tools=[list_peers, ask_peer])


async def stub_turn(req):
    """Canned events, through the same session store and acknowledgements as a real turn, so tests prove their path."""
    sid, tid = req["sessionId"], req["turnId"]
    key = {"project_key": "stub", "session_id": sid}
    history = []
    if req.get("resume"):
        history = await STORE.load(key)
        if history is None:  # as the SDK does: a session that cannot be loaded cannot be resumed
            raise RuntimeError("no stored transcript for session %s to resume" % sid)
    prompt = req["prompt"]
    users = [entry for entry in history if entry.get("type") == "user"]
    # A re-driven turn whose prompt the transcript already holds continues it; otherwise the prompt is recorded now.
    continuing = req.get("redrive") and users and users[-1].get("prompt") == prompt
    count = len(users) if continuing else len(users) + 1
    if not continuing:
        await STORE.append(key, [{"type": "user", "uuid": str(uuid.uuid4()), "prompt": prompt}])
    if prompt.startswith("whoami:"):
        # What this process was started with, so a test can see the service's configuration reach the agent.
        # and the first line of the system prompt it loaded, so a test can tell two agents' prompts apart (RUMI-671)
        first = ((_system_prompt() or "").strip().splitlines() or [""])[0]
        reply = "whoami: " + json.dumps({name: os.environ.get(name) for name in
                                         ("RUMI_AGENT_MODEL", "RUMI_AGENT_MAX_TURNS", "RUMI_AGENT_ALLOWED_TOOLS")},
                                        sort_keys=True) + " prompt: " + first
    elif prompt.startswith("peers:"):
        reply = "peers: " + json.dumps(await PEERS.list(sid))
    elif prompt.startswith("engine:"):
        # engine:<engine>:<message>:<json> - the stub's stand-in for the model calling ask_engine (RUMI-642).
        _, engine, message, payload = prompt.split(":", 3)
        await emit(sid, tid, 1, "tool_use", json.dumps({"name": "ask_engine", "input": {"engine": engine, "message": message}}))
        ok, text = await ENGINES.ask(sid, tid, engine, message, payload)
        reply = "engine %s (%s): %s" % (engine, "ok" if ok else "failed", text)
    elif prompt.startswith("connections:"):
        # RUMI-644: what the turn was given, by name only (never a header's value)
        reply = "connections: " + json.dumps([{"id": c["id"], "kind": c.get("kind"), "url": c.get("url"),
                                               "headers": sorted((c.get("headers") or {}).keys()),
                                               "allow": c.get("allow")} for c in req.get("connections") or []])
    elif prompt.startswith("engines:"):
        reply = "engines: " + json.dumps(await ENGINES.list(sid))
    elif prompt.startswith("ask:"):
        # ask:<peer>:<request> - the stub's stand-in for the model calling ask_peer.
        _, peer, request = prompt.split(":", 2)
        await emit(sid, tid, 1, "tool_use", json.dumps({"name": "ask_peer", "input": {"peer": peer, "request": request}}))
        ok, text = await PEERS.ask(sid, tid, peer, request)
        reply = "asked %s (%s): %s" % (peer, "ok" if ok else "failed", text)
    else:
        reply = await stub_work(sid, tid, prompt, count, continuing)
    await STORE.append(key, [{"type": "assistant", "uuid": str(uuid.uuid4()), "text": reply}])
    await emit(sid, tid, 2, "result", reply)


async def stub_work(sid, tid, prompt, count, continuing):
    """What the stub does for an ordinary prompt; its prefix picks a behaviour a test needs."""
    if prompt.startswith("noise:"):
        print("not an event: a library writing to stdout", flush=True)  # the connector must skip this line
    await emit(sid, tid, 1, "text", "Thinking about: " + prompt)
    if prompt.startswith("die-once:"):
        # The process dies mid-turn the first time only (a marker in its working directory), so a test sees the
        # connector replace it and the new process continue the turn.
        marker = os.path.join(os.getcwd(), "died-%s-%s" % (sid, tid))
        if not os.path.exists(marker):
            open(marker, "w").close()
            print("agent process: die-once: exiting with 3 on purpose", file=sys.stderr, flush=True)
            os._exit(3)
    if prompt.startswith("die-always:"):
        # Every process that runs this turn dies: the connector gives up on the process, and says so. The stderr line is
        # what the connector's log shows of the process's last words (RUMI-613).
        print("agent process: die-always: exiting with 3 on purpose", file=sys.stderr, flush=True)
        os._exit(3)
    if prompt.startswith("slow:"):
        await asyncio.sleep(30)  # lets a test stop a turn in flight
    if prompt.startswith("pause:"):
        await asyncio.sleep(4)  # in flight long enough for a test to fail over, short enough to finish after
    if prompt.startswith("big:"):
        reply = "x" * 40000  # larger than one Rumi string: the connector must split it, reply and transcript entry
    else:
        reply = "stub reply to '%s' (turn %d of this session%s)" % (prompt, count, ", continued" if continuing else "")
    return reply


def _system_prompt():
    here = os.path.dirname(os.path.abspath(__file__))
    path = os.path.join(here, "system_prompt.md")
    return open(path, encoding="utf-8").read() if os.path.exists(path) else None


async def real_turn(req):
    from claude_agent_sdk import (AssistantMessage, ClaudeAgentOptions, MirrorErrorMessage, ResultMessage,
                                  TextBlock, ThinkingBlock, ToolResultBlock, ToolUseBlock, UserMessage, query)
    sid, tid = req["sessionId"], req["turnId"]
    tools = [t.strip() for t in os.environ.get("RUMI_AGENT_ALLOWED_TOOLS", "").split(",") if t.strip()]
    tools += ["mcp__peers__list_peers", "mcp__peers__ask_peer"]  # every agent may ask its peers (RUMI-560)
    # and call the engines its configuration allows (RUMI-642): the service refuses any other
    tools += ["mcp__engines__list_engines", "mcp__engines__describe_engine", "mcp__engines__ask_engine",
              "mcp__engines__send_engine"]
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
        mcp_servers={"peers": peer_tools(sid, tid), "engines": engine_tools(sid, tid)},
    )
    # RUMI-644: the turn user's connections, as the service's connector wrote them (never logged, never stored)
    connections = req.get("connections") or []
    for conn in connections:
        name = "conn_" + conn["id"].replace("-", "_")
        if conn.get("kind") == "mcp":
            # an in-process proxy, never an http server handed to the CLI: the CLI takes those on its command line, where
            # the user's headers would be visible to every process on the box (review of #66)
            proxied = await mcp_proxy(conn, name)
            if proxied is not None:
                server, names = proxied
                options["mcp_servers"][name] = server
                tools += ["mcp__%s__%s" % (name, n) for n in names]
    rest = [conn for conn in connections if conn.get("kind") == "rest"]
    if rest:
        options["mcp_servers"]["rest"] = rest_tools(rest)
        tools += ["mcp__rest__call_" + conn["id"].replace("-", "_") for conn in rest]
    prompt = req["prompt"]
    if req.get("resume"):
        options["resume"] = sid
        if req.get("redrive"):
            prompt = CONTINUE + prompt
    else:
        options["session_id"] = sid
    seq = 0
    async for msg in query(prompt=prompt, options=ClaudeAgentOptions(**options)):
        if isinstance(msg, AssistantMessage):
            for block in msg.content:
                seq += 1
                if isinstance(block, TextBlock):
                    await emit(sid, tid, seq, "text", block.text)
                elif isinstance(block, ThinkingBlock):
                    await emit(sid, tid, seq, "thinking", block.thinking)
                elif isinstance(block, ToolUseBlock):
                    await emit(sid, tid, seq, "tool_use", json.dumps({"name": block.name, "input": block.input}))
        elif isinstance(msg, UserMessage) and isinstance(msg.content, list):
            for block in msg.content:
                if isinstance(block, ToolResultBlock):
                    seq += 1
                    await emit(sid, tid, seq, "tool_result", json.dumps({"id": block.tool_use_id, "content": str(block.content)[:4000]}))
        elif isinstance(msg, MirrorErrorMessage):
            # The SDK gave up on storing a batch: a failover now would resume this session without it.
            seq += 1
            await emit(sid, tid, seq, "mirror_error", msg.error or "a transcript batch could not be stored")
        elif isinstance(msg, ResultMessage):
            seq += 1
            await emit(sid, tid, seq, "error" if msg.is_error else "result", msg.result or "")


async def main():
    run_turn = stub_turn if STUB else real_turn
    loop = asyncio.get_running_loop()
    running = {}   # (sessionId, turnId) -> asyncio.Task; a turn id is unique only within its session
    waiting = []   # turns sent before "ready"
    ready = False

    async def run(req):
        sid, tid = req.get("sessionId", ""), req.get("turnId", "")
        try:
            # First, so the service's request transaction completes after one store commit, not after the model.
            await emit(sid, tid, 0, "started", "redrive" if req.get("redrive") else "")
            await run_turn(req)
        except asyncio.CancelledError:
            await emit(sid, tid, 0, "stopped", "the turn was stopped")
        except Exception as e:  # every failure ends the turn with an error event; never die silently
            await emit(sid, tid, 0, "error", "%s: %s" % (type(e).__name__, e))
        finally:
            running.pop((sid, tid), None)

    async def stop_waiting(req):
        sid, tid = req.get("sessionId", ""), req.get("turnId", "")
        try:
            await emit(sid, tid, 0, "stopped", "the turn was stopped before it started")
        finally:
            running.pop((sid, tid), None)

    def start(req):
        key = (req.get("sessionId"), req.get("turnId"))
        if key not in running:  # a turn re-driven while it is already running here runs once
            running[key] = asyncio.create_task(run(req))

    while True:
        line = await loop.run_in_executor(None, sys.stdin.readline)
        if not line:
            break
        req = json.loads(line)
        op = req.get("op")
        key = (req.get("sessionId"), req.get("turnId"))
        if op == "stored":
            ACKS.stored(req)
        elif op == "peer":
            PEERS.answer(req)
        elif op == "seed":
            STORE.seed(req)
        elif op == "ready":
            ready = True
            for req in waiting:
                start(req)
            waiting = []
        elif op == "turn" and ready:
            start(req)
        elif op == "turn":
            waiting.append(req)
        elif op == "stop" and key in running:
            running[key].cancel()
        elif op == "stop":
            # A turn still waiting for "ready" never started: it ends here, stopped, and never runs.
            stopped = [req for req in waiting if (req.get("sessionId"), req.get("turnId")) == key]
            waiting = [req for req in waiting if req not in stopped]
            for req in stopped:
                running[key] = asyncio.create_task(stop_waiting(req))
    ACKS.fail_all()
    for task in list(running.values()):
        task.cancel()
    print("agent process: stdin closed, exiting", file=sys.stderr)


if __name__ == "__main__":
    asyncio.run(main())
