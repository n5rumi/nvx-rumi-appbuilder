package {{AppPackageName}}.{{ServicePackageName}}.connector;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.neeve.sma.MessageView;
import com.neeve.sma.SmaPermanentException;
import com.neeve.sma.spi.connector.Connector;
import com.neeve.trace.Tracer;

import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentAskEngine;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentAskPeer;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentDescribeEngine;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentListEngines;
import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentSendEngine;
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

/**
 * Owns the {{ServiceDisplayName}} agent's process: a Python process running the Claude Agent SDK.
 *
 * <ul>
 * <li>{@code open()} checks the host's Agent SDK version and starts the process. Only the PRIMARY opens its
 *     buses, so only the primary runs it.</li>
 * <li>{@code run()} turns each JSON line the process writes into an inbound {@code AgentProcessEvent}.</li>
 * <li>{@code processOutbound()} writes each {@code AgentTurn} / {@code AgentTurnStop} to the process.</li>
 * <li><b>Transcripts</b> (RUMI-558): the process's session store writes {@code {"op": "append"}} lines, which become
 *     {@code AgentTranscriptAppend} parts; the service's {@code AgentStored} goes back as {@code {"op": "stored"}}, and
 *     the FirstMessage's {@code AgentTranscriptSeed} parts as {@code {"op": "seed"}}.</li>
 * <li><b>The acknowledgement chain</b> (RUMI-559): the acknowledgement of the transaction that sent an {@code AgentTurn}
 *     is HELD until the next {@code AgentStored} arrives (one store commit), then released, then that storage
 *     transaction's own. The process writes nothing more until it is told {@code stored}, so every event is in
 *     replicated state before the agent goes on. A re-sent {@code AgentTurn} (possible duplicate, after a failover) is
 *     dropped: the new primary re-drives every turn in flight from its state.</li>
 * <li><b>A process that dies</b> is replaced in place: held acknowledgements are released (what they held is
 *     replicated), and {@code AgentProcessRestarted} tells the service, which pushes the transcripts and re-drives the
 *     turns in flight. The process's own children are killed with it: they are tracked while it runs, because once it
 *     has exited they are no longer its descendants. If it dies more than {@link #MAX_RESTARTS} times within
 *     {@link #RESTART_WINDOW_MILLIS}, cannot be started again, or reading it fails unexpectedly, the connector gives up:
 *     {@code AgentProcessRestarted} with {@code failed} set tells the service, which ends every turn in flight with an
 *     error and refuses requests. The binding is failed only once the service has HANDLED that (RUMI-620): it answers
 *     with {@code AgentProcessRestarted} ({@code failed}) through this connector, which Rumi sends only after that
 *     transaction commits, so the ended turns are replicated and their error replies sent before the engine stops.
 *     The wait is bounded by {@link #GIVE_UP_HANDLED_WAIT_MILLIS}. A write to a dead process is dropped, never thrown:
 *     the restart re-drives from state. A re-sent {@code AgentStored} is dropped too: it answered a process that
 *     has gone.</li>
 * <li><b>Peers</b> (RUMI-560): the process's {@code list_peers} and {@code ask_peer} tools write {@code {"op": "peers"}}
 *     and {@code {"op": "ask"}}, which become {@code AgentListPeers} and {@code AgentAskPeer}; the peer table comes
 *     back as {@code stored}'s {@code data}, and the peer's notifications and reply as {@code {"op": "peer"}}.</li>
 * <li>{@code close()} releases every held acknowledgement, closes the process's stdin (it exits), and kills it after a
 *     grace period.</li>
 * </ul> A payload longer than {@link #MAX_PAYLOAD_CHARS} is split HERE, before it is put in a
 * Rumi message: the earlier pieces as kind {@code part}, the last with its own kind (a transcript entry likewise, as
 * parts with {@code more} set on all but the last). A Rumi string field holds at
 * most 32767 bytes, and a character takes up to 3 in UTF-8. Settings ride this bus's {@code connector://} descriptor ({@code agent_*} parameters, filled from
 * the config's env); {@code open(Properties)} receives them.
 * <p>
 * The process's stderr (its human-readable output) is appended to {@code logs/agent-process.log} in the agent's
 * workspace (RUMI-613), with a line marking each process start. When a process dies, or the connector gives up, the
 * tail of that file is logged here, so the reason travels with the service's own log.
 */
public class AgentConnector implements Connector {
    /** The Claude Agent SDK version this service was generated for. The host must have exactly this. */
    public static final String AGENT_SDK_VERSION = "0.2.195";
    /** The agent worker image's Python (Rumi Management, RUMI-563). */
    static final String AGENT_RUNTIME_PYTHON = "/opt/rumi/agent-runtime/bin/python";

    /** Longest payload put in one message, in characters (8000 x 3 bytes fits a Rumi string). */
    static final int MAX_PAYLOAD_CHARS = 8_000;

    /** How many times a process that dies is replaced within {@link #RESTART_WINDOW_MILLIS} before the binding fails. */
    static final int MAX_RESTARTS = 3;
    static final long RESTART_WINDOW_MILLIS = 60_000;
    /** How long a give-up waits for the service to have handled it before the binding is failed anyway (RUMI-620). */
    static final long GIVE_UP_HANDLED_WAIT_MILLIS = 30_000;

    /** The process's stderr, under the agent workspace (RUMI-613). */
    static final String STDERR_LOG = "logs/agent-process.log";
    /** A stderr log larger than this when the connector opens is moved aside to {@code .1}, replacing the previous one. */
    static final long STDERR_LOG_ROLL_BYTES = 10L * 1024 * 1024;
    /** How many lines of the stderr log are logged when a process dies or the connector gives up. */
    static final int STDERR_TAIL_LINES = 40;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Tracer TRACER = Tracer.get("{{AppTokenName}}.{{ServicePackageName}}.connector");

    private ProcessBuilder _builder;
    private Path _stderrLog;
    private boolean _stub;
    private Process _process;
    private BufferedWriter _stdin;
    private volatile boolean _closing;
    /** Acknowledgements of transactions that sent an AgentTurn, held until the next AgentStored (RUMI-559). */
    private final Deque<OutboundAcknowledger> _held = new ArrayDeque<OutboundAcknowledger>();
    /** When the process was last replaced, most recent last, for the crash-loop limit. */
    private final Deque<Long> _restarts = new ArrayDeque<Long>();
    /** The running process's children (the Claude CLI), collected while it runs, so they die with it. */
    private final Set<ProcessHandle> _family = ConcurrentHashMap.newKeySet();
    /** When {@link #_family} was last refreshed. */
    private long _familySeenMillis;
    /** The connector gave up on the agent process; nothing more is written to it. */
    private volatile boolean _failed;
    /** Counted down when the service's answer to a give-up arrives (RUMI-620); replaced on every give-up. */
    private volatile CountDownLatch _giveUpHandled = new CountDownLatch(1);

    @Override
    final public void open(final Properties config) throws Exception, SmaPermanentException {
        // The engine may reopen this same instance: start clean, or a later process death would go unreported.
        _closing = false;
        _failed = false;
        _family.clear();
        _restarts.clear();
        final String python = resolvePython(setting(config, "agent_python"));
        final boolean stub = Boolean.parseBoolean(config.getProperty("agent_stub", "false"));
        _stub = stub;
        if (!stub) {
            checkAgentSdk(python);
        }
        final Path workspace = Paths.get(config.getProperty("agent_workspace", "agent-workspace/{{ServiceTokenName}}")).toAbsolutePath();
        final Path cwd = Files.createDirectories(workspace.resolve("cwd"));
        final Path script = extractScript(workspace);
        final List<String> command = new ArrayList<String>();
        command.add(python);
        command.add("-u");
        command.add(script.toString());
        if (stub) {
            command.add("--stub");
        }
        final ProcessBuilder builder = new ProcessBuilder(command).directory(cwd.toFile());
        // Human-readable output goes to a file of its own (RUMI-613): on the container's console it interleaved with
        // everything else and was lost in a daemonized run. A file, like an inherited stream, can never fill and block
        // the process mid-turn. Appended, so a replaced process's last words stay for the one that follows it.
        _stderrLog = openStderrLog(workspace);
        builder.redirectError(ProcessBuilder.Redirect.appendTo(_stderrLog.toFile()));
        final Map<String, String> env = builder.environment();
        // The agent's own Claude config, so it never reads (or writes) a user's ~/.claude on this host.
        env.put("CLAUDE_CONFIG_DIR", Files.createDirectories(workspace.resolve("claude-config")).toString());
        env.put("RUMI_AGENT_CWD", cwd.toString());
        put(env, "RUMI_AGENT_MODEL", setting(config, "agent_model"));
        put(env, "RUMI_AGENT_MAX_TURNS", setting(config, "agent_max_turns"));
        put(env, "RUMI_AGENT_ALLOWED_TOOLS", setting(config, "agent_allowed_tools"));
        put(env, "ANTHROPIC_BASE_URL", setting(config, "agent_base_url"));
        // The API key is never configuration: it comes only from this process's environment (inherited).
        _builder = builder;
        startProcess();
    }

    private synchronized void startProcess() throws IOException {
        Files.write(_stderrLog, ("--- agent process starting at " + java.time.Instant.now() + System.lineSeparator()).getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        _process = _builder.start();
        _stdin = new BufferedWriter(new OutputStreamWriter(_process.getOutputStream(), StandardCharsets.UTF_8));
        TRACER.log("agent process started (pid " + _process.pid() + ")" + (_stub ? " in stub mode" : "") + "; its stderr goes to "
                   + _stderrLog, Tracer.Level.INFO);
    }

    /** Creates the stderr log's directory, moving a log past {@link #STDERR_LOG_ROLL_BYTES} aside first. */
    private static Path openStderrLog(final Path workspace) throws IOException {
        final Path log = workspace.resolve(STDERR_LOG);
        Files.createDirectories(log.getParent());
        if (Files.isRegularFile(log) && Files.size(log) > STDERR_LOG_ROLL_BYTES) {
            Files.move(log, log.resolveSibling(log.getFileName() + ".1"), StandardCopyOption.REPLACE_EXISTING);
        }
        return log;
    }

    /**
     * The last {@link #STDERR_TAIL_LINES} lines of the stderr log, for this service's own log, or a line saying why they
     * could not be read. Never throws: it runs on the way to reporting a failure.
     */
    static String stderrTail(final Path log) {
        String tail;
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(log.toFile(), "r")) {
            final long length = file.length();
            final int size = (int)Math.min(length, 64 * 1024);
            final byte[] bytes = new byte[size];
            file.seek(length - size);
            file.readFully(bytes);
            final String[] lines = new String(bytes, StandardCharsets.UTF_8).split("\\r?\\n", -1);
            final int end = lines.length > 0 && lines[lines.length - 1].isEmpty() ? lines.length - 1 : lines.length;
            final int start = Math.max(0, end - STDERR_TAIL_LINES);
            final StringBuilder text = new StringBuilder();
            text.append("last ").append(end - start).append(" lines of ").append(log).append(':');
            for (int i = start; i < end; i++) {
                text.append(System.lineSeparator()).append("    ").append(lines[i]);
            }
            tail = text.toString();
        }
        catch (Exception unreadable) {
            tail = "the agent process's stderr log " + log + " could not be read: " + unreadable;
        }
        return tail;
    }

    private synchronized Process process() {
        return _process;
    }

    @Override
    final public void run(final BindingCallback callback) throws Exception {
        boolean running = true;
        Exception failure = null;
        try {
            while (running) {
                final Process process = process();
                readUntilExit(callback, process);
                if (_closing) {
                    running = false;
                }
                else if (!mayRestart()) {
                    failure = new IllegalStateException("the agent process exited " + (MAX_RESTARTS + 1) + " times within "
                                                        + RESTART_WINDOW_MILLIS / 1000 + " s");
                    running = false;
                }
                else {
                    // Everything a held acknowledgement covered is in replicated state, and the service re-drives the turns
                    // in flight once it hears of the restart, so nothing is waiting on the dead process any more.
                    TRACER.log("the agent process exited unexpectedly (exit " + exitValue(process) + "); starting a new one. "
                               + stderrTail(_stderrLog), Tracer.Level.WARNING);
                    killFamily(process);
                    releaseHeld();
                    startProcess();
                    final AgentProcessRestarted restarted = AgentProcessRestarted.create();
                    restarted.setRestarts(_restarts.size());
                    restarted.setFailed(false);
                    callback.processInbound(restarted, 0L, 0L, 0L, null);
                }
            }
        }
        catch (Exception unexpected) {
            // A process that cannot be started again, or a message that cannot be delivered: never end silently.
            failure = unexpected;
        }
        if (failure != null && !_closing) {
            giveUp(callback, failure);
        }
    }

    /**
     * The process cannot be kept running: the service is told (it ends every turn in flight with an error and refuses
     * requests until a new agent process starts), and the binding is failed so the engine knows.
     */
    private void giveUp(final BindingCallback callback, final Exception cause) {
        TRACER.log("giving up on the agent process: " + cause + ". " + stderrTail(_stderrLog), Tracer.Level.SEVERE);
        final CountDownLatch handled = new CountDownLatch(1);
        _giveUpHandled = handled;
        if (_closing) {
            handled.countDown(); // close() ran before this latch existed, so it released the old one: do not wait
        }
        _failed = true;
        final Process process = process();
        if (process != null) {
            killFamily(process);
        }
        releaseHeld();
        try {
            final AgentProcessRestarted failed = AgentProcessRestarted.create();
            failed.setRestarts(_restarts.size());
            failed.setFailed(true);
            callback.processInbound(failed, 0L, 0L, 0L, null);
        }
        catch (Exception undeliverable) {
            TRACER.log("could not tell the service the agent process failed: " + undeliverable, Tracer.Level.SEVERE);
            handled.countDown();
        }
        // RUMI-620: failing the binding stops this primary at once. Wait for the service's answer, which Rumi sends
        // only once the transaction that ended the turns has committed, so a backup that takes over has them ended
        // and their requesters have had their error replies; otherwise it re-drives them into the same crash loop.
        boolean answered = false;
        try {
            answered = handled.await(GIVE_UP_HANDLED_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (_closing) {
            // The engine closed the connector while we waited (close() released the wait): it is stopping already,
            // so there is no binding left to fail.
            TRACER.log("the connector closed while waiting for the service to handle the agent process's failure",
                       Tracer.Level.INFO);
        }
        else {
            if (!answered) {
                TRACER.log("the service did not confirm it had handled the agent process's failure within "
                           + GIVE_UP_HANDLED_WAIT_MILLIS / 1000 + " s; failing the binding anyway", Tracer.Level.SEVERE);
            }
            callback.fail(cause);
        }
    }

    /** Kills the process and every child it was seen with, alive or already orphaned. */
    private void killFamily(final Process process) {
        process.descendants().forEach(_family::add);
        _family.forEach(ProcessHandle::destroyForcibly);
        _family.clear();
        process.destroyForcibly();
    }

    /** Delivers what the process writes until its stdout ends, which is how a process that exits shows up here. */
    private void readUntilExit(final BindingCallback callback, final Process process) throws Exception {
        try {
            final BufferedReader stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            String line = stdout.readLine();
            while (line != null) {
                noteFamily(process);
                deliver(callback, line);
                line = stdout.readLine();
            }
        }
        catch (IOException failed) {
            if (!_closing) {
                TRACER.log("reading the agent process failed: " + failed, Tracer.Level.WARNING);
            }
        }
    }

    /** Records the process's children, at most once a second, while it is alive and they are still its descendants. */
    private void noteFamily(final Process process) {
        final long now = System.currentTimeMillis();
        if (now - _familySeenMillis >= 1_000) {
            _familySeenMillis = now;
            process.descendants().forEach(_family::add);
        }
    }

    /** True while the process has been replaced fewer than {@link #MAX_RESTARTS} times within the window; records this one. */
    private boolean mayRestart() {
        final long now = System.currentTimeMillis();
        while (!_restarts.isEmpty() && now - _restarts.peekFirst() > RESTART_WINDOW_MILLIS) {
            _restarts.pollFirst();
        }
        final boolean may = _restarts.size() < MAX_RESTARTS;
        if (may) {
            _restarts.addLast(now);
        }
        return may;
    }

    private static String exitValue(final Process process) {
        String exit = "unknown";
        try {
            exit = process.waitFor(5, TimeUnit.SECONDS) ? String.valueOf(process.exitValue()) : "still running";
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return exit;
    }

    /**
     * One line from the process: a transcript append, or a JSON event, delivered as one or more messages. Anything
     * else is skipped.
     */
    private void deliver(final BindingCallback callback, final String line) throws IOException {
        JsonNode event = null;
        try {
            event = JSON.readTree(line);
        }
        catch (IOException notJson) {
            event = null;
        }
        if (event == null || !event.isObject()) {
            // A library printing to stdout must not take the agent down with it.
            TRACER.log("ignored a line from the agent process that is not an event: " + line, Tracer.Level.WARNING);
        }
        else if ("append".equals(event.path("op").asText())) {
            deliverAppend(callback, event);
        }
        else if ("peers".equals(event.path("op").asText())) {
            final AgentListPeers list = AgentListPeers.create();
            list.setSessionId(event.path("sessionId").asText());
            list.setAckId(event.path("ackId").asLong());
            callback.processInbound(list, 0L, 0L, 0L, null);
        }
        else if ("ask".equals(event.path("op").asText())) {
            final AgentAskPeer ask = AgentAskPeer.create();
            ask.setSessionId(event.path("sessionId").asText());
            ask.setTurnId(event.path("turnId").asText());
            ask.setAskId(event.path("askId").asText());
            ask.setPeer(event.path("peer").asText());
            ask.setPrompt(event.path("prompt").asText(""));
            ask.setAckId(event.path("ackId").asLong());
            callback.processInbound(ask, 0L, 0L, 0L, null);
        }
        // RUMI-642: a turn's engine tools
        else if ("engines".equals(event.path("op").asText())) {
            final AgentListEngines list = AgentListEngines.create();
            list.setSessionId(event.path("sessionId").asText());
            list.setAckId(event.path("ackId").asLong());
            callback.processInbound(list, 0L, 0L, 0L, null);
        }
        else if ("engine".equals(event.path("op").asText())) {
            final AgentDescribeEngine describe = AgentDescribeEngine.create();
            describe.setSessionId(event.path("sessionId").asText());
            describe.setEngine(event.path("engine").asText());
            describe.setAckId(event.path("ackId").asLong());
            callback.processInbound(describe, 0L, 0L, 0L, null);
        }
        else if ("engine_ask".equals(event.path("op").asText())) {
            final AgentAskEngine ask = AgentAskEngine.create();
            ask.setSessionId(event.path("sessionId").asText());
            ask.setTurnId(event.path("turnId").asText());
            ask.setAskId(event.path("askId").asText());
            ask.setEngine(event.path("engine").asText());
            ask.setMessageName(event.path("message").asText());
            ask.setJson(event.path("json").isTextual() ? event.path("json").asText() : event.path("json").isMissingNode() ? "{}" : event.path("json").toString());
            ask.setAckId(event.path("ackId").asLong());
            callback.processInbound(ask, 0L, 0L, 0L, null);
        }
        else if ("engine_send".equals(event.path("op").asText())) {
            final AgentSendEngine send = AgentSendEngine.create();
            send.setSessionId(event.path("sessionId").asText());
            send.setTurnId(event.path("turnId").asText());
            send.setEngine(event.path("engine").asText());
            send.setMessageName(event.path("message").asText());
            send.setJson(event.path("json").isTextual() ? event.path("json").asText() : event.path("json").isMissingNode() ? "{}" : event.path("json").toString());
            send.setAckId(event.path("ackId").asLong());
            callback.processInbound(send, 0L, 0L, 0L, null);
        }
        else {
            final String sessionId = event.path("sessionId").asText();
            final String turnId = event.path("turnId").asText();
            final String kind = event.path("kind").asText();
            final int seq = event.path("seq").asInt();
            final String payload = event.path("payload").asText("");
            final long ackId = event.path("ackId").asLong(0L);
            final List<String> pieces = pieces(payload);
            for (int i = 0; i < pieces.size(); i++) {
                final boolean lastPiece = i == pieces.size() - 1;
                callback.processInbound(event(sessionId, turnId, seq, lastPiece ? kind : "part", pieces.get(i), lastPiece ? ackId : 0L),
                                        0L, 0L, 0L, null);
            }
        }
    }

    /**
     * A batch of transcript entries from the process's session store: each entry, as JSON, in one or more parts. The
     * batch's last part is marked, so the service answers once the whole batch is stored. An empty batch is answered
     * at once: there is nothing to store.
     */
    private void deliverAppend(final BindingCallback callback, final JsonNode append) throws IOException {
        final String sessionId = append.path("sessionId").asText();
        final String subpath = append.path("subpath").asText("");
        final long ackId = append.path("ackId").asLong();
        final JsonNode entries = append.path("entries");
        if (entries.size() == 0) {
            write(stored(sessionId, ackId));
        }
        for (int e = 0; e < entries.size(); e++) {
            final List<String> pieces = pieces(JSON.writeValueAsString(entries.get(e)));
            for (int i = 0; i < pieces.size(); i++) {
                final boolean more = i < pieces.size() - 1;
                final AgentTranscriptAppend part = AgentTranscriptAppend.create();
                part.setSessionId(sessionId);
                part.setSubpath(subpath);
                part.setAckId(ackId);
                part.setData(pieces.get(i));
                part.setMore(more);
                part.setLast(!more && e == entries.size() - 1);
                callback.processInbound(part, 0L, 0L, 0L, null);
            }
        }
    }

    /**
     * Text cut into pieces of at most {@link #MAX_PAYLOAD_CHARS}, so each fits a Rumi string. Never empty. A cut never
     * falls inside a surrogate pair (an emoji, say): each half alone is not a character, and would not survive UTF-8.
     */
    static List<String> pieces(final String text) {
        final List<String> pieces = new ArrayList<String>();
        int start = 0;
        while (text.length() - start > MAX_PAYLOAD_CHARS) {
            int end = start + MAX_PAYLOAD_CHARS;
            if (Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            pieces.add(text.substring(start, end));
            start = end;
        }
        pieces.add(text.substring(start));
        return pieces;
    }

    private static ObjectNode stored(final String sessionId, final long ackId) {
        final ObjectNode stored = JSON.createObjectNode();
        stored.put("op", "stored");
        stored.put("sessionId", sessionId);
        stored.put("ackId", ackId);
        return stored;
    }

    @Override
    final public void processOutbound(final MessageView view, final OutboundAcknowledger acknowledger, final int flags) throws Exception {
        boolean hold = false;
        boolean release = false;
        try {
            if (view instanceof AgentProcessRestarted && view.isPossibleDuplicate()) {
                // Re-sent by a new primary for a transaction left in doubt: it answered an EARLIER give-up, so it must
                // not release a wait for this one before this one has committed (RUMI-620).
                TRACER.log("dropped a re-sent answer to an earlier give-up", Tracer.Level.INFO);
            }
            else if (view instanceof AgentProcessRestarted) {
                // RUMI-620: the service's answer to a give-up, sent once it has committed the ended turns. One that
                // reaches a connector that has not given up simply finds nothing waiting. An answer cannot belong to an
                // EARLIER give-up on this engine: a give-up ends in a failed binding, which stops the engine; only a
                // new primary sees that answer again, and there it is a possible duplicate, dropped above.
                TRACER.log("the service has handled the agent process's failure", Tracer.Level.INFO);
                _giveUpHandled.countDown();
            }
            else if (_failed) {
                // The service has been told the process failed, and refuses requests until a new one starts.
                TRACER.log("dropped " + view.getClass().getSimpleName() + ": the agent process has failed", Tracer.Level.WARNING);
            }
            else if (view instanceof AgentTurn && view.isPossibleDuplicate()) {
                // Re-sent by a new primary for a transaction left in doubt: it re-drives every turn in flight from its
                // own state, so running this one too would run the turn twice.
                TRACER.log("dropped a re-sent turn; the service re-drives turns in flight itself", Tracer.Level.INFO);
            }
            else if (view instanceof AgentTurn) {
                final AgentTurn turn = (AgentTurn)view;
                final ObjectNode request = JSON.createObjectNode();
                request.put("op", "turn");
                request.put("sessionId", turn.getSessionId());
                request.put("turnId", turn.getTurnId());
                request.put("prompt", turn.getPrompt());
                request.put("resume", turn.getResume());
                request.put("redrive", turn.getRedrive());
                addConnections(request, turn.getUserId());
                write(request);
                hold = true;
            }
            else if (view instanceof AgentTurnStop) {
                final AgentTurnStop stop = (AgentTurnStop)view;
                final ObjectNode request = JSON.createObjectNode();
                request.put("op", "stop");
                request.put("sessionId", stop.getSessionId());
                request.put("turnId", stop.getTurnId());
                write(request);
            }
            else if (view instanceof AgentStored && view.isPossibleDuplicate()) {
                // Re-sent by a new primary: it answered the old primary's process, which has gone with it.
                TRACER.log("dropped a re-sent acknowledgement meant for a previous agent process", Tracer.Level.INFO);
            }
            else if (view instanceof AgentStored) {
                final AgentStored stored = (AgentStored)view;
                final ObjectNode answer = stored(stored.getSessionId(), stored.getAckId());
                if (stored.getData() != null) {
                    answer.put("data", stored.getData());
                }
                write(answer);
                release = true;
            }
            else if (view instanceof AgentTranscriptSeed) {
                final AgentTranscriptSeed seed = (AgentTranscriptSeed)view;
                final ObjectNode request = JSON.createObjectNode();
                request.put("op", "seed");
                request.put("sessionId", seed.getSessionId());
                request.put("subpath", seed.getSubpath() == null ? "" : seed.getSubpath());
                request.put("data", seed.getData() == null ? "" : seed.getData());
                request.put("more", seed.getMore());
                write(request);
            }
            else if (view instanceof AgentPeerAnswer) {
                final AgentPeerAnswer answer = (AgentPeerAnswer)view;
                final ObjectNode request = JSON.createObjectNode();
                request.put("op", "peer");
                request.put("askId", answer.getAskId());
                request.put("kind", answer.getKind());
                request.put("status", answer.getStatus());
                request.put("payload", answer.getPayload() == null ? "" : answer.getPayload());
                write(request);
            }
            else if (view instanceof AgentProcessReady) {
                final ObjectNode request = JSON.createObjectNode();
                request.put("op", "ready");
                write(request);
            }
        }
        finally {
            if (hold) {
                synchronized (_held) {
                    _held.addLast(acknowledger);
                }
            }
            else {
                if (release) {
                    // The earlier transactions first, then this storage transaction: completion is in order.
                    releaseHeld();
                }
                acknowledger.acknowledge();
            }
        }
    }

    /** Acknowledges every held transaction, oldest first. */
    private void releaseHeld() {
        synchronized (_held) {
            while (!_held.isEmpty()) {
                _held.pollFirst().acknowledge();
            }
        }
    }

    @Override
    final public void close() throws Exception {
        _closing = true;
        _giveUpHandled.countDown(); // a give-up waiting for the service's answer stops waiting: the engine is stopping
        releaseHeld();
        final Process process = process();
        if (process != null) {
            closeStdin(); // the process exits when its stdin closes
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                TRACER.log("agent process did not exit within 10 s of stdin closing; killing it", Tracer.Level.WARNING);
                killFamily(process);
                process.waitFor(5, TimeUnit.SECONDS);
            }
            TRACER.log("agent process stopped", Tracer.Level.INFO);
        }
    }

    private synchronized void closeStdin() {
        try {
            _stdin.close();
        }
        catch (IOException alreadyGone) {
            TRACER.log("the agent process's stdin was already closed: " + alreadyGone, Tracer.Level.INFO);
        }
    }

    /** Configured, then $RUMI_AGENT_PYTHON, then the agent worker image's Python, then python3 on the PATH. */
    static String resolvePython(final String configured) {
        final String env = System.getenv("RUMI_AGENT_PYTHON");
        String python = "python3";
        if (configured != null && !configured.isEmpty()) {
            python = configured;
        }
        else if (env != null && !env.isEmpty()) {
            python = env;
        }
        else if (new File(AGENT_RUNTIME_PYTHON).canExecute()) {
            python = AGENT_RUNTIME_PYTHON;
        }
        return python;
    }

    /** Fails the bus, naming both versions, unless the host's Agent SDK is exactly {@link #AGENT_SDK_VERSION}. */
    private static void checkAgentSdk(final String python) throws Exception {
        // Output goes to a file and the wait is bounded: a Python that hangs must not hang the bus open with it.
        final File output = File.createTempFile("rumi-agent-sdk-check-", ".txt");
        try {
            final Process check = new ProcessBuilder(python, "-c", "import importlib.metadata as m; print(m.version('claude-agent-sdk'))")
                .redirectErrorStream(true).redirectOutput(output).start();
            final boolean done = check.waitFor(60, TimeUnit.SECONDS);
            if (!done) {
                check.destroyForcibly();
            }
            final String text = new String(Files.readAllBytes(output.toPath()), StandardCharsets.UTF_8).trim();
            final String installed = done && check.exitValue() == 0 ? text : null;
            if (!AGENT_SDK_VERSION.equals(installed)) {
                throw new SmaPermanentException("this agent service needs claude-agent-sdk " + AGENT_SDK_VERSION + " under " + python
                                                + ", but found " + (installed != null ? installed : !done ? "no answer within 60 s" : "none (" + text + ")")
                                                + ". Run it on an agent worker host, or install that version.");
            }
        }
        finally {
            Files.deleteIfExists(output.toPath());
        }
    }

    /**
     * Where this agent's script and prompt are in its jar: under the agent's own name, because several agents' jars
     * can share one classloader (the in-process runner, the tests), where a shared path gives every agent the first
     * jar's prompt (RUMI-671).
     */
    private static final String AGENT_RESOURCES = "/agent/{{ServiceTokenName}}/";

    /**
     * The agent process script and its system prompt ship in this service's jar; both are written to the
     * workspace on every open, so the deployed jar is always what runs.
     */
    private static Path extractScript(final Path workspace) throws IOException {
        final Path script = workspace.resolve("agent_process.py");
        extract("agent_process.py", script, true);
        extract("system_prompt.md", workspace.resolve("system_prompt.md"), false);
        return script;
    }

    private static void extract(final String name, final Path target, final boolean required) throws IOException {
        try (InputStream in = AgentConnector.class.getResourceAsStream(AGENT_RESOURCES + name)) {
            if (in != null) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            else if (required) {
                throw new IOException(AGENT_RESOURCES.substring(1) + name + " is missing from this service's jar");
            }
        }
    }

    /** Synchronized: the reader thread answers an empty append while the engine writes outbound messages. */
    private synchronized void write(final ObjectNode line) {
        try {
            _stdin.write(JSON.writeValueAsString(line));
            _stdin.newLine();
            _stdin.flush();
        }
        catch (IOException deadProcess) {
            // The process is gone; the reader thread is replacing it, and the service re-drives from state.
            TRACER.log("dropped a write to the agent process, which has exited: " + deadProcess, Tracer.Level.WARNING);
        }
    }

    private static AgentProcessEvent event(final String sessionId, final String turnId, final int seq, final String kind, final String payload,
                                           final long ackId) {
        final AgentProcessEvent message = AgentProcessEvent.create();
        message.setSessionId(sessionId);
        message.setTurnId(turnId);
        message.setSeq(seq);
        message.setKind(kind);
        message.setPayload(payload);
        message.setAckId(ackId);
        return message;
    }

    /** A descriptor setting, or null when absent or left at its "auto"/"none" default. */
    static String setting(final Properties config, final String name) {
        final String value = config.getProperty(name);
        return value == null || value.isEmpty() || "auto".equals(value) || "none".equals(value) ? null : value;
    }

    private static void put(final Map<String, String> env, final String name, final String value) {
        if (value != null && !value.isEmpty()) {
            env.put(name, value);
        }
    }

    /**
     * RUMI-644: the turn user's connections to the connectors this agent may use (its {@code connectors.txt}, written by
     * set_agent_connections), from the in-memory credentials the credential service publishes. Written only to the agent
     * process's stdin, never to a Rumi message, a log or a file. A connector the user has not connected is left out.
     */
    private static void addConnections(final ObjectNode request, final long userId) {
        final String allowed = userId > 0 ? connectorsAllowed() : null;
        java.lang.reflect.Method get = null;
        try {
            get = allowed == null ? null : Class.forName("{{AppPackageName}}.{{ServicePackageName}}.credentials.Credentials")
                .getMethod("get", long.class, String.class);
        }
        catch (ReflectiveOperationException noCredentials) {
            get = null;
        }
        if (get != null) {
            final com.fasterxml.jackson.databind.node.ArrayNode connections = request.putArray("connections");
            for (String line : allowed.split("\n")) {
                final int colon = line.indexOf(':');
                if (colon > 0 && !line.trim().startsWith("#")) {
                    final String connector = line.substring(0, colon).trim();
                    try {
                        final Object connection = get.invoke(null, Long.valueOf(userId), connector);
                        if (connection != null) {
                            final ObjectNode entry = connections.addObject();
                            entry.put("id", connector);
                            entry.put("kind", (String)connection.getClass().getField("kind").get(connection));
                            entry.put("url", (String)connection.getClass().getField("url").get(connection));
                            final ObjectNode headers = entry.putObject("headers");
                            for (java.util.Map.Entry<?, ?> header : ((java.util.Map<?, ?>)connection.getClass().getField("headers").get(connection)).entrySet()) {
                                headers.put(String.valueOf(header.getKey()), String.valueOf(header.getValue()));
                            }
                            final com.fasterxml.jackson.databind.node.ArrayNode allow = entry.putArray("allow");
                            for (String item : line.substring(colon + 1).split(",")) {
                                if (!item.trim().isEmpty()) {
                                    allow.add(item.trim());
                                }
                            }
                        }
                    }
                    catch (ReflectiveOperationException | ClassCastException unreadable) {
                        // never the connection itself in a log: only which connector could not be read
                        TRACER.log("could not read the " + connector + " connection for a turn", Tracer.Level.WARNING);
                    }
                }
            }
        }
    }

    private static String connectorsAllowed() {
        String text = null;
        try (java.io.InputStream in = AgentConnector.class.getResourceAsStream("/agent/{{ServiceTokenName}}/connectors.txt")) {
            text = in == null ? null : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        catch (java.io.IOException unreadable) {
            text = null;
        }
        return text;
    }
}
