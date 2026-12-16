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

import com.example.demo.roe.AgentRequest;
import com.example.demo.roe.AgentStop;

/**
 * RUMI-557: two generated agent services, run in process with the stub agent (no model, no API key).
 * Both agents run CLUSTERED (primary + backup). Requests go to the primaries; every result is read from the
 * BACKUPS' replicated state, which proves it was replicated (a running primary will not hand out its state).
 */
public class AgentServiceTest extends AbstractTest {

    @Test
    public void generatedAgentsRunTurnsAndFindEachOther() throws Throwable {
        System.setProperty("demo.assistant.agent.broadcastMillis", "300");
        System.setProperty("demo.researcher.agent.broadcastMillis", "300");
        final Properties env = new Properties();
        env.setProperty("nv.ddl.profiles", "test");
        env.setProperty("AGENT_STUB", "true");
        env.setProperty("SERVICE_CLUSTERING_ENABLED", "true");
        final com.neeve.aep.AepEngine a = engineOf(startApp(com.example.demo.assistant.Main.class, "demo-assistant-1", "demo-assistant-1-1", (Properties)env.clone()));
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
        assertEquals("assistant agent.", peers(rb).get("assistant").getPurpose().toLowerCase());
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

        final long[] pids = agentProcesses();
        assertEquals("one agent process per agent service: only the PRIMARIES opened their connector", 2, pids.length);
        cleanup();
        for (long pid : pids) {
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
