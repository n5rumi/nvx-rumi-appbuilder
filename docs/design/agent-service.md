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

The working field set (RUMI-556 finalises it):

| Message | Fields |
|---|---|
| `AgentRequest` | `agentName`, `sessionId`, `turnId`, `requester`, `prompt` |
| `AgentNotification` | `agentName`, `sessionId`, `turnId`, `seq`, `kind`, `payload` |
| `AgentReply` | `agentName`, `sessionId`, `turnId`, `status`, `text` |
| `AgentStop` | `agentName`, `sessionId`, `turnId` |
| `AgentBroadcast` | `agentName`, `purpose` (no target) |

`AgentTurn`, `AgentProcessEvent` and `AgentStored` are **internal** to one service and travel only on
its private connector bus.

## The acknowledgement chain: no turn lost on failover

Two engine facts:

- A transaction does not complete until its outbound messages are acknowledged.
- An inbound message from the connector starts a new transaction. That transaction cannot complete
  before the earlier ones (the engine never completes transactions out of order), but it does send
  its outbound messages.

So, to store something from the agent reliably:

1. The connector **holds the outbound ack** of the transaction that sent the `AgentTurn` (T0).
2. Each agent event arrives as an inbound message. Its transaction stores it in replicated state, and
   sends an `AgentStored` outbound message whose only job is to tell the connector "stored".
3. On receiving `AgentStored`, the connector acknowledges the agent process. When the turn's final
   result is stored, it releases T0's held ack, then the storage transaction's own.

**Verified in the spike** (`AckChainSpikeTest`, `ClusterAckChainSpikeTest`):

- **No deadlock.** Every storage transaction's `AgentStored` reached the connector while T0's ack was
  held, and the turn completed.
- **Holding the ack really holds T0.** The request's own acknowledger, which the engine fires when T0
  completes, fired 0.4 ms *after* the connector released the held ack. Without the chain, T0 completed
  68 ms *before* the agent's first event was even stored: a failover there would lose the turn.
- **"Stored" means replicated.** With a primary and a backup, at the instant each `AgentStored`
  reached the connector, the backup's replicated count was exactly baseline + k. It was never one
  behind, so the message never left before replication.

⚠️ **The agent must wait for each stored ack before producing its next event.** Without that pacing
the chain proves nothing: the spike's first cluster test let the stub emit every event at once, and
it passed vacuously.

Still to build and test (RUMI-558, RUMI-559): replaying stored conversations through FirstMessage on
failover, and re-running the interrupted turn. That is where "a failover at each step loses and
duplicates nothing" gets proven.

## Conversation state

- The SDK's `session_store` option (`append(key, entries)`, `load(key)`) is the hook in the process.
  Its adapter forwards `append` over the connector into replicated state. On failover, the
  FirstMessage handler pushes the stored entries into the fresh process's store before the session is
  resumed.
- **Transcripts are bulky:** two one-line turns produced 45 entries, including request records. Store
  them as ordered entries in a collection, never as one string, because Rumi state strings have size
  limits.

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
