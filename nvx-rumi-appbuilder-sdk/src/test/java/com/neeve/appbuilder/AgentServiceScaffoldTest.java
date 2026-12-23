/**
 * Copyright 2022 N5 Technologies, Inc
 *
 * This product includes software developed at N5 Technologies, Inc
 * (http://www.n5corp.com/) as well as software licenced to N5 Technologies,
 * Inc under one or more contributor license agreements. See the NOTICE
 * file distributed with this work for additional information regarding
 * copyright ownership.
 *
 * N5 Technologies licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at:
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.neeve.appbuilder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.neeve.appbuilder.ServiceBuilder.ServiceHAModel;
import com.neeve.appbuilder.ServiceBuilder.ServiceType;
import com.neeve.appbuilder.test.TestAppFactory;

/**
 * RUMI-557: what scaffolding agent services writes. Two agents in one app share ONE agents bus and the shared
 * messages, each with its own connector bus, filtered joins and container marker. (That the result builds and
 * runs is ci/verify-generated-app.sh's AgentServiceTest.)
 */
public class AgentServiceScaffoldTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** The shared agents bus's DECLARATION (each app's join of it carries the same name). */
    private static final String AGENTS_BUS = "<bus descriptor=\"${AGENT_BUS_DESCRIPTOR::${APP_BUS_DESCRIPTOR}}\" name=\"demo-agents\">";

    private Path app;
    private String config;
    private String roe;

    @Before
    public void scaffold() throws Exception {
        app = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false).scaffoldAt(tmp.getRoot().toPath());
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addAgent(app, "researcher");
        config = read("test-demo-system/conf/config.xml");
        roe = read("test-demo-roe/src/main/models/com/example/demo/roe/messages.xml");
    }

    @Test
    public void agentServicesAreRecognisedAsAgents() throws Exception {
        assertEquals(ServiceType.AGENT, AppIntrospector.resolveServiceType(app, "assistant"));
        assertEquals(ServiceType.AGENT, AppIntrospector.resolveServiceType(app, "researcher"));
    }

    @Test
    public void twoAgentsShareOneAgentsBusAndEachHasItsOwnConnectorBus() {
        assertEquals("one shared agents bus (the second agent's identical fragment is skipped)",
                     1, count(config, "<bus descriptor=\"${AGENT_BUS_DESCRIPTOR::${APP_BUS_DESCRIPTOR}}\" name=\"demo-agents\">"));
        assertEquals(1, count(config, "name=\"demo-assistant-agent\">"));
        assertEquals(1, count(config, "name=\"demo-researcher-agent\">"));
        // RUMI-642: requests and answers are request-reply; the shared bus carries only the broadcasts
        assertFalse(config.contains("<key>AGENTS/${agentName}</key>"));
        assertFalse(config.contains("<key>AGENT-REPLIES/${requester}</key>"));
        assertTrue(config.contains("<key>AGENT-BROADCAST</key>"));
    }

    @Test
    public void eachAgentJoinsTheBroadcastsAndTheTwoCanAskEachOther() {
        // Only the broadcasts are joined on the shared bus, with join="true": without it there is no subscription, and
        // no error either. Asks between agents are request-reply (RUMI-642), enabled both ways.
        final long joins = Pattern.compile("<channel(?=[^>]*\\bjoin=\"true\")(?=[^>]*\\bname=\"agent-broadcast\")[^>]*/?>")
                                  .matcher(config).results().count();
        assertEquals("each agent joins the broadcasts", 2, joins);
        assertTrue(config.contains("name=\"assistant-to-researcher\""));
        assertTrue(config.contains("name=\"researcher-to-assistant\""));
        assertTrue(config.contains("<filter>clientId=demo-assistant-1</filter>"));
        assertTrue(config.contains("<filter>clientId=demo-researcher-1</filter>"));
    }

    @Test
    public void agentContainersCarryTheAgentRuntimeMarker() {
        assertEquals("both agent container templates are marked for the agent worker image",
                     2, count(config, "<rumi.container.runtime>agent</rumi.container.runtime>"));
    }

    @Test
    public void theTestProfileGivesTheAgentsBusItsOwnLoopback() {
        assertEquals(1, count(config, "<AGENT_BUS_DESCRIPTOR>loopback://demo-agents</AGENT_BUS_DESCRIPTOR>"));
    }

    @Test
    public void theSharedAgentMessagesAreInTheRoeModelOnce() {
        for (String message : new String[] { "AgentRequest", "AgentNotification", "AgentReply", "AgentStop", "AgentBroadcast" }) {
            assertEquals(message + " once, though two agents were added", 1, count(roe, "name=\"" + message + "\""));
        }
        assertTrue("turnId, never the reserved requestId", roe.contains("name=\"turnId\"") && !roe.contains("name=\"requestId\""));
    }

    @Test
    public void aTurnRecordsItsUserAndPassesItToItsPeerAsks() throws Exception {
        // RUMI-642: the user a turn acts for comes in the AgentRequest, is recorded with the turn before it starts, and
        // every ask the turn makes carries it from state, never from the model
        assertTrue(roe, java.util.regex.Pattern.compile("name=\"AgentRequest\">(?:(?!</message>).)*name=\"userId\" type=\"Long\"",
            java.util.regex.Pattern.DOTALL).matcher(roe).find());
        final String main = read("test-demo-assistant/src/main/java/com/example/demo/assistant/Main.java");
        assertTrue(main.contains("session.setActiveUserId(request.getUserId());"));
        assertTrue(main.contains("request.setUserId(asking == null ? 0L : asking.getActiveUserId());"));
        assertTrue(read("test-demo-assistant/src/main/models/com/example/demo/assistant/state/state.xml")
            .contains("name=\"activeUserId\" type=\"Long\""));
        // and it answers through request-reply, from the ids stored with the turn
        assertTrue(main.contains("_messageSender.sendReply(session.getActiveRequestorId(), session.getActiveRequestNumber(), message);"));
        assertTrue(read("test-demo-assistant/src/main/models/com/example/demo/assistant/api.xml")
            .contains("<operation name=\"startTurn\" inMessage=\"AgentRequest\" outMessage=\"AgentReply\"/>"));
    }

    @Test
    public void theAgentShipsItsProcessScriptAndPinnedRequirements() throws Exception {
        final String requirements = read("test-demo-assistant/src/main/resources/agent/requirements.txt");
        final String connector = read("test-demo-assistant/src/main/java/com/example/demo/assistant/connector/AgentConnector.java");
        final Matcher pin = Pattern.compile("claude-agent-sdk==([0-9.]+)").matcher(requirements);
        assertTrue(pin.find());
        assertTrue("the connector checks the host for the same SDK version requirements.txt pins",
                   connector.contains("AGENT_SDK_VERSION = \"" + pin.group(1) + "\""));
        assertTrue(requirements.contains("mcp>=1.10,<2"));
        assertTrue(Files.isRegularFile(app.resolve("test-demo-assistant/src/main/resources/agent/agent_process.py")));
    }

    @Test
    public void aGiveUpFailsTheBindingOnlyOnceTheServiceHasHandledIt() throws Exception {
        // RUMI-620: failing the binding stops the primary; before the service's answer, its ended turns were not yet
        // replicated or replied to.
        final String connector = read("test-demo-assistant/src/main/java/com/example/demo/assistant/connector/AgentConnector.java");
        final String main = read("test-demo-assistant/src/main/java/com/example/demo/assistant/Main.java");
        assertTrue("the service answers the give-up through the connector",
                   main.contains("handled.setFailed(true);\n            _messageSender.sendMessageThroughBus(AGENT_PROCESS_BUS, handled);"));
        final int await = connector.indexOf("handled.await(GIVE_UP_HANDLED_WAIT_MILLIS, TimeUnit.MILLISECONDS)");
        assertTrue("the connector waits for it", await > 0);
        assertTrue("before failing the binding", connector.indexOf("callback.fail(cause);", await) > await);
        assertTrue("and the answer releases the wait", connector.contains("_giveUpHandled.countDown();"));
        // Review of #61: an answer re-sent for an earlier give-up must not release this one's wait ...
        final int duplicate = connector.indexOf("view instanceof AgentProcessRestarted && view.isPossibleDuplicate()");
        assertTrue("a re-sent answer is dropped", duplicate > 0);
        assertTrue("before an answer can release the wait", connector.indexOf("_giveUpHandled.countDown();", duplicate) > duplicate);
        // ... and a connector closed while it waits stops waiting, and fails no binding.
        final int close = connector.indexOf("final public void close()");
        assertTrue("close releases the wait", connector.indexOf("_giveUpHandled.countDown();", close) > close);
        final int latch = connector.indexOf("_giveUpHandled = handled;");
        assertTrue("a give-up that starts as the connector closes does not wait either",
                   connector.indexOf("handled.countDown(); // close() ran before this latch existed", latch) > latch);
        assertTrue("and a closing connector does not fail the binding",
                   connector.indexOf("callback.fail(cause);", await) > connector.indexOf("if (_closing) {", await));
    }

    @Test
    public void theAgentProcessStderrGoesToAFileAndItsTailIsLoggedOnFailure() throws Exception {
        // RUMI-613: on the container's console it interleaved with everything else and was lost in a daemonized run.
        final String connector = read("test-demo-assistant/src/main/java/com/example/demo/assistant/connector/AgentConnector.java");
        assertFalse("stderr is not inherited", connector.contains("Redirect.INHERIT"));
        assertTrue(connector.contains("redirectError(ProcessBuilder.Redirect.appendTo(_stderrLog.toFile()))"));
        assertTrue(connector.contains("STDERR_LOG = \"logs/agent-process.log\""));
        assertTrue("logged when a process dies", connector.contains("starting a new one. \"\n                               + stderrTail(_stderrLog)"));
        assertTrue("and when the connector gives up", connector.contains("\"giving up on the agent process: \" + cause + \". \" + stderrTail(_stderrLog)"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void anAgentCannotBeEventSourced() throws Exception {
        new ServiceBuilder.ServiceParams(app.toString(), "planner", ServiceType.AGENT, ServiceHAModel.EVENT_SOURCING, false, 1);
    }

    @Test(expected = IllegalArgumentException.class)
    public void anAgentHasExactlyOnePartition() throws Exception {
        // Every partition would join the agents channel on the same name, so each would answer every request.
        new ServiceBuilder.ServiceParams(app.toString(), "planner", ServiceType.AGENT, ServiceHAModel.STATE_REPLICATION, false, 2);
    }

    @Test
    public void bothAgentsAreLaunchedAndShutDownByTheSystemScripts() throws Exception {
        final String launch = read("test-demo-system/scripts/launch");
        final String shutdown = read("test-demo-system/scripts/shutdown");
        for (String agent : new String[] { "assistant", "researcher" }) {
            assertTrue(agent + " is launched", launch.contains("launch the demo-" + agent + "-1-1 xvm"));
            assertTrue(agent + " is shut down", shutdown.contains("demo-" + agent + "-1-1"));
        }
    }

    @Test
    public void removingAnAgentTakesItsConnectorBusAndKeepsTheSharedOne() throws Exception {
        ServiceRemover.removeService(app, "researcher", false);
        final String after = read("test-demo-system/conf/config.xml");
        assertEquals("the removed agent's connector bus, whose class is gone with its module", 0,
                     count(after, "name=\"demo-researcher-agent\""));
        assertEquals("the remaining agent's connector bus is declared once", 1,
                     count(after, "com.example.demo.assistant.connector.AgentConnector"));
        assertEquals("the other agent still uses the shared bus", 1, count(after, AGENTS_BUS));
    }

    @Test
    public void aCustomisedAgentsBusIsNotDuplicatedByTheNextAgent() throws Exception {
        final Path file = app.resolve("test-demo-system/conf/config.xml");
        Files.write(file, config.replace("<channel id=\"13\"", "<channel id=\"14\" name=\"custom\"/>\n<channel id=\"13\"")
                                .getBytes(StandardCharsets.UTF_8));
        assertTrue("the test edited the shared bus", read("test-demo-system/conf/config.xml").contains("name=\"custom\""));
        TestAppFactory.addAgent(app, "planner");
        final String after = read("test-demo-system/conf/config.xml");
        assertEquals("still one demo-agents bus, the customised one", 1, count(after, AGENTS_BUS));
        assertTrue(after.contains("name=\"custom\""));
        assertEquals(1, count(after, "<AGENT_BUS_DESCRIPTOR>"));
    }

    @Test
    public void anExistingAgentMessageWithoutTheAgentsFieldsIsRefusedBeforeAnythingIsWritten() throws Exception {
        final Path other = TestAppFactory.newApp("other").packageName("com.example.other").includeSamples(false)
                                         .scaffoldAt(tmp.newFolder().toPath());
        MessageEditor.addMessage(other, null, FieldEditor.ModelScope.ROE_MESSAGES, "AgentReply",
                                 java.util.Collections.singletonList(new com.neeve.appbuilder.model.FieldDef("text", "String",
                                                                                                             java.util.Collections.emptyMap())),
                                 false);
        try {
            TestAppFactory.addAgent(other, "assistant");
            org.junit.Assert.fail("an AgentReply without status was accepted");
        }
        catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("AgentReply") && expected.getMessage().contains("'agentName'"));
        }
        assertTrue("nothing was written", !Files.exists(other.resolve("test-other-assistant")));
    }

    private String read(final String relative) throws Exception {
        return new String(Files.readAllBytes(app.resolve(relative)), StandardCharsets.UTF_8);
    }

    private static int count(final String text, final String needle) {
        int count = 0;
        int from = text.indexOf(needle);
        while (from >= 0) {
            count++;
            from = text.indexOf(needle, from + needle.length());
        }
        return count;
    }
}
