package org.rumi.quickstart.assistant;

import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.IAepApplicationStateFactory;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.aep.event.AepMessagingPrestartEvent;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.server.app.annotations.AppStateFactoryAccessor;
import com.neeve.sma.MessageView;

import org.rumi.quickstart.assistant.messages.AgentBroadcastTick;
import org.rumi.quickstart.assistant.messages.AgentProcessEvent;
import org.rumi.quickstart.assistant.messages.AgentStored;
import org.rumi.quickstart.assistant.messages.AgentTurn;
import org.rumi.quickstart.assistant.messages.AskPeer;
import org.rumi.quickstart.assistant.state.Repository;
import org.rumi.quickstart.roe.AgentBroadcast;
import org.rumi.quickstart.roe.AgentNotification;
import org.rumi.quickstart.roe.AgentReply;
import org.rumi.quickstart.roe.AgentRequest;

/**
 * RUMI-555/556 spike: an agent service addressed by name.
 *
 * <p>Requests arrive on the "agents" channel, keyed AGENTS/${agentName}; this service joins it filtered on
 * its own name. Notifications and the reply go to the requester on "agent-replies", keyed by requester.
 * Every agent announces itself on "agent-broadcast" periodically, armed from the FirstMessage, so a new
 * primary re-arms it after a failover. No handler ever waits on the model.
 */
@AppHAPolicy(value = AepEngine.HAPolicy.StateReplication)
public class Main {
    static final String AGENT_NAME = "assistant";
    static final String AGENT_PURPOSE = "General assistant: answers questions and delegates research.";
    static final String AGENT_BUS = "quickstart-assistant-agent";
    static final String APP_BUS = "quickstart";
    static final int BROADCAST_INTERVAL_MILLIS = Integer.getInteger("agent.broadcast.millis", 30_000);

    /** Spike-only: what the service published, so an in-process test can observe it. */
    public static final Queue<String> published = new ConcurrentLinkedQueue<String>();
    /** Spike-only: routing observations (received, misrouted, replies received, peers seen). */
    public static final Queue<String> events = new ConcurrentLinkedQueue<String>();
    /** Spike-only: the peer table built from AgentBroadcast (the template keeps it in state). */
    public static final Map<String, String> peers = new ConcurrentHashMap<String, String>();
    /** Spike diagnostics: sno of the last AgentBroadcast received from a peer. */
    public static volatile long lastBroadcastSnoReceived = -1;

    private AepEngine _engine;
    private AepMessageSender _messageSender;
    // Spike shortcuts held in memory; the template keeps both in replicated state (RUMI-557/558).
    private final java.util.Set<String> _sessions = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private final Map<String, String> _requesterByTurn = new ConcurrentHashMap<String, String>();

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

    /** Spike diagnostics for Rumi core (-Daeptrace=true): message and sequence-number trace on this engine. */
    @AppInjectionPoint
    public void injectDescriptor(final com.neeve.aep.AepEngineDescriptor descriptor) {
        if (Boolean.getBoolean("aeptrace")) {
            descriptor.setEnableMessageTrace(true);
            descriptor.setEnableSequenceNumberTrace(true);
        }
    }

    @AppInjectionPoint
    public void setMessageSender(AepMessageSender messageSender) {
        _messageSender = messageSender;
    }

    public AepEngine getEngine() {
        return _engine;
    }

    /** FirstMessage: runs whenever messaging starts, including on a new primary after failover. */
    @EventHandler
    public void onMessagingPrestart(final AepMessagingPrestartEvent event) {
        final AgentBroadcastTick tick = AgentBroadcastTick.create();
        tick.setIntervalMillis(BROADCAST_INTERVAL_MILLIS);
        event.setFirstMessage(tick);
        events.add("prestart");
    }

    @EventHandler
    public void onAgentBroadcastTick(final AgentBroadcastTick tick, final Repository repository) {
        events.add("tick");
        final AgentBroadcast broadcast = AgentBroadcast.create();
        broadcast.setSenderName(AGENT_NAME);
        broadcast.setPurpose(AGENT_PURPOSE);
        _messageSender.sendMessage(APP_BUS, "agent-broadcast", broadcast);
        final AgentBroadcastTick next = AgentBroadcastTick.create();
        next.setIntervalMillis(tick.getIntervalMillis());
        _engine.scheduleMessage(next, tick.getIntervalMillis());
    }

    @EventHandler
    public void onAgentBroadcast(final AgentBroadcast message, final Repository repository) {
        if (!AGENT_NAME.equals(message.getSenderName())) {
            peers.put(message.getSenderName(), message.getPurpose());
            events.add("peer|" + message.getSenderName());
            lastBroadcastSnoReceived = message.getMessageSequenceNumber();
        }
    }

    @EventHandler
    public void onAgentRequest(final AgentRequest message, final Repository repository) {
        if (AGENT_NAME.equals(message.getAgentName())) {
            events.add("received|" + message.getTurnId() + "|from=" + message.getRequester());
            _requesterByTurn.put(message.getTurnId(), message.getRequester());
            final AgentTurn turn = AgentTurn.create();
            turn.setSessionId(message.getSessionId());
            turn.setTurnId(message.getTurnId());
            turn.setPrompt(message.getPrompt());
            turn.setResume(_sessions.contains(message.getSessionId()));
            _messageSender.sendMessageThroughBus(AGENT_BUS, turn);
            _sessions.add(message.getSessionId());
        }
        else {
            // Addressed to another agent: the keyed subscription should never let this in. Never forward
            // it: a request arriving off the bus is never ours to route (that path loops if a filter is wrong).
            events.add("misrouted|" + message.getAgentName() + "|" + message.getTurnId());
        }
    }

    /** Asking a peer starts INSIDE the service (in the template, from the agent's tool call; RUMI-560). */
    @EventHandler
    public void onAskPeer(final AskPeer ask, final Repository repository) {
        final AgentRequest request = AgentRequest.create();
        request.setAgentName(ask.getPeerName());
        request.setRequester(AGENT_NAME);
        request.setSessionId(ask.getSessionId());
        request.setTurnId(ask.getTurnId());
        request.setPrompt(ask.getPrompt());
        events.add("asked|" + ask.getPeerName() + "|" + ask.getTurnId());
        _messageSender.sendMessage(APP_BUS, "agents", request);
    }

    @EventHandler
    public void onAgentNotification(final AgentNotification message, final Repository repository) {
        events.add("gotNotification|" + message.getAgentName() + "|" + message.getTurnId() + "|" + message.getSeq());
    }

    @EventHandler
    public void onAgentReply(final AgentReply message, final Repository repository) {
        events.add("gotReply|" + message.getAgentName() + "|" + message.getTurnId() + "|" + message.getStatus() + "|" + message.getText());
    }

    @EventHandler
    public void onAgentProcessEvent(final AgentProcessEvent message, final Repository repository) {
        final String kind = message.getKind();
        // Store what the agent produced, then tell the connector it is stored (the ack chain, RUMI-559).
        repository.setStoredCount(repository.getStoredCount() + 1);
        repository.setLastStoredSeq(message.getSeq());
        final AgentStored stored = AgentStored.create();
        stored.setSessionId(message.getSessionId());
        stored.setTurnId(message.getTurnId());
        stored.setSeq(message.getSeq());
        stored.setKind(kind);
        _messageSender.sendMessageThroughBus(AGENT_BUS, stored);
        final String requester = _requesterByTurn.get(message.getTurnId());
        if ("result".equals(kind) || "error".equals(kind)) {
            final AgentReply reply = AgentReply.create();
            reply.setAgentName(AGENT_NAME);
            reply.setRequester(requester);
            reply.setSessionId(message.getSessionId());
            reply.setTurnId(message.getTurnId());
            reply.setStatus("result".equals(kind) ? "ok" : "error");
            reply.setText(message.getPayload());
            _messageSender.sendMessage(APP_BUS, "agent-replies", reply);
            published.add("reply|" + reply.getSessionId() + "|" + reply.getTurnId() + "|" + reply.getStatus() + "|" + reply.getText());
            _requesterByTurn.remove(message.getTurnId());
        }
        else {
            final AgentNotification notification = AgentNotification.create();
            notification.setAgentName(AGENT_NAME);
            notification.setRequester(requester);
            notification.setSessionId(message.getSessionId());
            notification.setTurnId(message.getTurnId());
            notification.setSeq(message.getSeq());
            notification.setKind(kind);
            notification.setPayload(message.getPayload());
            _messageSender.sendMessage(APP_BUS, "agent-replies", notification);
            published.add("notification|" + notification.getSessionId() + "|" + notification.getTurnId() + "|" + notification.getSeq() + "|" + kind + "|" + notification.getPayload());
        }
    }
}
