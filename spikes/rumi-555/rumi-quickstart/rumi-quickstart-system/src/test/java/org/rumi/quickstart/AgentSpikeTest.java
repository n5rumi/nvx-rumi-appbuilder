package org.rumi.quickstart;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.junit.Test;

import org.rumi.quickstart.assistant.Main;
import org.rumi.quickstart.assistant.connector.Agent;
import org.rumi.quickstart.roe.AgentRequest;

/**
 * RUMI-555 spike: a stub agent turn end to end through the connector-owned process, a second turn
 * in the same session, and no orphan process after shutdown. Set -Dagent.real=true (with the
 * gateway env exported) to run one real turn instead of the stub.
 */
public class AgentSpikeTest extends AbstractTest {

    @Test
    public void agentTurnsFlowThroughTheConnectorOwnedProcess() throws Throwable {
        final boolean real = Boolean.getBoolean("agent.real");
        final Properties env = new Properties();
        env.setProperty("nv.ddl.profiles", "test");
        env.setProperty("AGENT_BRIDGE",
                        new File(getProjectBaseDirectory(), "../rumi-quickstart-assistant/src/main/python/agent_bridge.py").getCanonicalPath());
        env.setProperty("AGENT_PYTHON", System.getProperty("agent.python", "python3"));
        env.setProperty("AGENT_STUB", String.valueOf(!real));
        final Main main = startApp(Main.class, "quickstart-assistant-1", "quickstart-assistant-1-1", env);
        final long pid = Agent.lastPid;
        assertTrue("the connector started an agent process", pid > 0);

        // The Rumi session id IS the SDK session id, and the SDK wants a UUID.
        turn(main, java.util.UUID.randomUUID().toString(), "t1", "say hello", real);
        final String session = lastSession;
        turn(main, session, "t2", "and again", real);

        for (String line : Main.published) {
            System.out.println("PUBLISHED " + line);
        }
        if (!real) {
            assertTrue(Main.published.stream().anyMatch(l -> l.startsWith("reply|" + session + "|t2|ok|stub reply to 'and again' (turn 2)")));
        }

        cleanup(); // shuts the XVM down, which closes the connector
        assertFalse("close() left no orphan agent process", ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    private String lastSession;

    private void turn(final Main main, final String session, final String turnId, final String prompt, final boolean real) throws Exception {
        lastSession = session;
        final AgentRequest request = AgentRequest.create();
        request.setAgentName("assistant");
        request.setSessionId(session);
        request.setTurnId(turnId);
        request.setRequester("spike-test");
        request.setPrompt(prompt);
        main.getEngine().injectMessage(request);
        final long deadline = System.currentTimeMillis() + (real ? 180_000 : 20_000);
        while (System.currentTimeMillis() < deadline) {
            final List<String> replies = new ArrayList<String>();
            for (String line : Main.published) {
                if (line.startsWith("reply|" + session + "|" + turnId + "|")) {
                    replies.add(line);
                }
            }
            if (!replies.isEmpty()) {
                assertEquals(1, replies.size());
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("no reply for turn " + turnId + " within the deadline; published: " + Main.published);
    }
}
