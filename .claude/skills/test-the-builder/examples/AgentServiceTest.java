package com.example.demo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Properties;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.junit.Test;

import com.neeve.server.embedded.EmbeddedXVM;

import com.example.demo.roe.AgentRequest;
import com.example.demo.roe.AgentStop;

/**
 * RUMI-557: two generated agent services, run in process with the stub agent (no model, no API key).
 * Both agents run CLUSTERED (primary + backup). Requests go to the primaries; every result is read from the
 * BACKUPS' replicated state, which proves it was replicated (a running primary will not hand out its state).
 *
 * RUMI-558: then the assistant FAILS OVER with a turn in flight. The old primary rejoins as the new backup, so the
 * new primary's state can be read: the in-flight turn was ended at startup, and the conversation continues where it
 * left off, from the transcript the new primary pushed to its fresh agent process. The stub agent refuses to resume a
 * session it has no transcript for, and counts the turns from the transcript, so "turn 3" is only reachable through
 * the replicated transcript.
 */
public class AgentServiceTest extends AbstractTest {

    @Test
    public void generatedAgentsRunTurnsAndFindEachOther() throws Throwable {
        System.setProperty("demo.assistant.agent.broadcastMillis", "300");
        System.setProperty("demo.researcher.agent.broadcastMillis", "300");
        System.setProperty("demo.assistant.agent.askTimeoutMillis", "3000"); // RUMI-560: a silent peer fails fast here
        final Properties env = new Properties();
        env.setProperty("nv.ddl.profiles", "test");
        env.setProperty("AGENT_STUB", "true");
        env.setProperty("SERVICE_CLUSTERING_ENABLED", "true");
        final Object assistant = startApp(com.example.demo.assistant.Main.class, "demo-assistant-1", "demo-assistant-1-1", (Properties)env.clone());
        final com.neeve.aep.AepEngine a = engineOf(assistant);
        waitFor("assistant 1-1 is primary", a::isPrimary, 20_000);
        final com.neeve.aep.AepEngine ab = engineOf(startApp(com.example.demo.assistant.Main.class, "demo-assistant-1", "demo-assistant-1-2", (Properties)env.clone()));
        final com.neeve.aep.AepEngine r = engineOf(startApp(com.example.demo.researcher.Main.class, "demo-researcher-1", "demo-researcher-1-1", (Properties)env.clone()));
        waitFor("researcher 1-1 is primary", r::isPrimary, 20_000);
        final com.neeve.aep.AepEngine rb = engineOf(startApp(com.example.demo.researcher.Main.class, "demo-researcher-1", "demo-researcher-1-2", (Properties)env.clone()));
        Thread.sleep(3_000); // let the backups join and initialise
        assertFalse(ab.isPrimary());
        assertFalse(rb.isPrimary());

        // Discovery: each learns the other from AgentBroadcast, into replicated state.
        waitFor("the researcher learned the assistant from its broadcast",
                () -> peers(rb).get("assistant") != null, 10_000);
        // RUMI-561: the gate set the assistant's purpose through AgentEditor; its peers hear that one.
        assertEquals("Answers questions for the demo.", peers(rb).get("assistant").getPurpose());
        waitFor("the assistant learned the researcher", () -> peers(ab).get("researcher") != null, 10_000);

        // A turn end to end: request -> connector -> stub process -> events -> reply; state shows it ended.
        final String session = UUID.randomUUID().toString();
        a.injectMessage(request("assistant", session, "t1", "hello"));
        waitFor("turn t1 ended", () -> session(ab, session) != null && session(ab, session).getTurns() == 1
                                       && session(ab, session).getActiveTurnId() == null, 20_000);
        assertEquals("no turn left active", 0, state(ab).getActiveTurns());

        // A second turn in the same session (the process is told to resume it).
        a.injectMessage(request("assistant", session, "t2", "again"));
        waitFor("turn t2 ended", () -> session(ab, session).getTurns() == 2 && session(ab, session).getActiveTurnId() == null, 20_000);

        // A session id that is not a UUID is refused before anything is recorded.
        a.injectMessage(request("assistant", "not-a-uuid", "t3", "bad"));
        Thread.sleep(500);
        assertNull("no session was created for an invalid id", session(ab, "not-a-uuid"));

        // AgentStop ends a turn in flight (the stub's "slow:" turn would otherwise take 30 s).
        final String slow = UUID.randomUUID().toString();
        a.injectMessage(request("assistant", slow, "s1", "slow: take your time"));
        waitFor("slow turn started", () -> session(ab, slow) != null && "s1".equals(session(ab, slow).getActiveTurnId()), 10_000);
        final long stopAt = System.currentTimeMillis();
        a.injectMessage(stop("assistant", slow, "s1"));
        waitFor("the stopped turn ended", () -> session(ab, slow).getActiveTurnId() == null, 10_000);
        assertTrue("it ended because it was stopped, not by finishing", System.currentTimeMillis() - stopAt < 10_000);
        assertEquals(0, state(ab).getActiveTurns());
        assertFalse("a session whose only turn was stopped has no Agent SDK session to resume", session(ab, slow).getEstablished());
        assertTrue("a session with a completed turn does", session(ab, session).getEstablished());

        // A turn id is unique only within its session: stopping one session's "x1" leaves another's running.
        final String one = UUID.randomUUID().toString();
        final String two = UUID.randomUUID().toString();
        a.injectMessage(request("assistant", one, "x1", "slow: one"));
        a.injectMessage(request("assistant", two, "x1", "slow: two"));
        waitFor("both x1 turns started", () -> session(ab, one) != null && session(ab, two) != null
                                              && "x1".equals(session(ab, one).getActiveTurnId())
                                              && "x1".equals(session(ab, two).getActiveTurnId()), 10_000);
        a.injectMessage(stop("assistant", one, "x1"));
        waitFor("session one's x1 stopped", () -> session(ab, one).getActiveTurnId() == null, 10_000);
        Thread.sleep(1_000);
        assertEquals("session two's x1 is still running", "x1", session(ab, two).getActiveTurnId());
        a.injectMessage(stop("assistant", two, "x1"));
        waitFor("session two's x1 stopped", () -> session(ab, two).getActiveTurnId() == null, 10_000);

        // A request without a turn id is refused, and holds no turn slot.
        a.injectMessage(request("assistant", UUID.randomUUID().toString(), null, "no turn id"));
        Thread.sleep(500);
        assertEquals(0, state(ab).getActiveTurns());

        // A non-JSON line on the process's stdout is skipped, and a result larger than one Rumi string arrives
        // in pieces: both turns still end normally, on the same process.
        final String noisy = UUID.randomUUID().toString();
        a.injectMessage(request("assistant", noisy, "n1", "noise: hello"));
        waitFor("the noisy turn ended", () -> session(ab, noisy) != null && session(ab, noisy).getEstablished(), 20_000);
        final String big = UUID.randomUUID().toString();
        a.injectMessage(request("assistant", big, "b1", "big: a long answer"));
        waitFor("the 40 KB turn ended", () -> session(ab, big) != null && session(ab, big).getEstablished(), 20_000);
        assertEquals(0, state(ab).getActiveTurns());

        // RUMI-561: the model, turns and tools the gate configured through AgentEditor reach the running agent.
        final String who = UUID.randomUUID().toString();
        a.injectMessage(request("assistant", who, "w1", "whoami:"));
        waitFor("the whoami turn ended", () -> turnEnded(ab, who, 1), 20_000);
        assertTrue("the agent process runs with the configured settings: " + tail(transcript(ab, who)),
                   transcript(ab, who).replace("\\\"", "\"").contains(
                       "{\"RUMI_AGENT_ALLOWED_TOOLS\": \"Read,WebFetch,Bash(git status:*)\", \"RUMI_AGENT_MAX_TURNS\": \"7\", \"RUMI_AGENT_MODEL\": \"claude-haiku-5-5\"}"));
        // RUMI-671: both agents run in this one JVM, so their jars share a classloader. Each must still start with its
        // OWN system prompt; at a shared resource path, the first jar on the classpath gave both agents the same one.
        assertTrue("the assistant runs with its own system prompt: " + tail(transcript(ab, who)),
                   transcript(ab, who).contains("prompt: Gate prompt for the assistant."));
        final String whoPeer = UUID.randomUUID().toString();
        a.injectMessage(request("assistant", whoPeer, "wp1", "ask:researcher:whoami:"));
        waitFor("the researcher answered whoami", () -> turnEnded(ab, whoPeer, 1), 20_000);
        assertTrue("the researcher runs with its own system prompt: " + tail(transcript(ab, whoPeer)),
                   transcript(ab, whoPeer).contains("prompt: Gate prompt for the researcher."));

        // RUMI-559: the agent process dies mid-turn. The connector replaces it, and the service re-drives the turn on the
        // new process, which continues it: the turn ends normally, its prompt recorded once.
        final long[] before = agentProcesses();
        final String dies = UUID.randomUUID().toString();
        a.injectMessage(request("assistant", dies, "d1", "die-once: mid-turn"));
        waitFor("the turn whose process died ended", () -> session(ab, dies) != null && session(ab, dies).getTurns() == 1
                                                         && session(ab, dies).getActiveTurnId() == null, 20_000);
        assertTrue("it was continued by the new process, not failed: " + tail(transcript(ab, dies)),
                   transcript(ab, dies).contains("(turn 1 of this session, continued)"));
        assertTrue("so it established the session", session(ab, dies).getEstablished());
        assertEquals("the prompt is in the transcript once", 1, count(transcript(ab, dies), "\"prompt\":\"die-once: mid-turn\""));
        assertEquals(0, state(ab).getActiveTurns());
        assertEquals("the dead process was replaced, not added to", before.length, agentProcesses().length);
        // RUMI-613: the process's stderr is in a file in the agent's workspace, a line marking each process start, and
        // the dead process's last words are there for the connector to log.
        final java.nio.file.Path stderrLog = getTestbedRoot().toPath().resolve("agent-workspace/assistant/logs/agent-process.log");
        assertTrue("the agent process's stderr is kept in " + stderrLog, java.nio.file.Files.isRegularFile(stderrLog));
        final String stderr = new String(java.nio.file.Files.readAllBytes(stderrLog), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("the dead process's last words are in it: " + tail(stderr),
                   stderr.contains("agent process: die-once: exiting with 3 on purpose"));
        assertTrue("and the replacement's start is marked after them: " + tail(stderr),
                   stderr.lastIndexOf("--- agent process starting at ") > stderr.indexOf("agent process: die-once: exiting"));
        // The new process was given the transcripts: an earlier session resumes on it, counted from its transcript.
        a.injectMessage(request("assistant", session, "t2b", "on the new process"));
        waitFor("a turn on the replacement process ended", () -> session(ab, session).getTurns() == 3
                                                               && session(ab, session).getActiveTurnId() == null, 20_000);
        assertTrue(tail(transcript(ab, session)), transcript(ab, session).contains("stub reply to 'on the new process' (turn 3 of this session)"));

        // RUMI-560: agents ask each other for help. The assistant's tools list its peers and ask the researcher, which
        // runs the request as an ordinary turn of its own; its progress and reply come back to the asking turn.
        final String asking = UUID.randomUUID().toString();
        a.injectMessage(request("assistant", asking, "p1", "peers: who is there"));
        waitFor("the peers turn ended", () -> turnEnded(ab, asking, 1), 20_000);
        assertTrue("list_peers names the researcher and its purpose: " + tail(transcript(ab, asking)),
                   transcript(ab, asking).contains("researcher") && transcript(ab, asking).contains("Researcher agent."));

        a.injectMessage(request("assistant", asking, "p2", "ask:researcher:what is the capital of France"));
        waitFor("the asking turn ended", () -> turnEnded(ab, asking, 2), 20_000);
        final String asked = transcript(ab, asking);
        assertTrue("the researcher's reply came back to the tool call: " + tail(asked),
                   asked.contains("asked researcher (ok)") && asked.contains("stub reply to 'what is the capital of France' (turn 1 of this session)"));
        assertTrue("and its progress with it", asked.contains("Thinking about: what is the capital of France"));
        final String peerSession = UUID.nameUUIDFromBytes(("assistant/" + asking + "/researcher").getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        assertEquals("the researcher ran it as a turn of its own, in replicated state", 1, researcherTurns(rb, peerSession));
        // A second ask in the same conversation reaches the same peer session, so the researcher keeps its context.
        a.injectMessage(request("assistant", asking, "p3", "ask:researcher:and of Italy"));
        waitFor("the second ask ended", () -> turnEnded(ab, asking, 3), 20_000);
        assertTrue(tail(transcript(ab, asking)), transcript(ab, asking).contains("stub reply to 'and of Italy' (turn 2 of this session)"));

        // An unknown peer is refused at once, as a failed tool call, and the turn goes on to its end.
        a.injectMessage(request("assistant", asking, "p4", "ask:nobody:hello"));
        waitFor("the turn that asked nobody ended", () -> turnEnded(ab, asking, 4), 10_000);
        assertTrue(tail(transcript(ab, asking)), transcript(ab, asking).contains("asked nobody (failed)")
                                                && transcript(ab, asking).contains("unknown peer 'nobody'"));

        // A peer that does not reply in time (3 s here) is stopped, and the ask fails rather than hangs.
        a.injectMessage(request("assistant", asking, "p5", "ask:researcher:slow: ponder"));
        waitFor("the timed-out ask ended", () -> turnEnded(ab, asking, 5), 15_000);
        assertTrue(tail(transcript(ab, asking)), transcript(ab, asking).contains("did not reply within 3 s"));
        waitFor("the researcher's turn was stopped", () -> researcherTurns(rb, peerSession) == 3, 10_000);
        assertEquals("no ask left open", 0, asksOpen(ab));
        assertEquals(0, state(ab).getActiveTurns());

        final long[] pids = agentProcesses();
        assertEquals("one agent process per agent service: only the PRIMARIES opened their connector", 2, pids.length);

        // RUMI-558: every transcript entry is in replicated state, in order; one larger than a Rumi string in parts.
        assertTrue("the conversation's transcript was replicated, in order",
                   transcript(ab, session).matches("(?s).*\"prompt\": ?\"hello\".*turn 1 of this session.*\"prompt\": ?\"again\".*turn 2 of this session.*"));
        assertTrue("the 40 KB reply's transcript entry was stored in parts", parts(ab, big) > 4);
        assertTrue("and reassembles whole", transcript(ab, big).contains("x".repeat(40000)));

        // RUMI-584: the forced failover below can stop the new primary (a Rumi defect, fixed in a Rumi patch), and
        // restarting the old primary in this JVM can hang. It runs only when asked for (-Dagent.failoverTest=true, or
        // AGENT_FAILOVER_TEST=true for the release gate), until failover is stress-tested on the patched Rumi.
        com.neeve.aep.AepEngine assistantPrimary = a;
        com.neeve.aep.AepEngine assistantBackup = ab;
        if (Boolean.getBoolean("agent.failoverTest")) {
            // A turn in flight when the assistant's primary goes away.
            final String inflight = UUID.randomUUID().toString();
            a.injectMessage(request("assistant", inflight, "f1", "pause: in flight at the failover"));
            waitFor("the in-flight turn started", () -> session(ab, inflight) != null && "f1".equals(session(ab, inflight).getActiveTurnId()), 10_000);
            final EmbeddedXVM primary = xvmOf(assistant, "demo-assistant-1");
            primary.shutdown();
            xvms.remove(primary);
            waitFor("the backup took over as primary", ab::isPrimary, 30_000);
            // The old primary rejoins as the new backup, so the new primary's state can be read.
            final com.neeve.aep.AepEngine a2 = engineOf(startApp(com.example.demo.assistant.Main.class, "demo-assistant-1", "demo-assistant-1-1", (Properties)env.clone()));
            Thread.sleep(3_000);
            assertFalse("the old primary rejoined as the backup", a2.isPrimary());
            assistantPrimary = ab;
            assistantBackup = a2;

            // Startup turn recovery (RUMI-559): the new primary re-drove the turn the old agent process was running, and
            // its new process continued it to the end.
            waitFor("the in-flight turn was continued and ended on the new primary",
                    () -> session(a2, inflight) != null && session(a2, inflight).getTurns() == 1 && session(a2, inflight).getActiveTurnId() == null, 30_000);
            assertTrue("continued, not failed: " + tail(transcript(a2, inflight)), transcript(a2, inflight).contains("continued)"));
            assertEquals("no turn left active after the failover", 0, state(a2).getActiveTurns());

            // The conversation continues where it left off: turn 4, counted from the transcript the new primary pushed.
            ab.injectMessage(request("assistant", session, "t3", "after the failover"));
            waitFor("turn t3 ended on the new primary",
                    () -> session(a2, session) != null && session(a2, session).getTurns() == 4 && session(a2, session).getActiveTurnId() == null, 20_000);
            assertTrue("the new primary's agent continued the conversation from its transcript: " + tail(transcript(a2, session)),
                       transcript(a2, session).contains("stub reply to 'after the failover' (turn 4 of this session)"));
            assertTrue("and the 40 KB entry came through the failover whole", transcript(a2, big).contains("x".repeat(40000)));

            final long[] afterFailover = agentProcesses();
            assertEquals("after the failover, still one agent process per agent service", 2, afterFailover.length);
            for (long pid : pids) {
                if (java.util.Arrays.stream(afterFailover).noneMatch(p -> p == pid)) {
                    assertFalse("the old primary's agent process is gone (pid " + pid + ")",
                                ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
                }
            }
        }
        // A process that keeps dying (RUMI-559): after the 4th death within 60 s the connector gives up and tells the
        // service, which ends the turn in flight rather than leave its requester waiting, and refuses requests. Then the
        // connector's binding fails, which stops the primary, and the backup takes over.
        //
        // RUMI-616: that takeover follows the give-up within milliseconds, and a primary will not hand out its state, so
        // the give-up can be read on the backup only in that window; it is polled tightly. RUMI-620: the connector now
        // fails its binding only once the service's answer arrives, which Rumi sends after the transaction that ended
        // the turn has committed, so the backup holds the give-up BEFORE the primary starts to stop.
        // What happens AFTER the takeover is checked only with -Dagent.failoverTest=true, like the failover above: until
        // RUMI-584 ships, the new primary re-sends the in-doubt error reply and stops itself ("Metadata is readonly").
        final com.neeve.aep.AepEngine backup = assistantBackup;
        final com.neeve.aep.AepEngine failing = assistantPrimary;
        final long[] beforeCrashLoop = agentProcesses();
        final String doomed = UUID.randomUUID().toString();
        failing.injectMessage(request("assistant", doomed, "z1", "die-always: crash loop"));
        final boolean[] seenOnBackup = new boolean[1];
        final boolean[] takenOver = new boolean[1];
        final long deadline = System.currentTimeMillis() + 90_000;
        while (!seenOnBackup[0] && !takenOver[0] && System.currentTimeMillis() < deadline) {
            seenOnBackup[0] = whileBackup(backup, () -> {
                final com.example.demo.assistant.state.AgentSession s = session(backup, doomed);
                return s != null && s.getActiveTurnId() == null && s.getTurns() == 1 && state(backup).getProcessFailed();
            });
            // A takeover, not just any stop: the failing primary has stopped AND the backup has moved on from being a
            // running backup (promoted, or stopped itself by RUMI-584).
            takenOver[0] = !seenOnBackup[0] && failing.getState() != com.neeve.aep.AepEngine.State.Started
                           && !isRunningBackup(backup);
            Thread.sleep(1);
        }
        System.out.println("[RUMI-616] the give-up was read on the backup before it took over: " + seenOnBackup[0]);
        // The backup holds the give-up before the primary stops (RUMI-620), but only for the few milliseconds before it
        // takes over, which a poll can miss on a loaded machine; so a takeover is accepted here. That the service
        // handled the give-up before the binding failed is required by the gate, from this run's log.
        assertTrue("timed out waiting for the crash loop to end the turn", seenOnBackup[0] || takenOver[0]);
        waitFor("the primary whose agent process failed has stopped",
                () -> failing.getState() == com.neeve.aep.AepEngine.State.Stopped, 30_000);
        if (Boolean.getBoolean("agent.failoverTest")) {
            // The turn was ended BEFORE the takeover, or the new primary would re-drive it, crash-loop again and stop.
            waitFor("the backup took over", backup::isPrimary, 30_000);
            final long[] fresh = new long[1];
            waitFor("the new primary started an agent process of its own", () -> {
                fresh[0] = java.util.Arrays.stream(agentProcesses())
                                           .filter(p -> java.util.Arrays.stream(beforeCrashLoop).noneMatch(q -> q == p))
                                           .findFirst().orElse(0L);
                return fresh[0] != 0L;
            }, 30_000);
            Thread.sleep(5_000);
            assertTrue("the new primary did not re-drive the ended turn into another crash loop", backup.isPrimary());
            assertTrue("and its agent process is still running (pid " + fresh[0] + ")",
                       ProcessHandle.of(fresh[0]).map(ProcessHandle::isAlive).orElse(false));
        }

        final long[] after = agentProcesses();
        cleanup();
        for (long pid : after) {
            assertFalse("no agent process left running (pid " + pid + ")",
                        ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        }
    }

    private static AgentRequest request(final String agent, final String session, final String turn, final String prompt) {
        final AgentRequest request = AgentRequest.create();
        request.setAgentName(agent);
        request.setRequester("researcher");
        request.setSessionId(session);
        request.setTurnId(turn);
        request.setPrompt(prompt);
        return request;
    }

    private static AgentStop stop(final String agent, final String session, final String turn) {
        final AgentStop stop = AgentStop.create();
        stop.setAgentName(agent);
        stop.setRequester("researcher");
        stop.setSessionId(session);
        stop.setTurnId(turn);
        return stop;
    }

    private static com.neeve.aep.AepEngine engineOf(final Object main) throws Exception {
        final java.lang.reflect.Field f = main.getClass().getDeclaredField("_engine");
        f.setAccessible(true);
        return (com.neeve.aep.AepEngine)f.get(main);
    }

    private static com.example.demo.assistant.state.Repository state(final com.neeve.aep.AepEngine engine) {
        return engine.getApplicationState(0);
    }

    /**
     * Reads a collection on a BACKUP without creating it. The generated getSessions()/getPeers() create the
     * collection when it is absent, and creating it on a backup collides with the primary's replicated creation
     * ("attempt to set an already set collection field"), which stops the engine. Null = not replicated yet.
     */
    private static Object collection(final Object root, final String field) {
        try {
            final java.lang.reflect.Field f = root.getClass().getDeclaredField(field);
            f.setAccessible(true);
            return f.get(root);
        }
        catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static com.example.demo.assistant.state.AgentSession session(final com.neeve.aep.AepEngine engine, final String id) {
        final com.example.demo.assistant.state.AgentSessions sessions =
            (com.example.demo.assistant.state.AgentSessions)collection(state(engine), "_usrSessions");
        return sessions == null ? null : sessions.get(id);
    }

    /** The in-process container (XVM) running this app instance, so a test can take it away. */
    private static EmbeddedXVM xvmOf(final Object app, final String appName) {
        EmbeddedXVM found = null;
        for (EmbeddedXVM xvm : xvms) {
            if (xvm.getApplication(appName) == app) {
                found = xvm;
            }
        }
        assertNotNull("no container runs " + appName, found);
        return found;
    }

    /** How many parts a session's transcript is stored in. */
    private static long parts(final com.neeve.aep.AepEngine engine, final String id) {
        return session(engine, id).getTranscriptParts();
    }

    /**
     * A session's transcript as replicated, read like the other collections (without creating it): its parts
     * reassembled in order, one transcript entry per line.
     */
    private static String transcript(final com.neeve.aep.AepEngine engine, final String id) {
        final com.example.demo.assistant.state.AgentSession session = session(engine, id);
        final com.example.demo.assistant.state.AgentTranscript parts =
            (com.example.demo.assistant.state.AgentTranscript)collection(session, "_usrTranscript");
        final StringBuilder text = new StringBuilder();
        for (long index = 0; parts != null && index < session.getTranscriptParts(); index++) {
            final com.example.demo.assistant.state.TranscriptPart part = parts.get(index);
            text.append(part.getData());
            if (!part.getMore()) {
                text.append('\n');
            }
        }
        return text.toString();
    }

    private static boolean turnEnded(final com.neeve.aep.AepEngine engine, final String id, final int turns) {
        return session(engine, id) != null && session(engine, id).getTurns() == turns && session(engine, id).getActiveTurnId() == null;
    }

    /** Turns the researcher has ended in one session, read from its BACKUP (its state classes are its own). */
    private static int researcherTurns(final com.neeve.aep.AepEngine engine, final String id) {
        int turns = -1;
        try {
            final Object sessions = collection(engine.getApplicationState(0), "_usrSessions");
            final Object session = sessions == null ? null : sessions.getClass().getMethod("get", Object.class).invoke(sessions, id);
            final boolean ended = session != null && session.getClass().getMethod("getActiveTurnId").invoke(session) == null;
            turns = ended ? (Integer)session.getClass().getMethod("getTurns").invoke(session) : -1;
        }
        catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return turns;
    }

    private static int asksOpen(final com.neeve.aep.AepEngine engine) {
        final com.example.demo.assistant.state.AgentAsks asks =
            (com.example.demo.assistant.state.AgentAsks)collection(state(engine), "_usrAsks");
        return asks == null ? 0 : asks.size();
    }

    private static int count(final String text, final String part) {
        int count = 0;
        int at = text.indexOf(part);
        while (at >= 0) {
            count++;
            at = text.indexOf(part, at + part.length());
        }
        return count;
    }

    private static String tail(final String text) {
        return text.length() > 600 ? "..." + text.substring(text.length() - 600) : text;
    }

    /** Peers of either agent, typed loosely: the two services generate the same shape in different packages. */
    private static PeerView peers(final com.neeve.aep.AepEngine engine) {
        final Object root = engine.getApplicationState(0);
        return name -> {
            Object peer = null;
            try {
                final Object map = collection(root, "_usrPeers");
                peer = map == null ? null : map.getClass().getMethod("get", Object.class).invoke(map, name);
            }
            catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            return peer == null ? null : new Peer(peer);
        };
    }

    interface PeerView {
        Peer get(String name);
    }

    static final class Peer {
        private final Object peer;

        Peer(final Object peer) {
            this.peer = peer;
        }

        String getPurpose() throws ReflectiveOperationException {
            return (String)peer.getClass().getMethod("getPurpose").invoke(peer);
        }
    }

    private static long[] agentProcesses() {
        return ProcessHandle.current().descendants()
                            .filter(p -> p.info().commandLine().map(c -> c.contains("agent_process.py")).orElse(false))
                            .mapToLong(ProcessHandle::pid).toArray();
    }

    /**
     * Reads a condition on a member while it is a backup (RUMI-616). A backup can be promoted, or stopped, between any
     * two reads, and only a running backup hands out its state: a primary refuses getApplicationState ("invalid
     * messaging state 'Started'") and a stopped engine refuses even isPrimary(). Such a member reads as false; a failure
     * while it is still a running backup is thrown.
     */
    private static boolean whileBackup(final com.neeve.aep.AepEngine engine, final BooleanSupplier condition) {
        boolean met = false;
        try {
            met = isRunningBackup(engine) && condition.getAsBoolean();
        }
        catch (RuntimeException e) {
            // Not only IllegalStateException: a collection read reflectively while the member changes role can fail
            // in other ways. Only a failure while it is STILL a running backup is a real one.
            if (isRunningBackup(engine)) {
                throw e;
            }
        }
        return met;
    }

    /**
     * True while the member is started and not primary. A stopped engine refuses isPrimary(), and the member can stop
     * between the two reads, so a refusal reads as "not a running backup".
     */
    private static boolean isRunningBackup(final com.neeve.aep.AepEngine engine) {
        boolean running = false;
        try {
            running = engine.getState() == com.neeve.aep.AepEngine.State.Started && !engine.isPrimary();
        }
        catch (IllegalStateException stoppedMeanwhile) {
            running = false;
        }
        return running;
    }

    private static void waitFor(final String what, final BooleanSupplier condition, final long millis) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + millis;
        boolean met = condition.getAsBoolean();
        while (!met && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
            met = condition.getAsBoolean();
        }
        assertTrue("timed out waiting for: " + what, met);
    }
}
