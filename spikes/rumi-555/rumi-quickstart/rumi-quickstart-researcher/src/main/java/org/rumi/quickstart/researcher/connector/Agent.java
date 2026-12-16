package org.rumi.quickstart.researcher.connector;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.neeve.sma.MessageView;
import com.neeve.sma.SmaPermanentException;
import com.neeve.sma.spi.connector.Connector;
import com.neeve.trace.Tracer;

import org.rumi.quickstart.researcher.messages.AgentProcessEvent;
import org.rumi.quickstart.researcher.messages.AgentStored;
import org.rumi.quickstart.researcher.messages.AgentTurn;

/**
 * RUMI-555 spike: the connector OWNS the agent process. open() starts it, run() turns each line it
 * writes to stdout into an inbound AgentProcessEvent, processOutbound() writes each AgentTurn to its
 * stdin, and close() stops it. Only the primary opens its buses, so only the primary runs the process.
 */
public class Agent implements Connector {
    /** Spike-only: the pid of the last process started, so a test can prove close() leaves no orphan. */
    public static volatile long lastPid = -1;
    /** Spike-only (ack chain): AgentStored outbounds that reached the connector while their turn's ack was held. */
    public static final java.util.concurrent.atomic.AtomicInteger storedWhileHeld = new java.util.concurrent.atomic.AtomicInteger();
    /** Spike-only (ack chain): held turn acks released once the turn's final result was stored. */
    public static final java.util.concurrent.atomic.AtomicInteger heldReleased = new java.util.concurrent.atomic.AtomicInteger();
    /** Spike-only timings (System.nanoTime), so a test can order the events. */
    public static volatile long firstStoredAt, heldReleasedAt;
    /** Spike-only: how many times a connector opened (each open starts a process). */
    public static final java.util.concurrent.atomic.AtomicInteger opens = new java.util.concurrent.atomic.AtomicInteger();
    /** Spike-only: called with the running count of AgentStored received, BEFORE any ack is released. */
    public static volatile java.util.function.IntConsumer onStored;
    private static final java.util.concurrent.atomic.AtomicInteger storedReceived = new java.util.concurrent.atomic.AtomicInteger();

    private static final ObjectMapper JSON = new ObjectMapper();

    private Tracer _tracer;
    private Process _process;
    private BufferedWriter _stdin;
    private volatile boolean _closing;
    private boolean _ackChain;
    /** Ack chain: the AgentTurn's acknowledger per turn, held until the turn's final result is stored. */
    private final java.util.Map<String, OutboundAcknowledger> _held = new java.util.concurrent.ConcurrentHashMap<String, OutboundAcknowledger>();

    @Override
    final public void open(Properties config) throws Exception, SmaPermanentException {
        _tracer = Tracer.get("quickstart.researcher.connector.agent");
        // The bus descriptor's parameters (connector://...&agent_bridge=...) arrive here.
        _tracer.log("agent connector config: " + config, Tracer.Level.INFO);
        final String python = config.getProperty("agent_python", "python3");
        final String bridge = config.getProperty("agent_bridge");
        final boolean stub = Boolean.parseBoolean(config.getProperty("agent_stub", "false"));
        _ackChain = Boolean.parseBoolean(config.getProperty("agent_ackchain", "false"));
        opens.incrementAndGet();
        if (bridge == null || bridge.isEmpty()) {
            throw new SmaPermanentException("agent_bridge (the agent process script) has not been configured on the connector:// descriptor");
        }
        final List<String> command = new ArrayList<String>();
        command.add(python);
        command.add("-u");
        command.add(bridge);
        if (stub) {
            command.add("--stub");
        }
        if (_ackChain) {
            command.add("--ackchain");
        }
        final ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        _process = builder.start();
        lastPid = _process.pid();
        _stdin = new BufferedWriter(new OutputStreamWriter(_process.getOutputStream(), StandardCharsets.UTF_8));
        _tracer.log("agent process started, pid " + lastPid + ": " + command, Tracer.Level.INFO);
    }

    @Override
    final public void run(final BindingCallback callback) throws Exception {
        final BufferedReader stdout = new BufferedReader(new InputStreamReader(_process.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = stdout.readLine()) != null) {
            final JsonNode event = JSON.readTree(line);
            final AgentProcessEvent message = AgentProcessEvent.create();
            message.setSessionId(event.path("sessionId").asText());
            message.setTurnId(event.path("turnId").asText());
            message.setSeq(event.path("seq").asInt());
            message.setKind(event.path("kind").asText());
            message.setPayload(event.path("payload").asText());
            callback.processInbound(message, 0L, 0L, 0L, null);
        }
        if (!_closing) {
            callback.fail(new IllegalStateException("the agent process exited unexpectedly (exit code "
                                                    + (_process.isAlive() ? "unknown" : String.valueOf(_process.exitValue())) + ")"));
        }
    }

    @Override
    final public void processOutbound(final MessageView view, final OutboundAcknowledger acknowledger, int flags) throws Exception {
        boolean ackNow = true;
        try {
            if (view instanceof AgentTurn) {
                final AgentTurn turn = (AgentTurn)view;
                final ObjectNode request = JSON.createObjectNode();
                request.put("op", "turn");
                request.put("sessionId", turn.getSessionId());
                request.put("turnId", turn.getTurnId());
                request.put("prompt", turn.getPrompt());
                request.put("resume", turn.getResume());
                writeLine(request);
                if (_ackChain) {
                    // Hold T0: the transaction that sent this turn does not complete until it is acked.
                    _held.put(turn.getTurnId(), acknowledger);
                    ackNow = false;
                }
            }
            else if (view instanceof AgentStored) {
                // A storage transaction's outbound: its state change is committed (and replicated, to verify).
                final AgentStored stored = (AgentStored)view;
                if (firstStoredAt == 0) {
                    firstStoredAt = System.nanoTime();
                }
                final java.util.function.IntConsumer hook = onStored;
                if (hook != null) {
                    hook.accept(storedReceived.incrementAndGet());
                }
                if (_held.containsKey(stored.getTurnId())) {
                    storedWhileHeld.incrementAndGet();
                }
                final ObjectNode ack = JSON.createObjectNode();
                ack.put("op", "stored");
                ack.put("turnId", stored.getTurnId());
                ack.put("seq", stored.getSeq());
                writeLine(ack);
                // Girish's protocol: the storage transaction's outbound acks the HELD earlier transaction (T0),
                // then (in finally) itself. T0 is held for one store commit, not for the whole turn: holding it
                // longer would stall every later transaction in the engine, since completion is in order.
                final OutboundAcknowledger held = _held.remove(stored.getTurnId());
                if (held != null) {
                    heldReleasedAt = System.nanoTime();
                    held.acknowledge();
                    heldReleased.incrementAndGet();
                }
            }
        }
        finally {
            if (ackNow) {
                acknowledger.acknowledge();
            }
        }
    }

    private void writeLine(final ObjectNode line) throws java.io.IOException {
        _stdin.write(JSON.writeValueAsString(line));
        _stdin.newLine();
        _stdin.flush();
    }

    @Override
    final public void close() throws Exception {
        _closing = true;
        if (_process != null) {
            _stdin.close(); // the bridge exits when its stdin closes
            if (!_process.waitFor(10, TimeUnit.SECONDS)) {
                _tracer.log("agent process did not exit within 10 s of stdin closing; destroying it", Tracer.Level.WARNING);
                _process.destroyForcibly();
                _process.waitFor(5, TimeUnit.SECONDS);
            }
            _tracer.log("agent process stopped, pid " + _process.pid(), Tracer.Level.INFO);
        }
    }
}
