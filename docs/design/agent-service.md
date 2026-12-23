# The agent service type

**Status:** design, backed by a spike (RUMI-555). Epic RUMI-554.
**Spike code:** branch `feature/RUMI-555-agent-spike`, directory `spikes/rumi-555`. It is not merged:
the template work (RUMI-557) is what lands.

## What it is

An **agent service** is a Rumi microservice with an AI model embedded in it, built on the Claude
Agent SDK. It is driven by the **same message passing** that drives a service with hand-written
business logic. Other services send it messages and receive messages back, so they cannot tell
whether a model or hand-written code is doing the work.

The first turn model is the one Sutra, Yukti and the Rumi Support agent already use over SSE:

- **Request:** a session-identified request starts a turn.
- **Notifications:** the turn streams notifications (text, thinking, tool use, tool results).
- **Reply:** one final reply ends the turn.

Here the notifications and the final reply are **published on the messaging bus**.

**It does not bend App Builder's process rule.** `CLAUDE.md` keeps owning a long-lived process out
of App Builder's scope. App Builder only *generates* the agent service; the agent process belongs to
the running app, through its connector, exactly as any other connector's external system does.

## Decisions

These were made on 2026-12-15 and are not open questions.

| # | Decision |
|---|---|
| 1 | **Messages are not typed per agent.** Generic `AgentRequest`, `AgentNotification`, `AgentReply` and `AgentStop` carry the target agent's **unique name** (the service name). Bus subscriptions are **keyed by that name**, so an agent receives only messages addressed to it, and several agents can share one app. |
| 2 | **`AgentBroadcast`** is the only agent message with no target name, so every agent receives it. Each agent publishes it periodically with its name and **purpose**. Agents keep a table of their peers and their roles from it, which lets them collaborate freely (RUMI-560). |
| 3 | **A custom connector owns the agent process.** The Agent SDK is Python/TypeScript only, so the agent runs in a Python process. The service's custom connector owns that process's whole lifecycle and all its I/O (below). The service's handlers never touch the process. |
| 4 | **Only the primary opens the connector**, so only the primary runs an agent process. |
| 5 | **Full conversational state lives in the microservice store.** On failover, the new primary pushes it to a fresh agent process through the **FirstMessage** feature (`AepMessagingPrestartEvent.setFirstMessage`). |
| 6 | **No turn is lost on failover**, by the acknowledgement chain below. |
| 7 | **Agent services run on an agent worker image** (an AMI, and a local docker image): the standard worker plus Python and the pinned SDK. Management picks it per host (RUMI-563). |

## Architecture

```
            Rumi bus (keyed by agent name)                       private connector:// bus
 requester ──AgentRequest──▶ ┌──────────────────────────────┐  AgentTurn ▶ ┌─────────────────┐ stdin  ┌──────────────┐
           ◀─AgentNotif.───  │  agent service (handlers,    │              │ custom connector│──────▶ │ Python agent │
           ◀─AgentReply────  │  replicated state)           │ ◀ AgentProc- │ owns the process│ ◀──────│ (Agent SDK)  │
 all agents ◀AgentBroadcast▶ │                              │   essEvent   └─────────────────┘ stdout └──────────────┘
                             └──────────────────────────────┘
```

**Handlers never wait on the model.** A request becomes an `AgentTurn` sent through the connector
bus (`sendMessageThroughBus`). Each event the agent produces comes back as an inbound message,
whose handler updates state and publishes an `AgentNotification`, or the final `AgentReply`.
Ordering, state and publishing all stay inside Rumi's normal transactional model.

### The connector owns the process

| Connector call | What it does |
|---|---|
| `open(Properties)` | Starts the Python process. |
| `run(BindingCallback)` | Reads the process's stdout. Each JSON line becomes an inbound message, passed in with `processInbound`. |
| `processOutbound(...)` | Writes `AgentTurn` (and acknowledgements) to the process's stdin. |
| `close()` | Closes stdin, so the process exits; force-kills it after a grace period. The spike proves no orphan process is left (a test shown to fail when `close()` does nothing). |

The process speaks **JSON lines**: one object per line on stdin and stdout, and anything meant for
humans on stderr. A `--stub` mode produces canned events with no model, no network and no key. The
tests and the release gate (RUMI-562) use it.

⚠️ **The connector's settings go on its `connector://` descriptor**, for example
`connector://.&classname=...&agent_bridge=${AGENT_BRIDGE}&agent_stub=${AGENT_STUB::false}`, with the
values filled from the DDL env. `open(Properties)` receives the descriptor's parameters.
`Config.getValue` does not see an XVM's env, so a setting read that way silently comes back empty.

A safety net, not a design point: if the service JVM dies, the agent process sees its stdin close and
exits. If the JVM **hangs**, it does not, which is why `close()` must stop it.

### Sessions

**The Rumi `sessionId` is the SDK session id.** The SDK accepts our id (`session_id` on the first
turn, `resume` after that), so no mapping table is needed. It must be a UUID. The spike confirmed
resume from the SDK's own session file: one file, both prompts, under the Rumi session id.

### Messages

`requestId` **cannot** be a field name. Its generated getter collides with a final method on
Rumi's message base class, and App Builder's validator refuses it. The agent messages use
**`turnId`**.

The shared messages, in the app's ROE model (`ServiceBuilder.SHARED_AGENT_MESSAGES` is the source of truth):

| Message | Fields | Bus channel, key |
|---|---|---|
| `AgentRequest` | `agentName`, `sessionId`, `turnId`, `requester`, `prompt` | `agents`, keyed by `agentName` |
| `AgentNotification` | `agentName`, `requester`, `sessionId`, `turnId`, `seq` (Integer), `kind`, `payload` | `agent-replies`, keyed by `requester` |
| `AgentReply` | `agentName`, `requester`, `sessionId`, `turnId`, `status`, `text` | `agent-replies`, keyed by `requester` |
| `AgentStop` | `agentName`, `requester`, `sessionId`, `turnId` | `agents`, keyed by `agentName` |
| `AgentBroadcast` | `senderName`, `purpose` (no target) | `agent-broadcast` |

What a caller must handle:
- **Long payloads are split, every kind of event, not only the reply.** The earlier pieces arrive as
  `AgentNotification`s of kind `part`, then the event itself (a notification of its own kind, or the `AgentReply`)
  with only the last piece. A run of `part`s belongs to the next non-`part` event: join that run in `seq` order,
  then that event's payload or text. Joining every `part` of a turn glues tool output onto the answer.
- **A request with no `requester` gets no reply** (its `invalid` reply is keyed by the empty requester).
- **`AgentStop` acts only on the turn running now**; any other stop is ignored with no reply.
- **`error` can also mean the agent process is down** and no turn started (the service's log says why).
- **"Every turn ends with exactly one `AgentReply`" holds for a request an agent accepts.** A request to a name no
  agent holds, or one sent before the caller joined `<app>-agents`, reaches no agent and gets no reply. Always wait
  for the reply with a timeout.

All travel on the app's `<app>-agents` bus.

**Every service calls agents with no wiring of its own (RUMI-591, Girish 2026-12-18).** There is no operation for it.
In an app that has an agent, every service joins the bus with `agent-replies` filtered `requester=<its name>`, and
sends on `agents` without joining it. It joins as a side effect of `add_service`: adding the first agent joins the
services already there, and a service added later joins when it is created. Removing the last agent takes the joins
out of the configuration; the calling code stays (the shared `Agent*` messages are never removed, so it compiles).
Each caller gets a generated `<service>.agents.AgentCalls` and handlers in its `Main`
(`onAgentNotification`, `onAgentReply`, `onAgentCallTimeout`, and for a webservice `onAgentRequest`):
- `send(...)` from a handler, on the engine thread, so the request goes out with the transaction.
- `ask(...)` from a webservice's REST thread: it injects the request into the engine (the `onAgentRequest`
  handler sends it) and waits on an in-memory waiter that `onAgentReply` completes. Never send from the REST thread.
- Each run of `part`s is joined into the event that follows. A partial answer is kept in memory on the primary:
  after a failover the event reports `isComplete() == false` rather than pretending to be whole.
- A timeout is a scheduled `AgentCallTimeout` (a shared ROE message) to the service itself; a reply after it is
  dropped.
- **The joins are reported (RUMI-594).** Adding the app's first agent edits services the caller did not name, so
  `add_service`'s result carries `otherServicesChanged` (SDK `ServiceBuilder.getOtherServicesChanged()`): each other
  service's `Main.java`, its new `agents/AgentCalls.java`, and `config.xml`. Absent when nothing else changed.

`AgentTurn`, `AgentProcessEvent` and `AgentStored` are **internal** to one service and travel only on
its private connector bus.

## The acknowledgement chain: no turn lost on failover

Two engine facts:

- A transaction does not complete until its outbound messages are acknowledged.
- An inbound message from the connector starts a new transaction. That transaction cannot complete
  before the earlier ones (the engine never completes transactions out of order), but it does send
  its outbound messages.

So, to store something from the agent reliably:

1. The connector **holds the outbound ack** of the earlier transaction (T0: the one that sent the
   `AgentTurn`).
2. The agent's event arrives as an inbound message. Its transaction stores it in replicated state, and
   sends an `AgentStored` outbound message whose only job is to tell the connector "stored".
3. On receiving `AgentStored`, the connector acks T0, then the storage transaction, and tells the agent
   process the event is stored. Only then does the agent produce its next event.

⚠️ **Hold for one store commit, never for a turn.** Because the engine completes transactions in order,
a held ack stalls every later transaction in the service: other sessions' requests, broadcasts, and
storage alike. Held across a whole turn, that is minutes of a frozen service. Held until the next
`AgentStored`, it is one store commit. (The spike first held T0 until the turn's final result and was
corrected; review of PR #40.) Losslessness comes from pacing, not from a long hold: each event is in
replicated state before the agent moves on, and the turn's in-flight record lives in state, so a new
primary knows to resume it.

**Verified in the spike** (`AckChainSpikeTest`, `ClusterAckChainSpikeTest`):

- **No deadlock.** The first storage transaction's `AgentStored` reached the connector while T0's ack
  was held, and the turn completed.
- **Holding the ack really holds T0.** The request's own acknowledger, which the engine fires when T0
  completes, fired 0.3 ms *after* the connector released the held ack, 1.7 ms into the turn. Without
  the chain, T0 completed 68 ms *before* the agent's first event was even stored.
- **"Stored" means replicated.** With a primary and a backup, at the instant each `AgentStored`
  reached the connector, the backup's replicated count was exactly baseline + k. The engine never
  completes transactions out of order, so this is guaranteed, not just observed.

⚠️ **The agent must wait for each stored ack before producing its next event.** Without that pacing
the chain proves nothing: the spike's first cluster test let the stub emit every event at once, and
it passed vacuously.

⚠️ **Every write from the agent goes through the chain, transcript entries included.** The SDK
session store's `append` is forwarded the same way and returns only once its entries are stored
(with `session_store_flush="eager"`, one append per entry). A failover can otherwise leave the
transcript behind the events, and the resumed session would miss context.

**Built (RUMI-558, RUMI-559).** Every line the process writes carries an `ackId`; it waits for `stored`
before writing again. A turn opens with a `started` event, so the request's transaction completes after
one store commit rather than after the model's first token. When a new agent process starts (a new
primary's FirstMessage, or the connector replacing a process that died), the service sends it, in one
transaction: every stored transcript, every turn left in flight (re-driven from the prompt kept in
state), then `ready`. The process starts no turn before `ready`. A re-sent `AgentTurn` (possible
duplicate) is dropped, because the re-drive comes from state.

Nothing meant for an old process reaches a new one. Ack ids start at a random point in each process, and a
re-sent `AgentStored` is dropped. The connector tracks the process's children while it runs, so a dead
process's Claude CLI is killed with it rather than left working beside the replacement. A stop is recorded in
state, so a turn stopped just as its process died ends as stopped instead of being re-driven. A wait for
`stored` times out after 120 s and ends the turn with an error. When the connector gives up on the process
(more than 3 deaths in 60 s, a process that cannot be started, a read that throws), it first sends
`AgentProcessRestarted` with `failed`: the service ends every turn in flight with an error reply and refuses
requests until a new agent process starts, then the binding fails.

⚠️ **The forced-failover proof waits for RUMI-584.** A new primary that re-sends an in-doubt outbound
message stops itself (the retained copy's metadata is read-only). It is a Rumi platform defect, fixed in a
Rumi patch; until then the gate's failover test passes only when nothing is in doubt at takeover. The
process-death path (connector restart, re-drive) is proven now.

## Turn rules and failure handling

These are requirements for the template (RUMI-557) and RUMI-559, each with a test:

- **One turn per session at a time.** A request for a session that has a turn in flight is refused
  with an `AgentReply` (`status` busy), decided from replicated state. Two turns resuming one SDK
  session at once would interleave its transcript. A cap also limits concurrent sessions per service.
- **Every way a turn can end releases what it holds.** The final result, an error, `AgentStop`, the
  process exiting or crashing, and `close()` each release (or fail) any held ack and end the turn with
  an `AgentReply`. A held ack that is never released stops every later transaction in the engine.
  Test: a process that dies mid-turn.
- **`sessionId` must be a UUID** (the SDK requires one, and it *is* the SDK session id). The request
  handler checks it and refuses anything else with an error `AgentReply`, before the turn reaches the
  process.
- **Large payloads are split.** A tool result can be far larger than a Rumi string should carry. Big
  notification payloads, reply text and transcript entries are chunked into ordered parts, or
  truncated with a marker for notifications. Test: a 200 KB tool result.
- **The connector drains the process's stderr**, on its own thread into the service log, or inherits
  it (the spike does). Left unread, the pipe fills, the process blocks on its next write and stops
  producing events, and the turn hangs. *Built (RUMI-613):* it is appended to
  `logs/agent-process.log` in the agent's workspace, and its tail is logged when a process dies or the
  connector gives up. Inherited, it interleaved with the container's console and was lost in a
  daemonized run.
- **The SDK version is checked on every member, not only in `open()`.** Only the primary opens the
  connector, so a backup with the wrong SDK would surface only when it fails over. The service checks
  the version at startup on every member, and Management checks it at deploy time.

## Conversation state (RUMI-558, built)

- The SDK's `session_store` option (`append(key, entries)`, `load(key)`) is the hook in the process.
  Its adapter forwards `append` over the connector into replicated state. On failover, the
  FirstMessage handler pushes the stored entries into the fresh process's store before the session is
  resumed.
- **Transcripts are bulky:** two one-line turns produced 45 entries, including request records. Store
  them as ordered entries in a collection, never as one string, because Rumi state strings have size
  limits. Built as `AgentSession.transcript`, a `LongMap` of `TranscriptPart`s keyed 0..n-1; an entry
  larger than one string spans parts (`more`). An entry left incomplete by a failover is dropped before
  the push: its `append` never returned.
- **With a session store set, the SDK always resumes from the store**, never a local file (SDK 0.2.195), so
  the replicated copy is the truth. Proven with a real turn: a fresh process with an empty config directory,
  given only the pushed transcript, recalled what the first turn told it. The store ignores `project_key`,
  which derives from the working directory and differs between members.

## Peers (RUMI-560, built)

Each turn has two in-process SDK tools, `list_peers` and `ask_peer`. An ask is an ordinary `AgentRequest`
with this agent as requester, run by the peer in one peer session per conversation and peer, so the peer
keeps its context across asks. The peer's notifications and reply come back to the tool call. Asks to one peer from one
conversation run one at a time, since its peer session takes one turn at a time. An unknown or silent peer
(not heard from in three of its own broadcast intervals, which each agent sets for itself) is refused at once,
and so is an ask from a turn that has already ended. The peer table sent to `list_peers` is capped to fit one
Rumi string; a peer that has not replied
within `askTimeoutMillis` (default 10 minutes) is sent `AgentStop` and the ask fails. When the asking turn
ends, or a new process takes over, its open asks are stopped.

## Engines (RUMI-642, proposed)

An *engine* is any service in the app with no agent in it. Each turn gets three tools: `list_engines`, `describe_engine`
and `ask_engine`/`send_engine`. They follow the agent design's rules and the Paywhere processor's request-reply pattern.

**Decided (Girish, 2026-12-22):**
- An ask has the same timeout and stop rules as `ask_peer`.
- An agent may reach only the engines and messages its configuration allows.
- An open ask resumes on a new primary.
- A stopped turn, or a dead process, drops its pending ask, and a late reply is dropped.
- A re-driven turn reuses the replies already recorded, and `send_engine` is deduplicated the same way.
- Service-to-service traffic never blocks.

**Proposed:**

*What the agent sees.*
- `list_engines` returns each allowed engine's name, purpose, and the messages it may be sent, each with its reply if
  it has one.
- `describe_engine(name)` returns that engine's api.xml and the ROE definitions, documentation included, of those
  messages. Together they are the agent's dictionary.
- Both read a catalogue, `agent/engines.json`, which App Builder writes into the agent's resources from the models
  whenever the agent's configuration is updated. A change to an allowed engine's messages means updating the agent's
  configuration again: `compile_app` refuses an agent whose catalogue names a message that no longer exists.
- An engine's *purpose* is a new per-service attribute, set by `add_service` and updatable. It is recorded in `.rumi`.

*Configuration.* `allowedEngines` is a list of `{engine, messages[]}` entries, set through `update_agent_config`.
Configuring it also lists those messages' channels in the agent's `<messaging>` (send only) and joins the reply
channel. Rumi rule: a service sends only on channels it lists, and receives only on channels it joins.

*Request-reply is Rumi's own* (Girish, 2026-12-22).
- Every request-reply pair is declared as an `<operation>` in the engine's api.xml, and the engine answers with
  `_messageSender.sendReply(request, response)`.
- The agent stamps the message metadata, `requestId` (its own number, allocated and recorded per ask) and
  `requestorId` (its client id), with SMA metadata version 3. It sends through a request-reply bus for that engine:
  `requests` keyed by the engine's name, and `responses` joined and filtered to its own client id. This is what
  `com.neeve.client.AbstractClient` and `AepEngine.configureClientBusDescriptor` do for an external client.
- Allowing an engine writes that bus into the agent's config, as the webservice service client does today.
- No correlation field is added to the app's messages.
- `userId` (long) is a normal message field, by Sutra's convention. The runtime fills it from the turn when the
  message has one.
- Idempotency: a re-driven turn reuses its recorded `requestId` for the same ask, and an engine that changes state
  ignores a (`requestorId`, `requestId`) pair it has already handled.

*What the agent knows about engines:* open (Girish). Either Sutra supplies a manifest per service, or App Builder
offers a purpose on every service, of any type, and builds the rest from the api.xml operations, the handlers'
one-way messages and the ROE documentation.

*Correlation, in the agent service's state.*
- An `EngineAsk` (`requestId`, turn, engine, message, reply type, deadline, recorded reply) is kept with the turn.
- A reply finds its ask by `requestId`, is recorded, and is passed down the connector to the waiting tool call.
- A matching ask in a re-driven turn gets the recorded reply without sending.
- A stopped or ended turn removes its asks, and a reply for an unknown `requestId` is dropped.
- **A timed-out ask logs a WARNING that names the bus, the `requests` key it used and the engine name expected.** A
  request keyed wrongly (the bare service name, say) is answered by no one and logged nowhere else. RUMI-458's
  unanswered-request warning exists only in Rumi's client library.

*Proven on 4.0.669 (2026-12-23, details on RUMI-642):* send with `sendMessage("requests", request)`, never
`sendMessageThroughBus`; the requester's bus descriptor carries `sma_metadata_version=3` (without it the target engine
stops); keys are literal; request ids are unique across restarts. A requester's failover delivers the replies to
the new primary only on a retaining binding, and that primary then stops on RUMI-584.

## Configuration (RUMI-561)

`AgentEditor` in the SDK, and `GET/PUT /v1/services/{name}/agent` in REST, read and update an agent's model,
max turns, allowed tools, purpose and system prompt. Model, turns and tools are settings on the connector's
descriptor; the editor reads each one's env key from the descriptor and writes the global env entry. Invalid
values are refused, and everything that can fail is read, before anything is written. Removing the agent
removes those env entries too, so a later agent of the same name starts from its template's defaults. The Dev MCP serves both as `get_agent_config` and
`update_agent_config`, and `add_service` takes `type: agent`.

## The agent's environment

- **Each agent needs its own workspace directory, and controlled settings sources.** In the spike the
  agent ran in the service JVM's working directory and loaded the context it found there; its first
  reply named the repository it was in. A generated agent service sets the SDK's `cwd` to a
  per-agent workspace and controls `setting_sources`, so neither the host's project files nor a
  user's `~/.claude` reach the agent. Tests give the SDK a throwaway `CLAUDE_CONFIG_DIR`.
- **Credentials come from the environment only**, never from configuration or the transaction log.
- **Pin the SDK, and cap its `mcp` dependency below 2.** The wheel bundles the `claude` binary, so a
  host needs Python only, not Node.

## Deployment

- An agent container carries **`rumi.container.runtime=agent`** in its env in `config.xml`. App
  Builder writes it in the agent service's container **template**, so every partition and the
  backup inherit it. If it's absent, the container is standard.
- Management launches agent-flavour hosts by reading which hosts the marked containers map to in the
  DDL, and refuses to deploy a marked container onto a standard host (RUMI-563).
- The connector's `open()` checks that the SDK version on the host matches the pin the service was
  generated with, and fails naming both. **Moving the pin means rebaking the agent image.**

## Stories

| Ticket | Story |
|---|---|
| RUMI-555 | Spike (this document records it) |
| RUMI-556 | Agent messages addressed by name, and `AgentBroadcast` |
| RUMI-557 | Agent service template |
| RUMI-558 | Conversation state in the store, pushed via FirstMessage on failover |
| RUMI-559 | No turn lost on failover (the acknowledgement chain) |
| RUMI-560 | Agents ask each other for help |
| RUMI-561 | `add_service type=agent` in the SDK, REST and Dev MCP |
| RUMI-562 | Release gate with a stub agent, no API key |
| RUMI-563 | Agent worker AMI and docker image (Management) |
