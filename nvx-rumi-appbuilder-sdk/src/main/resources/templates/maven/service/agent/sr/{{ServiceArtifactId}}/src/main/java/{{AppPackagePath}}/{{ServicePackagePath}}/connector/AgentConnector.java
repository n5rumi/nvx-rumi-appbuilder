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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.neeve.sma.MessageView;
import com.neeve.sma.SmaPermanentException;
import com.neeve.sma.spi.connector.Connector;
import com.neeve.trace.Tracer;

import {{AppPackageName}}.{{ServicePackageName}}.messages.AgentProcessEvent;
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
 * <li>{@code close()} closes the process's stdin (it exits), and kills it after a grace period.</li>
 * </ul>
 * If the process dies mid-turn, or the reader fails, each active turn gets an {@code error} event, so every turn
 * still ends with a reply. A payload longer than {@link #MAX_PAYLOAD_CHARS} is split HERE, before it is put in a
 * Rumi message: the earlier pieces as kind {@code part}, the last with its own kind (a transcript entry likewise, as
 * parts with {@code more} set on all but the last). A Rumi string field holds at
 * most 32767 bytes, and a character takes up to 3 in UTF-8. Settings ride this bus's {@code connector://} descriptor ({@code agent_*} parameters, filled from
 * the config's env); {@code open(Properties)} receives them.
 */
public class AgentConnector implements Connector {
    /** The Claude Agent SDK version this service was generated for. The host must have exactly this. */
    public static final String AGENT_SDK_VERSION = "0.2.195";
    /** The agent worker image's Python (Rumi Management, RUMI-563). */
    static final String AGENT_RUNTIME_PYTHON = "/opt/rumi/agent-runtime/bin/python";

    /** Longest payload put in one message, in characters (8000 x 3 bytes fits a Rumi string). */
    static final int MAX_PAYLOAD_CHARS = 8_000;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Tracer TRACER = Tracer.get("{{AppTokenName}}.{{ServicePackageName}}.connector");

    private Process _process;
    private BufferedWriter _stdin;
    private volatile boolean _closing;
    /**
     * Turns sent to the process and not yet ended, keyed by sessionId + turnId (a turn id is unique only within its
     * session), so a dying process ends each of them.
     */
    private final Map<String, String[]> _activeTurns = new ConcurrentHashMap<String, String[]>();

    @Override
    final public void open(final Properties config) throws Exception, SmaPermanentException {
        // The engine may reopen this same instance: start clean, or a later process death would go unreported.
        _closing = false;
        _activeTurns.clear();
        final String python = resolvePython(setting(config, "agent_python"));
        final boolean stub = Boolean.parseBoolean(config.getProperty("agent_stub", "false"));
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
        // Human-readable output goes to this service's own stderr. Inherited, the pipe can never fill and block
        // the process mid-turn.
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        final Map<String, String> env = builder.environment();
        // The agent's own Claude config, so it never reads (or writes) a user's ~/.claude on this host.
        env.put("CLAUDE_CONFIG_DIR", Files.createDirectories(workspace.resolve("claude-config")).toString());
        env.put("RUMI_AGENT_CWD", cwd.toString());
        put(env, "RUMI_AGENT_MODEL", setting(config, "agent_model"));
        put(env, "RUMI_AGENT_MAX_TURNS", setting(config, "agent_max_turns"));
        put(env, "RUMI_AGENT_ALLOWED_TOOLS", setting(config, "agent_allowed_tools"));
        put(env, "ANTHROPIC_BASE_URL", setting(config, "agent_base_url"));
        // The API key is never configuration: it comes only from this process's environment (inherited).
        _process = builder.start();
        _stdin = new BufferedWriter(new OutputStreamWriter(_process.getOutputStream(), StandardCharsets.UTF_8));
        TRACER.log("agent process started (pid " + _process.pid() + ")" + (stub ? " in stub mode" : ""), Tracer.Level.INFO);
    }

    @Override
    final public void run(final BindingCallback callback) throws Exception {
        final BufferedReader stdout = new BufferedReader(new InputStreamReader(_process.getInputStream(), StandardCharsets.UTF_8));
        try {
            String line = stdout.readLine();
            while (line != null) {
                deliver(callback, line);
                line = stdout.readLine();
            }
        }
        finally {
            if (!_closing) {
                // The process exited, or reading it failed: every turn still in flight ends with an error reply
                // rather than silence, and the binding is failed so the engine knows.
                for (String[] turn : _activeTurns.values()) {
                    callback.processInbound(event(turn[0], turn[1], 0, "error", "the agent process exited during this turn"),
                                            0L, 0L, 0L, null);
                }
                _activeTurns.clear();
                callback.fail(new IllegalStateException("the agent process exited unexpectedly"));
            }
        }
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
        else {
            final String sessionId = event.path("sessionId").asText();
            final String turnId = event.path("turnId").asText();
            final String kind = event.path("kind").asText();
            final int seq = event.path("seq").asInt();
            final String payload = event.path("payload").asText("");
            if ("result".equals(kind) || "error".equals(kind) || "stopped".equals(kind)) {
                _activeTurns.remove(key(sessionId, turnId));
            }
            final List<String> pieces = pieces(payload);
            for (int i = 0; i < pieces.size(); i++) {
                final boolean lastPiece = i == pieces.size() - 1;
                callback.processInbound(event(sessionId, turnId, seq, lastPiece ? kind : "part", pieces.get(i)), 0L, 0L, 0L, null);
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
        final long appendId = append.path("appendId").asLong();
        final JsonNode entries = append.path("entries");
        if (entries.size() == 0) {
            write(stored(sessionId, appendId));
        }
        for (int e = 0; e < entries.size(); e++) {
            final List<String> pieces = pieces(JSON.writeValueAsString(entries.get(e)));
            for (int i = 0; i < pieces.size(); i++) {
                final boolean more = i < pieces.size() - 1;
                final AgentTranscriptAppend part = AgentTranscriptAppend.create();
                part.setSessionId(sessionId);
                part.setSubpath(subpath);
                part.setAppendId(appendId);
                part.setData(pieces.get(i));
                part.setMore(more);
                part.setLast(!more && e == entries.size() - 1);
                callback.processInbound(part, 0L, 0L, 0L, null);
            }
        }
    }

    /** Text cut into pieces of at most {@link #MAX_PAYLOAD_CHARS}, so each fits a Rumi string. Never empty. */
    static List<String> pieces(final String text) {
        final List<String> pieces = new ArrayList<String>();
        int start = 0;
        while (text.length() - start > MAX_PAYLOAD_CHARS) {
            pieces.add(text.substring(start, start + MAX_PAYLOAD_CHARS));
            start += MAX_PAYLOAD_CHARS;
        }
        pieces.add(text.substring(start));
        return pieces;
    }

    private static ObjectNode stored(final String sessionId, final long appendId) {
        final ObjectNode stored = JSON.createObjectNode();
        stored.put("op", "stored");
        stored.put("sessionId", sessionId);
        stored.put("appendId", appendId);
        return stored;
    }

    private static String key(final String sessionId, final String turnId) {
        return sessionId + "\0" + turnId;
    }

    @Override
    final public void processOutbound(final MessageView view, final OutboundAcknowledger acknowledger, final int flags) throws Exception {
        try {
            if (view instanceof AgentTurn) {
                final AgentTurn turn = (AgentTurn)view;
                final ObjectNode request = JSON.createObjectNode();
                request.put("op", "turn");
                request.put("sessionId", turn.getSessionId());
                request.put("turnId", turn.getTurnId());
                request.put("prompt", turn.getPrompt());
                request.put("resume", turn.getResume());
                _activeTurns.put(key(turn.getSessionId(), turn.getTurnId()), new String[] { turn.getSessionId(), turn.getTurnId() });
                write(request);
            }
            else if (view instanceof AgentTurnStop) {
                final AgentTurnStop stop = (AgentTurnStop)view;
                final ObjectNode request = JSON.createObjectNode();
                request.put("op", "stop");
                request.put("sessionId", stop.getSessionId());
                request.put("turnId", stop.getTurnId());
                write(request);
            }
            else if (view instanceof AgentStored) {
                final AgentStored stored = (AgentStored)view;
                write(stored(stored.getSessionId(), stored.getAppendId()));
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
        }
        finally {
            acknowledger.acknowledge();
        }
    }

    @Override
    final public void close() throws Exception {
        _closing = true;
        if (_process != null) {
            _stdin.close(); // the process exits when its stdin closes
            if (!_process.waitFor(10, TimeUnit.SECONDS)) {
                TRACER.log("agent process did not exit within 10 s of stdin closing; killing it", Tracer.Level.WARNING);
                _process.descendants().forEach(ProcessHandle::destroyForcibly);
                _process.destroyForcibly();
                _process.waitFor(5, TimeUnit.SECONDS);
            }
            TRACER.log("agent process stopped", Tracer.Level.INFO);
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
        try (InputStream in = AgentConnector.class.getResourceAsStream("/agent/" + name)) {
            if (in != null) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            else if (required) {
                throw new IOException("agent/" + name + " is missing from this service's jar");
            }
        }
    }

    /** Synchronized: the reader thread answers an empty append while the engine writes outbound messages. */
    private synchronized void write(final ObjectNode line) throws IOException {
        _stdin.write(JSON.writeValueAsString(line));
        _stdin.newLine();
        _stdin.flush();
    }

    private static AgentProcessEvent event(final String sessionId, final String turnId, final int seq, final String kind, final String payload) {
        final AgentProcessEvent message = AgentProcessEvent.create();
        message.setSessionId(sessionId);
        message.setTurnId(turnId);
        message.setSeq(seq);
        message.setKind(kind);
        message.setPayload(payload);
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
}
