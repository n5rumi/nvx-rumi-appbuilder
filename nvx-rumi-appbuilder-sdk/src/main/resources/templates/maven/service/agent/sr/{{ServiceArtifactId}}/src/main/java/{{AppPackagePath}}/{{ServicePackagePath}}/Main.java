package {{AppPackageName}}.{{ServicePackageName}};

import java.util.UUID;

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

import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentBroadcastTick;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentProcessEvent;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentStored;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentTranscriptAppend;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentTranscriptSeed;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentTurn;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentTurnStop;
import {{AppPackageName}}.{{ServicePackageName}}.state.AgentPeer;
import {{AppPackageName}}.{{ServicePackageName}}.state.AgentSession;
import {{AppPackageName}}.{{ServicePackageName}}.state.AgentTranscript;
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
 * <li><b>Addressed by name.</b> {@code AgentRequest} and {@code AgentStop} arrive on the {@code agents}
 *     channel, keyed by the target agent's name; this service joins it filtered on {@link #AGENT_NAME}.
 *     Notifications and the final reply go to the requester on {@code agent-replies}, keyed by requester.</li>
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
            endTurnsFromAPreviousProcess(repository);
            pushTranscripts(repository);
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
     * Messaging just started (a restart, or this member just became primary on a failover): the agent process
     * behind any turn still recorded in state is gone, and the new one knows nothing of it. End each such turn
     * with an error reply rather than leave its session, and the agent's turn count, busy for ever.
     */
    private void endTurnsFromAPreviousProcess(final Repository repository) {
        for (AgentSession session : repository.getSessions().values()) {
            if (session.getActiveTurnId() != null) {
                reply(session.getSessionId(), session.getActiveTurnId(), session.getActiveRequester(), "error",
                      "the agent restarted or failed over during this turn; send the request again");
                session.setActiveTurnId(null);
                session.setActiveRequester(null);
            }
        }
        repository.setActiveTurns(0);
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
            final AgentStored stored = AgentStored.create();
            stored.setSessionId(append.getSessionId());
            stored.setAppendId(append.getAppendId());
            _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, stored);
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
            peer.setPurpose(broadcast.getPurpose());
            peer.setLastSeenMillis(System.currentTimeMillis());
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
            reply(request.getSessionId(), request.getTurnId(), request.getRequester(), "invalid",
                  "sessionId must be a UUID (it is the agent's session id); got '" + request.getSessionId() + "'");
        }
        else if (isEmpty(request.getTurnId()) || isEmpty(request.getRequester())) {
            // Without a turn id the turn could never be matched to its events, and would hold a turn slot for ever.
            reply(request.getSessionId(), request.getTurnId(), request.getRequester(), "invalid",
                  "turnId and requester are required");
        }
        else {
            AgentSession session = repository.getSessions().get(request.getSessionId());
            if (session != null && session.getActiveTurnId() != null) {
                reply(request.getSessionId(), request.getTurnId(), request.getRequester(), "busy",
                      "session " + request.getSessionId() + " already has turn " + session.getActiveTurnId() + " in progress");
            }
            else if (repository.getActiveTurns() >= MAX_ACTIVE_TURNS) {
                reply(request.getSessionId(), request.getTurnId(), request.getRequester(), "busy",
                      "agent " + AGENT_NAME + " is already running " + MAX_ACTIVE_TURNS + " turns; try again shortly");
            }
            else {
                // Resume only a session the Agent SDK has actually saved: one whose turn has completed.
                final boolean resume = session != null && session.getEstablished();
                if (session == null) {
                    session = AgentSession.create();
                    session.setSessionId(request.getSessionId());
                    repository.getSessions().put(request.getSessionId(), session);
                }
                session.setActiveTurnId(request.getTurnId());
                session.setActiveRequester(request.getRequester());
                repository.setActiveTurns(repository.getActiveTurns() + 1);
                final AgentTurn turn = AgentTurn.create();
                turn.setSessionId(request.getSessionId());
                turn.setTurnId(request.getTurnId());
                turn.setPrompt(request.getPrompt());
                turn.setResume(resume);
                _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, turn);
            }
        }
    }

    @EventHandler
    public void onAgentStop(final AgentStop stop, final Repository repository) {
        final AgentSession session = repository.getSessions().get(stop.getSessionId());
        if (AGENT_NAME.equals(stop.getAgentName()) && session != null && stop.getTurnId() != null
            && stop.getTurnId().equals(session.getActiveTurnId())) {
            final AgentTurnStop turnStop = AgentTurnStop.create();
            turnStop.setSessionId(stop.getSessionId());
            turnStop.setTurnId(stop.getTurnId());
            _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, turnStop);
        }
    }

    @EventHandler
    public void onAgentProcessEvent(final AgentProcessEvent event, final Repository repository) {
        final AgentSession session = repository.getSessions().get(event.getSessionId());
        final boolean current = session != null && event.getTurnId() != null && event.getTurnId().equals(session.getActiveTurnId());
        if (current) {
            final String kind = event.getKind();
            final boolean last = "result".equals(kind) || "error".equals(kind) || "stopped".equals(kind);
            final String requester = session.getActiveRequester();
            final String payload = event.getPayload() == null ? "" : event.getPayload();
            if (last) {
                reply(event.getSessionId(), event.getTurnId(), requester, "result".equals(kind) ? "ok" : kind, payload);
                session.setActiveTurnId(null);
                session.setActiveRequester(null);
                session.setTurns(session.getTurns() + 1);
                if ("result".equals(kind)) {
                    session.setEstablished(true);
                }
                repository.setActiveTurns(Math.max(0, repository.getActiveTurns() - 1));
            }
            else {
                // A long payload arrives in pieces: the connector splits it under Rumi's string limit, sending the
                // earlier pieces as kind "part" (a reply's earlier pieces too), so a requester reassembles them in seq order.
                notify(event, requester, kind, payload);
            }
        }
    }

    private void notify(final AgentProcessEvent event, final String requester, final String kind, final String payload) {
        final AgentNotification notification = AgentNotification.create();
        notification.setAgentName(AGENT_NAME);
        notification.setRequester(requester);
        notification.setSessionId(event.getSessionId());
        notification.setTurnId(event.getTurnId());
        notification.setSeq(event.getSeq());
        notification.setKind(kind);
        notification.setPayload(payload);
        _messageSender.sendMessage(AGENTS_BUS, "agent-replies", notification);
    }

    private void reply(final String sessionId, final String turnId, final String requester, final String status, final String text) {
        final AgentReply reply = AgentReply.create();
        reply.setAgentName(AGENT_NAME);
        reply.setRequester(requester);
        reply.setSessionId(sessionId);
        reply.setTurnId(turnId);
        reply.setStatus(status);
        reply.setText(text);
        _messageSender.sendMessage(AGENTS_BUS, "agent-replies", reply);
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
