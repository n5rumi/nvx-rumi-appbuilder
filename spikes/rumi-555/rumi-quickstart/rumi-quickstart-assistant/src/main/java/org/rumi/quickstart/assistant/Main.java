package org.rumi.quickstart.assistant;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.neeve.aep.AepEngine;
import com.neeve.aep.AepMessageSender;
import com.neeve.aep.IAepApplicationStateFactory;
import com.neeve.aep.annotations.EventHandler;
import com.neeve.server.app.annotations.AppHAPolicy;
import com.neeve.server.app.annotations.AppInjectionPoint;
import com.neeve.server.app.annotations.AppStateFactoryAccessor;
import com.neeve.sma.MessageView;

import org.rumi.quickstart.assistant.messages.AgentProcessEvent;
import org.rumi.quickstart.assistant.messages.AgentStored;
import org.rumi.quickstart.assistant.messages.AgentTurn;
import org.rumi.quickstart.assistant.state.Repository;
import org.rumi.quickstart.roe.AgentNotification;
import org.rumi.quickstart.roe.AgentReply;
import org.rumi.quickstart.roe.AgentRequest;

/**
 * RUMI-555 spike: an agent service. No handler ever waits on the model. A request becomes an
 * AgentTurn sent to the connector bus; each event the agent process produces comes back as an
 * AgentProcessEvent and is published as an AgentNotification, or as the final AgentReply.
 */
@AppHAPolicy(value = AepEngine.HAPolicy.StateReplication)
public class Main {
    static final String AGENT_BUS = "quickstart-assistant-agent";
    static final String AGENT_NAME = "assistant";

    /** Spike-only: what the service published, so an in-process test can observe it. */
    public static final Queue<String> published = new ConcurrentLinkedQueue<String>();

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

    public AepEngine getEngine() {
        return _engine;
    }

    @EventHandler
    public void onAgentRequest(final AgentRequest message, final Repository repository) {
        final AgentTurn turn = AgentTurn.create();
        turn.setSessionId(message.getSessionId());
        turn.setTurnId(message.getTurnId());
        turn.setPrompt(message.getPrompt());
        turn.setResume(Boolean.TRUE.equals(Boolean.valueOf(seenSession(message.getSessionId()))));
        _messageSender.sendMessageThroughBus(AGENT_BUS, turn);
        rememberSession(message.getSessionId());
    }

    @EventHandler
    public void onAgentProcessEvent(final AgentProcessEvent message, final Repository repository) {
        final String kind = message.getKind();
        // Store what the agent produced, then tell the connector it is stored: this transaction's
        // outbound AgentStored is released only after its store commit (the ack chain, RUMI-559).
        repository.setStoredCount(repository.getStoredCount() + 1);
        repository.setLastStoredSeq(message.getSeq());
        final AgentStored stored = AgentStored.create();
        stored.setSessionId(message.getSessionId());
        stored.setTurnId(message.getTurnId());
        stored.setSeq(message.getSeq());
        stored.setKind(kind);
        _messageSender.sendMessageThroughBus(AGENT_BUS, stored);
        if ("result".equals(kind) || "error".equals(kind)) {
            final AgentReply reply = AgentReply.create();
            reply.setAgentName(AGENT_NAME);
            reply.setSessionId(message.getSessionId());
            reply.setTurnId(message.getTurnId());
            reply.setStatus("result".equals(kind) ? "ok" : "error");
            reply.setText(message.getPayload());
            _messageSender.sendMessage(reply);
            published.add("reply|" + reply.getSessionId() + "|" + reply.getTurnId() + "|" + reply.getStatus() + "|" + reply.getText());
        }
        else {
            final AgentNotification notification = AgentNotification.create();
            notification.setAgentName(AGENT_NAME);
            notification.setSessionId(message.getSessionId());
            notification.setTurnId(message.getTurnId());
            notification.setSeq(message.getSeq());
            notification.setKind(kind);
            notification.setPayload(message.getPayload());
            _messageSender.sendMessage(notification);
            published.add("notification|" + notification.getSessionId() + "|" + notification.getTurnId() + "|" + notification.getSeq() + "|" + kind + "|" + notification.getPayload());
        }
    }

    // Spike shortcut: sessions seen, held in memory. The template keeps them in replicated state (RUMI-558).
    private final java.util.Set<String> _sessions = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    private boolean seenSession(final String sessionId) {
        return _sessions.contains(sessionId);
    }

    private void rememberSession(final String sessionId) {
        _sessions.add(sessionId);
    }
}
