package {{AppPackageName}}.{{ServicePackageName}};

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.IAepApplicationStateFactory;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.aep.event.AepMessagingPrestartEvent;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.server.app.annotations.AppStateFactoryAccessor;
import com.neeve.sma.MessageView;
import com.neeve.trace.Tracer;

import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentAskEngine;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentAskPeer;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentDescribeEngine;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentListEngines;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentSendEngine;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentAskTimeout;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentBroadcastTick;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentListPeers;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentPeerAnswer;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentProcessEvent;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentProcessReady;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentProcessRestarted;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentStored;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentTranscriptAppend;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentTranscriptSeed;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentTurn;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentTurnStop;
import {{AppPackageName}}.{{ServicePackageName}}.state.AgentAsk;
import {{AppPackageName}}.{{ServicePackageName}}.state.AgentPeer;
import {{AppPackageName}}.{{ServicePackageName}}.state.AgentSession;
import {{AppPackageName}}.{{ServicePackageName}}.state.AgentTranscript;
import {{AppPackageName}}.{{ServicePackageName}}.state.EngineAsk;
import {{AppPackageName}}.{{ServicePackageName}}.state.Repository;
import {{AppPackageName}}.{{ServicePackageName}}.state.TranscriptPart;
import {{AppPackageName}}.roe.AgentBroadcast;
import {{AppPackageName}}.roe.AgentNotification;
import {{AppPackageName}}.roe.AgentReply;
import {{AppPackageName}}.roe.AgentRequest;
import {{AppPackageName}}.roe.AgentStop;

/**
 * The {{ServiceDisplayName}} agent: an AI model (Claude Agent SDK) driven by Rumi messages, exactly as a
 * service with hand-written business logic is. Design: docs/design/agent-service.md in App Builder.
 *
 * <ul>
 * <li><b>Called with request-reply (RUMI-642).</b> {@code AgentRequest} arrives as a request of the {@code startTurn}
 *     operation, on the caller's {@code <caller>-to-<agent>} bus (App Builder enables every service for it). Each
 *     notification is an intermediate reply and the {@code AgentReply} the last, sent with {@code sendReply} to the
 *     requestor id and request number recorded with the turn, so they reach the caller's replies bus.</li>
 * <li><b>Handlers never wait on the model.</b> A request becomes an {@code AgentTurn} sent to the custom
 *     connector, which owns the agent process; each event the process produces comes back as an
 *     {@code AgentProcessEvent} and is published as an {@code AgentNotification}, or as the final
 *     {@code AgentReply}.</li>
 * <li><b>Turn rules.</b> One turn per session at a time; at most {@link #MAX_ACTIVE_TURNS} turns at once;
 *     the session id must be a UUID (it IS the Agent SDK's session id); every way a turn ends produces an
 *     {@code AgentReply}: {@code ok}, {@code error}, {@code stopped}, {@code busy} or {@code invalid}.</li>
 * <li><b>Conversations survive a failover</b> (RUMI-558). Every transcript entry the Agent SDK writes is
 *     forwarded by the process's session store into {@code transcript}, replicated like any other state, and the
 *     store's {@code append} returns only once it is stored. The FirstMessage pushes every stored transcript to the
 *     fresh agent process, so a new primary's agent resumes each conversation where it left off.</li>
 * <li><b>No turn is lost</b> (RUMI-559). The agent process waits for each event to be stored (an
 *     {@code AgentStored}) before it writes the next, and the connector holds the acknowledgement of the transaction that
 *     started a turn until the next store commit. A turn in flight is kept in state, prompt included, so when a new agent
 *     process starts (a failover, or the connector restarting one that died) the turn is re-driven rather than lost, and
 *     its notifications' {@code seq} keeps rising.</li>
 * <li><b>Peers help each other</b> (RUMI-560). The agent's {@code list_peers} tool reads {@code peers}, which holds
 *     only the agents heard from recently (within three of their broadcast intervals); its {@code ask_peer} tool sends the peer an
 *     ordinary {@code AgentRequest} on the turn's behalf (this agent as requester), and the peer's notifications and
 *     reply come back to the tool call. Each conversation talks to a peer in one peer session, so the peer keeps the
 *     context of earlier asks. An unknown or silent peer is refused at once; a peer that has not replied within
 *     {@link #ASK_TIMEOUT_MILLIS} is stopped and the ask fails.</li>
 * <li><b>Discovery.</b> Every {@link #BROADCAST_INTERVAL_MILLIS} the agent announces its name and
 *     {@link #AGENT_PURPOSE} on {@code agent-broadcast}, armed from the FirstMessage so a new primary
 *     re-arms it after a failover, and records the peers it hears from in {@code peers}.</li>
 * </ul>
 * Sessions, their transcripts, active turns and peers live in replicated state.
 */
@AppHAPolicy(value = AepEngine.HAPolicy.StateReplication)
public class Main {
    /** This agent's unique name: the service name. Other agents and services address it by this. */
    static final String AGENT_NAME = "{{ServiceTokenName}}";
    /** What this agent is for, told to every other agent in AgentBroadcast. Edit it to describe your agent. */
    static final String AGENT_PURPOSE = "{{ServiceDisplayName}} agent.";
    static final String AGENTS_BUS = "{{AppTokenName}}-agents";
    static final String AGENT_PROCESS_BUS = "{{AppTokenName}}-{{ServiceTokenName}}-agent";
    static final int MAX_ACTIVE_TURNS = Integer.getInteger("{{AppTokenName}}.{{ServicePackageName}}.agent.maxActiveTurns", 4);
    static final int BROADCAST_INTERVAL_MILLIS = Integer.getInteger("{{AppTokenName}}.{{ServicePackageName}}.agent.broadcastMillis", 30_000);
    /** How long a peer may take to reply to an ask before the ask fails and the peer is stopped (RUMI-560). */
    static final long ASK_TIMEOUT_MILLIS = Long.getLong("{{AppTokenName}}.{{ServicePackageName}}.agent.askTimeoutMillis", 600_000L);
    /** A peer that has missed this many of its broadcasts is treated as gone. */
    static final int PEER_MISSED_BROADCASTS = 3;
    /** Most characters of peer table or peer names sent to the agent process: it travels as one Rumi string. */
    static final int MAX_PEER_TABLE_CHARS = 7000;
    /** Most characters of a peer's purpose shown in the peer table. */
    static final int MAX_PEER_PURPOSE_CHARS = 500;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Tracer TRACER = Tracer.get("{{AppTokenName}}.{{ServicePackageName}}");

    private AepEngine _engine;
    private AepMessageSender _messageSender;

    @AppStateFactoryAccessor
    public IAepApplicationStateFactory getStateFactory() {
        return new IAepApplicationStateFactory() {
            @Override
            final public Repository createState(final MessageView view) {
                return Repository.create();
            }
        };
    }

    @AppInjectionPoint
    public void setEngine(AepEngine engine) {
        _engine = engine;
    }

    @AppInjectionPoint
    public void setMessageSender(AepMessageSender messageSender) {
        _messageSender = messageSender;
    }

    /**
     * FirstMessage: runs whenever messaging starts, on a new primary after a failover too. It is the first message
     * this engine processes, so what its handler sends the agent process arrives before any request's turn.
     */
    @EventHandler
    public void onMessagingPrestart(final AepMessagingPrestartEvent event) {
        final AgentBroadcastTick tick = AgentBroadcastTick.create();
        tick.setIntervalMillis(BROADCAST_INTERVAL_MILLIS);
        tick.setStartup(true);
        event.setFirstMessage(tick);
    }

    @EventHandler
    public void onAgentBroadcastTick(final AgentBroadcastTick tick, final Repository repository) {
        if (tick.getStartup()) {
            recoverOnNewProcess(repository);
        }
        final AgentBroadcast broadcast = AgentBroadcast.create();
        broadcast.setSenderName(AGENT_NAME);
        broadcast.setPurpose(AGENT_PURPOSE);
        _messageSender.sendMessage(AGENTS_BUS, "agent-broadcast", broadcast);
        final AgentBroadcastTick next = AgentBroadcastTick.create();
        next.setIntervalMillis(tick.getIntervalMillis());
        _engine.scheduleMessage(next, tick.getIntervalMillis());
    }

    /**
     * A new agent process has started: this member just became primary (a failover, or a restart), or the connector
     * replaced a process that died. The new process knows nothing, so it is sent, in this order and in this one
     * transaction: every stored transcript, every turn the old process left in flight (re-driven: the process continues
     * it), and {@code AgentProcessReady}, before which it starts no turn (RUMI-558, RUMI-559).
     */
    private void recoverOnNewProcess(final Repository repository) {
        repository.setProcessFailed(false);
        // what the old process asked or sent engines: a re-driven turn repeating one of them gets its reply, or re-sends
        // it with the same request number, instead of asking twice (each is matched once)
        for (EngineAsk engineAsk : repository.getEngineAsks().values()) {
            engineAsk.setCarried(true);
        }
        pushTranscripts(repository);
        // The old process's tool calls are gone with it, so their asks have no one to answer: stop them.
        for (String askId : new ArrayList<String>(repository.getAsks().keySet())) {
            endAsk(repository, repository.getAsks().get(askId));
        }
        int active = 0;
        for (AgentSession session : repository.getSessions().values()) {
            if (session.getActiveTurnId() != null && session.getStopRequested()) {
                // Its stop may have been lost with the old process: the requester asked for it to end, so it ends.
                replyToTurn(session, "stopped", "the turn was stopped");
                endTurn(repository, session);
                session.setTurns(session.getTurns() + 1);
            }
            else if (session.getActiveTurnId() != null && session.getActivePrompt() != null) {
                final AgentTurn turn = AgentTurn.create();
                turn.setSessionId(session.getSessionId());
                turn.setTurnId(session.getActiveTurnId());
                turn.setPrompt(session.getActivePrompt());
                // Resume whatever the SDK stored of this session, this turn's own progress included.
                turn.setResume(session.getTranscriptParts() > 0);
                turn.setRedrive(true);
                turn.setUserId(session.getActiveUserId());
                _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, turn);
                active++;
            }
            else if (session.getActiveTurnId() != null) {
                // A turn recorded without its prompt cannot be continued: end it rather than leave the session busy.
                replyToTurn(session, "error",
                      "the agent restarted or failed over during this turn; send the request again");
                endTurn(repository, session);
            }
        }
        repository.setActiveTurns(active);
        final AgentProcessReady ready = AgentProcessReady.create();
        ready.setSessions(repository.getSessions().size());
        _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, ready);
    }

    /**
     * The connector replaced an agent process that died: recover exactly as a new primary does. Or it gave up on the
     * process ({@code failed}): every turn in flight ends with an error, and requests are refused until a new agent
     * process starts, so no requester waits on a process that is not there.
     */
    @EventHandler
    public void onAgentProcessRestarted(final AgentProcessRestarted restarted, final Repository repository) {
        if (restarted.getFailed()) {
            TRACER.log("the agent process failed for good; ending every turn in flight", Tracer.Level.SEVERE);
            for (String askId : new ArrayList<String>(repository.getAsks().keySet())) {
                endAsk(repository, repository.getAsks().get(askId));
            }
            for (AgentSession session : repository.getSessions().values()) {
                if (session.getActiveTurnId() != null) {
                    replyToTurn(session, "error",
                          "the agent process failed during this turn");
                    endTurn(repository, session);
                    session.setTurns(session.getTurns() + 1);
                }
            }
            repository.setActiveTurns(0);
            repository.setProcessFailed(true);
            // RUMI-620: the connector fails its binding (which stops this primary) only once this arrives, and Rumi
            // sends it only after this transaction commits: the ended turns are then replicated and replied to.
            final AgentProcessRestarted handled = AgentProcessRestarted.create();
            handled.setRestarts(restarted.getRestarts());
            handled.setFailed(true);
            _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, handled);
        }
        else {
            TRACER.log("the agent process was restarted (" + restarted.getRestarts() + " restart(s)); continuing its turns", Tracer.Level.WARNING);
            recoverOnNewProcess(repository);
        }
    }

    /**
     * Pushes every stored conversation to the agent process that has just started, in the order it was stored, for
     * its session store to load when a session is resumed (RUMI-558). This runs in the FirstMessage's transaction,
     * so the process has every transcript before it sees any request. An entry left incomplete by a failover in the
     * middle of storing it is dropped first: its append never returned, so the old process never relied on it.
     */
    private void pushTranscripts(final Repository repository) {
        for (AgentSession session : repository.getSessions().values()) {
            long parts = session.getTranscriptParts();
            if (parts > 0) {
                final AgentTranscript transcript = session.getTranscript();
                while (parts > 0 && transcript.get(parts - 1).getMore()) {
                    transcript.remove(parts - 1);
                    parts--;
                }
                session.setTranscriptParts(parts);
                for (long index = 0; index < parts; index++) {
                    final TranscriptPart part = transcript.get(index);
                    final AgentTranscriptSeed seed = AgentTranscriptSeed.create();
                    seed.setSessionId(session.getSessionId());
                    seed.setSubpath(part.getSubpath());
                    seed.setData(part.getData());
                    seed.setMore(part.getMore());
                    _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, seed);
                }
            }
        }
    }

    /**
     * One part of a transcript append from the agent process's session store (RUMI-558). Each part is stored in its
     * own transaction; the batch's last part answers the process with {@code AgentStored}, which reaches the connector
     * only once this transaction, and so every earlier part, is replicated.
     */
    @EventHandler
    public void onAgentTranscriptAppend(final AgentTranscriptAppend append, final Repository repository) {
        AgentSession session = repository.getSessions().get(append.getSessionId());
        if (session == null) {
            session = AgentSession.create();
            session.setSessionId(append.getSessionId());
            repository.getSessions().put(append.getSessionId(), session);
        }
        final TranscriptPart part = TranscriptPart.create();
        part.setSubpath(append.getSubpath());
        part.setData(append.getData());
        part.setMore(append.getMore());
        final long index = session.getTranscriptParts();
        session.getTranscript().put(index, part);
        session.setTranscriptParts(index + 1);
        if (append.getLast()) {
            acknowledge(append.getSessionId(), append.getAckId());
        }
    }

    @EventHandler
    public void onAgentBroadcast(final AgentBroadcast broadcast, final Repository repository) {
        if (!AGENT_NAME.equals(broadcast.getSenderName())) {
            AgentPeer peer = repository.getPeers().get(broadcast.getSenderName());
            if (peer == null) {
                peer = AgentPeer.create();
                peer.setName(broadcast.getSenderName());
                repository.getPeers().put(broadcast.getSenderName(), peer);
            }
            final long now = System.currentTimeMillis();
            if (peer.getLastSeenMillis() > 0) {
                peer.setIntervalMillis(now - peer.getLastSeenMillis());
            }
            peer.setPurpose(broadcast.getPurpose());
            peer.setLastSeenMillis(now);
        }
    }

    @EventHandler
    public void onAgentRequest(final AgentRequest request, final Repository repository) {
        if (!AGENT_NAME.equals(request.getAgentName())) {
            // The keyed subscription should never let this in. Never forward it: a request arriving off the bus
            // is never ours to route, and forwarding loops if a filter is ever wrong.
            TRACER.log("ignored a request addressed to '" + request.getAgentName() + "'", Tracer.Level.WARNING);
        }
        else if (!isUuid(request.getSessionId())) {
            refuse(request, "invalid",
                  "sessionId must be a UUID (it is the agent's session id); got '" + request.getSessionId() + "'");
        }
        else if (isEmpty(request.getTurnId()) || isEmpty(request.getRequester())) {
            // Without a turn id the turn could never be matched to its events, and would hold a turn slot for ever.
            refuse(request, "invalid",
                  "turnId and requester are required");
        }
        else {
            AgentSession session = repository.getSessions().get(request.getSessionId());
            if (repository.getProcessFailed()) {
                refuse(request, "error",
                      "agent " + AGENT_NAME + " cannot run its agent process; see the service's log");
            }
            else if (session != null && session.getActiveTurnId() != null) {
                refuse(request, "busy",
                      "session " + request.getSessionId() + " already has turn " + session.getActiveTurnId() + " in progress");
            }
            else if (repository.getActiveTurns() >= MAX_ACTIVE_TURNS) {
                refuse(request, "busy",
                      "agent " + AGENT_NAME + " is already running " + MAX_ACTIVE_TURNS + " turns; try again shortly");
            }
            else {
                // Resume a session whose transcript is stored: the Agent SDK loads it from the store, so a session with
                // nothing stored (a new one, or one from before transcripts were stored) starts afresh.
                final boolean resume = session != null && session.getTranscriptParts() > 0;
                if (session == null) {
                    session = AgentSession.create();
                    session.setSessionId(request.getSessionId());
                    repository.getSessions().put(request.getSessionId(), session);
                }
                session.setActiveTurnId(request.getTurnId());
                session.setActiveRequester(request.getRequester());
                session.setActiveRequestorId(_messageSender.isRequest(request) ? request.getMetadata().getRequestorId() : null);
                session.setActiveRequestNumber(request.getRequestId());
                session.setActiveUserId(request.getUserId());
                session.setActivePrompt(request.getPrompt());
                session.setActiveSeq(0);
                repository.setActiveTurns(repository.getActiveTurns() + 1);
                final AgentTurn turn = AgentTurn.create();
                turn.setSessionId(request.getSessionId());
                turn.setTurnId(request.getTurnId());
                turn.setPrompt(request.getPrompt());
                turn.setResume(resume);
                turn.setRedrive(false);
                turn.setUserId(request.getUserId());
                _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, turn);
            }
        }
    }

    @EventHandler
    public void onAgentStop(final AgentStop stop, final Repository repository) {
        final AgentSession session = repository.getSessions().get(stop.getSessionId());
        if (AGENT_NAME.equals(stop.getAgentName()) && session != null && stop.getTurnId() != null
            && stop.getTurnId().equals(session.getActiveTurnId())) {
            session.setStopRequested(true);
            final AgentTurnStop turnStop = AgentTurnStop.create();
            turnStop.setSessionId(stop.getSessionId());
            turnStop.setTurnId(stop.getTurnId());
            _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, turnStop);
        }
    }

    /**
     * One event from the agent process. Whatever it is, it is acknowledged with {@code AgentStored} once this transaction
     * is stored, because the process writes nothing more until then (RUMI-559): an event for a turn that is no longer
     * current (stopped, or already ended) is acknowledged too, or the process would wait for ever.
     */
    @EventHandler
    public void onAgentProcessEvent(final AgentProcessEvent event, final Repository repository) {
        final AgentSession session = repository.getSessions().get(event.getSessionId());
        final boolean current = session != null && event.getTurnId() != null && event.getTurnId().equals(session.getActiveTurnId());
        if (current) {
            final String kind = event.getKind();
            final boolean last = "result".equals(kind) || "error".equals(kind) || "stopped".equals(kind);
            final String requester = session.getActiveRequester();
            final String payload = event.getPayload() == null ? "" : event.getPayload();
            if ("started".equals(kind)) {
                // The process took the turn on. Only a re-driven turn is worth telling the requester about.
                if ("redrive".equals(payload)) {
                    notify(session, event, requester, "resumed", "the agent restarted or failed over during this turn and is continuing it");
                }
            }
            else if (last) {
                replyToTurn(session, "result".equals(kind) ? "ok" : kind, payload);
                endAsksOf(repository, event.getSessionId(), event.getTurnId());
                endTurn(repository, session);
                session.setTurns(session.getTurns() + 1);
                if ("result".equals(kind)) {
                    session.setEstablished(true);
                }
                repository.setActiveTurns(Math.max(0, repository.getActiveTurns() - 1));
            }
            else {
                // A long payload arrives in pieces: the connector splits it under Rumi's string limit, sending the
                // earlier pieces as kind "part" (a reply's earlier pieces too), so a requester reassembles them in seq order.
                notify(session, event, requester, kind, payload);
            }
        }
        acknowledge(event.getSessionId(), event.getAckId());
    }

    /** The agent's list_peers tool: the peers heard from recently, as JSON, in the acknowledgement. */
    @EventHandler
    public void onAgentListPeers(final AgentListPeers list, final Repository repository) {
        final long now = System.currentTimeMillis();
        final ArrayNode peers = JSON.createArrayNode();
        int chars = 2;
        int unlisted = 0;
        for (AgentPeer peer : repository.getPeers().values()) {
            if (now - peer.getLastSeenMillis() <= silentAfterMillis(peer)) {
                final ObjectNode entry = JSON.createObjectNode();
                entry.put("name", peer.getName());
                entry.put("purpose", clip(peer.getPurpose(), MAX_PEER_PURPOSE_CHARS));
                final int size = entry.toString().length() + 1;
                if (chars + size <= MAX_PEER_TABLE_CHARS) {
                    peers.add(entry);
                    chars += size;
                }
                else {
                    unlisted++;
                }
            }
        }
        if (unlisted > 0) {
            TRACER.log("list_peers: " + unlisted + " peer(s) left out, the table is limited to " + MAX_PEER_TABLE_CHARS + " characters", Tracer.Level.WARNING);
        }
        acknowledge(list.getSessionId(), list.getAckId(), peers.toString());
    }

    /**
     * The agent's ask_peer tool: send the peer an AgentRequest on this turn's behalf, or refuse at once when the peer is
     * unknown or silent, so the tool call never waits on an agent that is not there.
     */
    @EventHandler
    public void onAgentAskPeer(final AgentAskPeer ask, final Repository repository) {
        final AgentPeer peer = isEmpty(ask.getPeer()) ? null : repository.getPeers().get(ask.getPeer());
        final long silentFor = peer == null ? 0L : System.currentTimeMillis() - peer.getLastSeenMillis();
        final AgentSession asking = repository.getSessions().get(ask.getSessionId());
        if (asking == null || ask.getTurnId() == null || !ask.getTurnId().equals(asking.getActiveTurnId())) {
            // From a process that has since died, or a turn that has ended: no tool call is waiting for the answer.
            answer(ask.getAskId(), "reply", "error", "the turn that asked has ended");
        }
        else if (peer == null) {
            answer(ask.getAskId(), "reply", "error", "unknown peer '" + ask.getPeer() + "'; the peers are: " + peerNames(repository));
        }
        else if (silentFor > silentAfterMillis(peer)) {
            answer(ask.getAskId(), "reply", "error", "peer '" + ask.getPeer() + "' has not been heard from for " + silentFor / 1000 + " s");
        }
        else {
            final AgentAsk record = AgentAsk.create();
            record.setAskId(ask.getAskId());
            record.setSessionId(ask.getSessionId());
            record.setTurnId(ask.getTurnId());
            record.setPeer(ask.getPeer());
            // One peer session per conversation and peer, so the peer remembers what it was asked before.
            record.setPeerSessionId(UUID.nameUUIDFromBytes((AGENT_NAME + "/" + ask.getSessionId() + "/" + ask.getPeer())
                                                           .getBytes(StandardCharsets.UTF_8)).toString());
            repository.getAsks().put(ask.getAskId(), record);
            final AgentRequest request = AgentRequest.create();
            request.setAgentName(ask.getPeer());
            request.setRequester(AGENT_NAME);
            request.setSessionId(record.getPeerSessionId());
            request.setTurnId(ask.getAskId());
            request.setPrompt(ask.getPrompt());
            // the peer's turn acts for the same user as the turn that asks, from state, never from the model
            request.setUserId(asking.getActiveUserId());
            sendToPeer(ask.getPeer(), request, true);
            final AgentAskTimeout timeout = AgentAskTimeout.create();
            timeout.setAskId(ask.getAskId());
            _engine.scheduleMessage(timeout, (int)Math.min(Integer.MAX_VALUE, ASK_TIMEOUT_MILLIS));
        }
        acknowledge(ask.getSessionId(), ask.getAckId());
    }

    /** A notification from a peer this agent asked: passed to the tool call that asked. */
    @EventHandler
    public void onAgentNotification(final AgentNotification notification, final Repository repository) {
        final AgentAsk ask = askFor(repository, notification.getRequester(), notification.getSessionId(), notification.getTurnId());
        if (ask != null) {
            answer(ask.getAskId(), "notification", notification.getKind(), notification.getPayload());
        }
    }

    /** A peer's reply to this agent's ask: it ends the tool call that asked. */
    @EventHandler
    public void onAgentReply(final AgentReply reply, final Repository repository) {
        final AgentAsk ask = askFor(repository, reply.getRequester(), reply.getSessionId(), reply.getTurnId());
        if (ask != null) {
            answer(ask.getAskId(), "reply", reply.getStatus(), reply.getText());
            repository.getAsks().remove(ask.getAskId());
        }
    }

    @EventHandler
    public void onAgentAskTimeout(final AgentAskTimeout timeout, final Repository repository) {
        final AgentAsk ask = repository.getAsks().get(timeout.getAskId());
        final EngineAsk engineAsk = ask == null ? engineAskById(repository, timeout.getAskId()) : null;
        if (engineAsk != null && !engineAsk.getReplied()) {
            // left in state: a re-driven turn asks again with the same request number, so an idempotent engine can tell
            answer(engineAsk.getAskId(), "reply", "timeout", "engine '" + engineAsk.getEngine() + "' did not reply within "
                   + ASK_TIMEOUT_MILLIS / 1000 + " s");
        }
        if (ask != null) {
            answer(ask.getAskId(), "reply", "timeout", "peer '" + ask.getPeer() + "' did not reply within " + ASK_TIMEOUT_MILLIS / 1000 + " s; it was stopped");
            endAsk(repository, ask);
        }
    }

    /** The ask a peer's notification or reply answers, or null: it must be addressed to this agent and still open. */
    private static AgentAsk askFor(final Repository repository, final String requester, final String peerSessionId, final String askId) {
        final AgentAsk ask = AGENT_NAME.equals(requester) && askId != null ? repository.getAsks().get(askId) : null;
        return ask != null && ask.getPeerSessionId().equals(peerSessionId) ? ask : null;
    }

    /** A turn ended: any ask it still has open is stopped, since no tool call is waiting for it any more. */
    private void endAsksOf(final Repository repository, final String sessionId, final String turnId) {
        final List<AgentAsk> open = new ArrayList<AgentAsk>();
        for (AgentAsk ask : repository.getAsks().values()) {
            if (ask.getSessionId().equals(sessionId) && ask.getTurnId().equals(turnId)) {
                open.add(ask);
            }
        }
        for (AgentAsk ask : open) {
            endAsk(repository, ask);
        }
    }

    /** Ends an ask no one will wait for any more: the peer is told to stop the turn, and the ask is forgotten. */
    private void endAsk(final Repository repository, final AgentAsk ask) {
        final AgentStop stop = AgentStop.create();
        stop.setAgentName(ask.getPeer());
        stop.setRequester(AGENT_NAME);
        stop.setSessionId(ask.getPeerSessionId());
        stop.setTurnId(ask.getAskId());
        sendToPeer(ask.getPeer(), stop, false);
        repository.getAsks().remove(ask.getAskId());
    }

    // ---- engines (RUMI-642) ----------------------------------------------------------------------------------------

    /** A Rumi string holds 32767 bytes: what goes to the process in one message stays under it, counted in UTF-8. */
    private static final int MAX_ENGINE_TEXT_BYTES = 30_000;

    /** list_engines: each allowed engine's purpose and the messages the agent may send it. */
    @EventHandler
    public void onAgentListEngines(final AgentListEngines list, final Repository repository) {
        final ArrayNode engines = JSON.createArrayNode();
        int bytes = 2;
        int unlisted = 0;
        for (java.util.Map.Entry<String, List<String>> allowed : allowedEngines().entrySet()) {
            final String engine = allowed.getKey();
            final java.util.Map<String, String> operations = operationsOf(engine);
            final ObjectNode entry = JSON.createObjectNode();
            entry.put("engine", engine);
            final String purpose = engineResource(engine, "purpose.txt");
            entry.put("purpose", purpose == null ? "(no purpose given)" : purpose.trim());
            final ArrayNode messages = entry.putArray("messages");
            for (String message : allowed.getValue()) {
                final ObjectNode m = messages.addObject();
                m.put("message", message);
                if (operations.containsKey(message)) {
                    m.put("tool", "ask_engine");
                    m.put("reply", operations.get(message));
                }
                else {
                    m.put("tool", "send_engine");
                }
            }
            // whole entries only, so what the process reads is still JSON (review of #64)
            final int size = entry.toString().getBytes(StandardCharsets.UTF_8).length + 1;
            if (bytes + size <= MAX_ENGINE_TEXT_BYTES - 200) {
                engines.add(entry);
                bytes += size;
            }
            else {
                unlisted++;
            }
        }
        if (unlisted > 0) {
            engines.addObject().put("unlisted", unlisted + " more engine(s) do not fit in one message; describe_engine works for any of them");
        }
        acknowledge(list.getSessionId(), list.getAckId(), engines.toString());
    }

    /** describe_engine: an allowed engine's api.xml, and the ROE definitions (documentation included) of its messages. */
    @EventHandler
    public void onAgentDescribeEngine(final AgentDescribeEngine describe, final Repository repository) {
        final List<String> messages = allowedEngines().get(describe.getEngine());
        final StringBuilder text = new StringBuilder();
        if (messages == null) {
            text.append("'").append(describe.getEngine()).append("' is not an engine this agent may call; see list_engines");
        }
        else {
            final String purpose = engineResource(describe.getEngine(), "purpose.txt");
            text.append("Engine ").append(describe.getEngine()).append(": ")
                .append(purpose == null ? "(no purpose given)" : purpose.trim()).append("\n\n");
            final java.util.Map<String, String> operations = operationsOf(describe.getEngine());
            final java.util.Set<String> shown = new java.util.LinkedHashSet<String>();
            for (String message : messages) {
                shown.add(message);
                if (operations.containsKey(message)) {
                    shown.add(operations.get(message));
                    text.append("ask_engine with ").append(message).append(", answered by ").append(operations.get(message)).append('\n');
                }
                else {
                    text.append("send_engine with ").append(message).append(" (one way, no reply)\n");
                }
            }
            text.append("\nThe messages, as the app's ROE model defines and documents them. Send a message's fields as JSON; ")
                .append("userId is filled in for you.\n");
            final String roe = engineResource("roe", "messages.xml");
            for (String message : shown) {
                text.append('\n').append(messageXml(roe, message));
            }
        }
        acknowledge(describe.getSessionId(), describe.getAckId(), clipUtf8(text.toString(), MAX_ENGINE_TEXT_BYTES));
    }

    /** ask_engine: request-reply with an allowed engine; the reply comes back to the tool call. */
    @EventHandler
    public void onAgentAskEngine(final AgentAskEngine ask, final Repository repository) {
        final AgentSession session = repository.getSessions().get(ask.getSessionId());
        final List<String> allowed = allowedEngines().get(ask.getEngine());
        final String reply = allowed == null ? null : operationsOf(ask.getEngine()).get(ask.getMessageName());
        if (session == null || ask.getTurnId() == null || !ask.getTurnId().equals(session.getActiveTurnId())) {
            answer(ask.getAskId(), "reply", "error", "this turn has ended");
        }
        else if (allowed == null || !allowed.contains(ask.getMessageName())) {
            answer(ask.getAskId(), "reply", "error", "this agent may not send " + ask.getMessageName() + " to '" + ask.getEngine() + "'; see list_engines");
        }
        else if (reply == null) {
            answer(ask.getAskId(), "reply", "error", ask.getMessageName() + " has no reply: send it with send_engine");
        }
        else {
            final String hash = payloadHash(ask.getMessageName(), ask.getJson());
            final EngineAsk earlier = engineAskFor(repository, ask.getSessionId(), ask.getTurnId(), ask.getMessageName(), hash, false);
            if (earlier != null) {
                earlier.setCarried(false);
            }
            if (earlier != null && earlier.getReplied()) {
                // a re-driven turn asking again: the engine already answered, so it is not asked twice
                answer(ask.getAskId(), "reply", "ok", earlier.getReply());
            }
            else {
                final long number = earlier != null ? earlier.getRequestNumber() : nextRequestNumber();
                final String refused = sendToEngine(ask.getEngine(), ask.getMessageName(), ask.getJson(), session.getActiveUserId(), number);
                if (refused != null) {
                    answer(ask.getAskId(), "reply", "error", refused);
                }
                else {
                    final EngineAsk record = earlier != null ? earlier : EngineAsk.create();
                    record.setAskId(ask.getAskId());
                    record.setSessionId(ask.getSessionId());
                    record.setTurnId(ask.getTurnId());
                    record.setEngine(ask.getEngine());
                    record.setMessageName(ask.getMessageName());
                    record.setPayloadHash(hash);
                    record.setOneWay(false);
                    record.setRequestNumber(number);
                    if (earlier == null) {
                        repository.getEngineAsks().put(number, record);
                    }
                    final AgentAskTimeout timeout = AgentAskTimeout.create();
                    timeout.setAskId(ask.getAskId());
                    _engine.scheduleMessage(timeout, (int)Math.min(Integer.MAX_VALUE, ASK_TIMEOUT_MILLIS));
                }
            }
        }
        acknowledge(ask.getSessionId(), ask.getAckId());
    }

    /** send_engine: a one-way message to an allowed engine; a re-driven turn repeating one its previous process sent does not send it again. */
    @EventHandler
    public void onAgentSendEngine(final AgentSendEngine send, final Repository repository) {
        final AgentSession session = repository.getSessions().get(send.getSessionId());
        final List<String> allowed = allowedEngines().get(send.getEngine());
        String result;
        if (session == null || send.getTurnId() == null || !send.getTurnId().equals(session.getActiveTurnId())) {
            result = "error: this turn has ended";
        }
        else if (allowed == null || !allowed.contains(send.getMessageName())) {
            result = "error: this agent may not send " + send.getMessageName() + " to '" + send.getEngine() + "'; see list_engines";
        }
        else if (operationsOf(send.getEngine()).containsKey(send.getMessageName())) {
            // sent one way, a request reaches a handler that replies, and replying to what is not a request stops that
            // engine (review of #64)
            result = "error: " + send.getMessageName() + " is a request with a reply: send it with ask_engine";
        }
        else {
            final String hash = payloadHash(send.getMessageName(), send.getJson());
            final EngineAsk earlier = engineAskFor(repository, send.getSessionId(), send.getTurnId(), send.getMessageName(), hash, true);
            if (earlier != null) {
                // a re-driven turn repeating what its previous process sent: not sent twice
                earlier.setCarried(false);
                result = "sent (already, before the agent restarted)";
            }
            else {
                final long number = nextRequestNumber();
                final String refused = sendToEngine(send.getEngine(), send.getMessageName(), send.getJson(), session.getActiveUserId(), -1L);
                if (refused != null) {
                    result = "error: " + refused;
                }
                else {
                    final EngineAsk record = EngineAsk.create();
                    record.setSessionId(send.getSessionId());
                    record.setTurnId(send.getTurnId());
                    record.setEngine(send.getEngine());
                    record.setMessageName(send.getMessageName());
                    record.setPayloadHash(hash);
                    record.setOneWay(true);
                    record.setRequestNumber(number);
                    repository.getEngineAsks().put(number, record);
                    result = "sent";
                }
            }
        }
        acknowledge(send.getSessionId(), send.getAckId(), result);
    }

    /**
     * An engine's reply to an ask of this agent's. The reply handlers App Builder generates in this Main when an engine is
     * allowed (one per reply type) call this: the reply is recorded with the turn and passed to the waiting tool call.
     */
    boolean answerEngineReply(final com.neeve.rog.IRogMessage reply, final Repository repository) {
        final EngineAsk ask = repository.getEngineAsks().get(reply.getRequestId());
        final boolean mine = ask != null && !ask.getOneWay();
        if (mine && !ask.getReplied()) {
            final String json = clipUtf8(reply.serializeToJson(), MAX_ENGINE_TEXT_BYTES);
            ask.setReplied(true);
            ask.setReply(json);
            answer(ask.getAskId(), "reply", "ok", json);
        }
        return mine;
    }

    /**
     * Builds {@code message} from {@code json}, fills its userId from the turn, and sends it to {@code engine} on this
     * agent's request-reply bus to it: as a request with {@code requestNumber}, or one way when it is negative.
     *
     * @return null when sent, else why not, for the model to read
     */
    private String sendToEngine(final String engine, final String message, final String json, final long userId, final long requestNumber) {
        String refused = null;
        try {
            final Class<?> type = Class.forName("{{AppPackageName}}.roe." + message);
            final com.neeve.rog.IRogMessage built = (com.neeve.rog.IRogMessage)type.getMethod("create").invoke(null);
            type.getMethod("deserializeFromJson", String.class).invoke(built, json == null || json.isBlank() ? "{}" : json);
            boolean otherUserId = false;
            boolean longUserId = false;
            for (java.lang.reflect.Method m : type.getMethods()) {
                if (m.getName().equals("setUserId") && m.getParameterCount() == 1) {
                    longUserId |= m.getParameterTypes()[0] == long.class;
                    otherUserId |= m.getParameterTypes()[0] != long.class;
                }
            }
            if (otherUserId && !longUserId) {
                // the user is the turn's, never the model's: a userId that cannot take it would keep what the model wrote
                throw new IllegalStateException(message + " has a userId that is not a Long, so this agent cannot fill it with the turn's user");
            }
            if (longUserId) {
                type.getMethod("setUserId", long.class).invoke(built, Long.valueOf(userId));
            }
            if (requestNumber >= 0) {
                built.setRequestId(requestNumber);
                built.setRequestorIdAsRaw(com.neeve.lang.XString.create(_engine.getName()));
            }
            _messageSender.sendMessage(AGENT_NAME + "-to-" + engine, "requests", built);
        }
        catch (java.lang.reflect.InvocationTargetException badJson) {
            refused = "could not build " + message + " from that JSON: " + badJson.getCause();
        }
        catch (ReflectiveOperationException | ClassCastException noSuchMessage) {
            refused = message + " is not a message of this app's ROE model";
        }
        catch (IllegalStateException userIdNotLong) {
            refused = userIdNotLong.getMessage();
        }
        catch (RuntimeException noBus) {
            refused = "could not send to '" + engine + "' [" + noBus + "]";
        }
        return refused;
    }

    private static EngineAsk engineAskFor(final Repository repository, final String sessionId, final String turnId,
                                          final String message, final String hash, final boolean oneWay) {
        EngineAsk found = null;
        for (EngineAsk ask : repository.getEngineAsks().values()) {
            if (ask.getSessionId().equals(sessionId) && ask.getTurnId().equals(turnId) && ask.getMessageName().equals(message)
                && hash.equals(ask.getPayloadHash()) && ask.getOneWay() == oneWay && ask.getCarried()) {
                found = ask;
            }
        }
        return found;
    }

    private static EngineAsk engineAskById(final Repository repository, final String askId) {
        EngineAsk found = null;
        for (EngineAsk ask : repository.getEngineAsks().values()) {
            if (askId != null && askId.equals(ask.getAskId())) {
                found = ask;
            }
        }
        return found;
    }

    private static String payloadHash(final String message, final String json) {
        String hex;
        try {
            final byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest((message + "\n" + (json == null ? "" : json)).getBytes(StandardCharsets.UTF_8));
            final StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            hex = sb.toString();
        }
        catch (java.security.NoSuchAlgorithmException impossible) {
            hex = String.valueOf((message + json).hashCode());
        }
        return hex;
    }

    /** Per engine, the allowed messages engines.txt marks as requests ({@code Request -> Reply}), filled by allowedEngines. */
    private static final java.util.Map<String, java.util.Map<String, String>> REQUESTS =
        new java.util.concurrent.ConcurrentHashMap<String, java.util.Map<String, String>>();

    /** The engines this agent may call (agent/engines.txt, written by App Builder's set_allowed_engines). */
    private static java.util.Map<String, List<String>> allowedEngines() {
        final java.util.Map<String, List<String>> out = new java.util.LinkedHashMap<String, List<String>>();
        final String text = resource("/agent/" + AGENT_NAME + "/engines.txt");
        if (text != null) {
            for (String line : text.split("\n")) {
                final String l = line.trim();
                final int colon = l.indexOf(':');
                if (!l.isEmpty() && !l.startsWith("#") && colon > 0) {
                    final List<String> messages = new ArrayList<String>();
                    final java.util.Map<String, String> requests = new java.util.LinkedHashMap<String, String>();
                    for (String m : l.substring(colon + 1).split(",")) {
                        final int arrow = m.indexOf("->");
                        final String name = (arrow >= 0 ? m.substring(0, arrow) : m).trim();
                        if (!name.isEmpty()) {
                            messages.add(name);
                            if (arrow >= 0) {
                                requests.put(name, m.substring(arrow + 2).trim());
                            }
                        }
                    }
                    out.put(l.substring(0, colon).trim(), messages);
                    REQUESTS.put(l.substring(0, colon).trim(), requests);
                }
            }
        }
        return out;
    }

    /** An engine's api.xml operations, request message to reply message, from the copy its build made. */
    private static java.util.Map<String, String> operationsOf(final String engine) {
        final java.util.Map<String, String> out = new java.util.LinkedHashMap<String, String>(REQUESTS.getOrDefault(engine, java.util.Collections.emptyMap()));
        final String api = engineResource(engine, "api.xml");
        if (api != null) {
            final java.util.regex.Matcher op = java.util.regex.Pattern.compile("<operation\\b[^>]*>").matcher(api);
            while (op.find()) {
                final String in = attribute(op.group(), "inMessage");
                final String outMessage = attribute(op.group(), "outMessage");
                if (in != null && outMessage != null) {
                    out.put(in.substring(in.lastIndexOf('.') + 1), outMessage.substring(outMessage.lastIndexOf('.') + 1));
                }
            }
        }
        return out;
    }

    private static String attribute(final String element, final String name) {
        final java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b" + name + "=\"([^\"]*)\"").matcher(element);
        return m.find() ? m.group(1) : null;
    }

    /** The {@code <message name="...">} element of the ROE model, as written there, or a note when absent. */
    private static String messageXml(final String roe, final String message) {
        String xml = "(" + message + " is not in the copied ROE model)";
        if (roe != null) {
            final java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?s)<message\\b[^>]*\\bname=\"" + java.util.regex.Pattern.quote(message)
                + "\"[^>]*?(/>|>.*?</message>)").matcher(roe);
            if (m.find()) {
                xml = m.group();
            }
        }
        return xml;
    }

    private static String engineResource(final String engine, final String file) {
        return resource("/agent/" + AGENT_NAME + "/engines/" + engine + "/" + file);
    }

    private static String resource(final String path) {
        String text = null;
        try (java.io.InputStream in = Main.class.getResourceAsStream(path)) {
            if (in != null) {
                text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        catch (java.io.IOException unreadable) {
            text = null;
        }
        return text;
    }

    /**
     * To a peer, through this agent's request-reply bus to it ({@code <agent>-to-<peer>}, which App Builder enables
     * between every two agents): an ask as a request, stamped with a request id and this engine's name as requestor id,
     * so the peer's notifications and reply come back on this agent's replies bus; a stop as a one-way message. No such
     * bus means no such peer: the ask then fails at once instead of timing out, and nothing escapes the handler.
     */
    private void sendToPeer(final String peer, final com.neeve.rog.IRogMessage message, final boolean request) {
        try {
            if (request) {
                message.setRequestId(nextRequestNumber());
                message.setRequestorIdAsRaw(com.neeve.lang.XString.create(_engine.getName()));
            }
            _messageSender.sendMessage(AGENT_NAME + "-to-" + peer, "requests", message);
        }
        catch (RuntimeException noBus) {
            TRACER.log("could not send to peer '" + peer + "' [" + noBus + "]", Tracer.Level.WARNING);
        }
    }

    private long _requestBase;
    private long _requestsIssued;

    /** Request ids unique across restarts and failovers: the engine's clock at the first request, then counting up. */
    private synchronized long nextRequestNumber() {
        if (_requestsIssued == 0) {
            // bit 62 set: apart from the ids RequestReply gives requests this agent's own code makes (same clock scheme,
            // far below 2^62), so a reply is never taken for an engine ask it is not (review of #64)
            _requestBase = (_engine.getEngineTime() * 1000L) | (1L << 62);
        }
        _requestsIssued++;
        return _requestBase + _requestsIssued;
    }

    private void answer(final String askId, final String kind, final String status, final String payload) {
        final AgentPeerAnswer answer = AgentPeerAnswer.create();
        answer.setAskId(askId);
        answer.setKind(kind);
        answer.setStatus(status);
        answer.setPayload(payload);
        _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, answer);
    }

    private static String peerNames(final Repository repository) {
        final List<String> names = new ArrayList<String>(repository.getPeers().keySet());
        return names.isEmpty() ? "(none yet)" : clip(String.join(", ", names), MAX_PEER_TABLE_CHARS);
    }

    /**
     * How long a peer may go unheard before it counts as gone: three of ITS broadcast intervals, which each agent sets
     * for itself, once two of its broadcasts have shown it; this agent's own until then.
     */
    private static long silentAfterMillis(final AgentPeer peer) {
        return PEER_MISSED_BROADCASTS * Math.max(BROADCAST_INTERVAL_MILLIS, peer.getIntervalMillis());
    }

    /**
     * At most {@code maxBytes} of UTF-8, never cut inside a character, with a note when cut: a Rumi string holds 32767
     * BYTES, and 30 000 characters of non-Latin text is far more (review of #64).
     */
    private static String clipUtf8(final String text, final int maxBytes) {
        final String value = text == null ? "" : text;
        final String note = "... [cut to fit one message]";
        String out = value;
        if (value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            final int budget = maxBytes - note.length();
            int bytes = 0;
            int end = 0;
            while (end < value.length()) {
                final int cp = value.codePointAt(end);
                final int size = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
                if (bytes + size > budget) {
                    break;
                }
                bytes += size;
                end += Character.charCount(cp);
            }
            out = value.substring(0, end) + note;
        }
        return out;
    }

    private static String clip(final String text, final int max) {
        final String value = text == null ? "" : text;
        return value.length() <= max ? value : value.substring(0, max) + "...";
    }

    /** Tells the agent process that what it sent with this id is stored (a piece without an id waits for its last). */
    private void acknowledge(final String sessionId, final long ackId) {
        acknowledge(sessionId, ackId, null);
    }

    private void acknowledge(final String sessionId, final long ackId, final String data) {
        if (ackId > 0) {
            final AgentStored stored = AgentStored.create();
            stored.setSessionId(sessionId);
            stored.setAckId(ackId);
            stored.setData(data);
            _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, stored);
        }
    }

    /** Ends the session's turn, and drops what it asked or sent engines: a late reply then finds nothing (review of #64). */
    private static void endTurn(final Repository repository, final AgentSession session) {
        final List<Long> done = new ArrayList<Long>();
        for (EngineAsk engineAsk : repository.getEngineAsks().values()) {
            if (engineAsk.getSessionId().equals(session.getSessionId()) && engineAsk.getTurnId().equals(session.getActiveTurnId())) {
                done.add(Long.valueOf(engineAsk.getRequestNumber()));
            }
        }
        for (Long number : done) {
            repository.getEngineAsks().remove(number.longValue());
        }
        session.setActiveTurnId(null);
        session.setActiveRequester(null);
        session.setActiveRequestorId(null);
        session.setActiveRequestNumber(0L);
        session.setActiveUserId(0L);
        session.setActivePrompt(null);
        session.setStopRequested(false);
    }

    /** Notifications are numbered here, in state, so their seq keeps rising when a re-driven turn starts over. */
    private void notify(final AgentSession session, final AgentProcessEvent event, final String requester, final String kind, final String payload) {
        final int seq = session.getActiveSeq() + 1;
        session.setActiveSeq(seq);
        final AgentNotification notification = AgentNotification.create();
        notification.setAgentName(AGENT_NAME);
        notification.setRequester(requester);
        notification.setSessionId(event.getSessionId());
        notification.setTurnId(event.getTurnId());
        notification.setSeq(seq);
        notification.setKind(kind);
        notification.setPayload(payload);
        // an intermediate reply to the request that started the turn (RUMI-642): Rumi delivers several replies to one
        // request, and the AgentReply that ends the turn closes it
        answerTurn(session, notification);
    }

    /** The turn's final reply, to the request that started it. */
    private void replyToTurn(final AgentSession session, final String status, final String text) {
        answerTurn(session, reply(session.getSessionId(), session.getActiveTurnId(), session.getActiveRequester(), status, text));
    }

    /** A request refused before it became a turn: answered straight away, through the request itself. */
    private void refuse(final AgentRequest request, final String status, final String text) {
        final AgentReply reply = reply(request.getSessionId(), request.getTurnId(), request.getRequester(), status, text);
        if (_messageSender.isRequest(request)) {
            _messageSender.sendReply(request, reply);
        }
        else {
            // sendReply on a message that is not a request stops this engine: such a request gets no answer
            TRACER.log("could not answer a request that carries no requestor id (" + status + ": " + text + ")", Tracer.Level.WARNING);
        }
    }

    private void answerTurn(final AgentSession session, final com.neeve.rog.IRogMessage message) {
        if (session.getActiveRequestorId() != null) {
            _messageSender.sendReply(session.getActiveRequestorId(), session.getActiveRequestNumber(), message);
        }
        else {
            TRACER.log("turn " + session.getActiveTurnId() + " has no requester to answer; its "
                       + message.getClass().getSimpleName() + " was not sent", Tracer.Level.WARNING);
        }
    }

    private static AgentReply reply(final String sessionId, final String turnId, final String requester, final String status, final String text) {
        final AgentReply reply = AgentReply.create();
        reply.setAgentName(AGENT_NAME);
        reply.setRequester(requester);
        reply.setSessionId(sessionId);
        reply.setTurnId(turnId);
        reply.setStatus(status);
        reply.setText(text);
        return reply;
    }

    private static boolean isEmpty(final String value) {
        return value == null || value.isEmpty();
    }

    private static boolean isUuid(final String value) {
        boolean uuid = false;
        if (value != null) {
            try {
                uuid = UUID.fromString(value).toString().equalsIgnoreCase(value);
            }
            catch (IllegalArgumentException notUuid) {
                uuid = false;
            }
        }
        return uuid;
    }
}
