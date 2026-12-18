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

import com.neeve.appbuilder.test.TestAppFactory;

/**
 * RUMI-591: every service in an app that has an agent joins the agents' bus, with no operation of its own (Girish,
 * 2026-12-18). Adding the first agent joins the services already there; a service added later joins when created;
 * removing the last agent takes the joins out, leaving the calling code.
 */
public class AgentCallersTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path app;
    private Path config;

    @Before
    public void scaffold() throws Exception {
        app = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false).scaffoldAt(tmp.getRoot().toPath());
        config = app.resolve("test-demo-system/conf/config.xml");
    }

    @Test
    public void anAppWithoutAnAgentJoinsNothing() throws Exception {
        TestAppFactory.addProcessor(app, "orders");
        assertFalse(read(config).contains("demo-agents"));
        assertFalse(Files.exists(helper("orders")));
    }

    @Test
    public void theFirstAgentJoinsEveryServiceAlreadyThere() throws Exception {
        TestAppFactory.addProcessor(app, "orders");
        TestAppFactory.addWebservice(app, "gateway");
        TestAppFactory.addDriver(app, "feeder");
        TestAppFactory.addConnector(app, "sink");
        TestAppFactory.addAgent(app, "assistant");
        for (String service : new String[] { "orders", "gateway", "feeder", "sink" }) {
            assertJoined(service);
        }
        // The webservice's REST code calls through the engine: it also forwards what AgentCalls.ask injects.
        assertTrue(read(main("gateway")).contains("public void onAgentRequest("));
        assertFalse(read(main("orders")).contains("public void onAgentRequest("));
        // The agent keeps its own join (requests addressed to it, and broadcasts), not a caller's.
        assertEquals(1, count(read(config), "<filter>agentName=assistant</filter>"));
        assertFalse(Files.exists(helper("assistant")));
    }

    @Test
    public void aServiceAddedLaterJoinsAndASecondAgentChangesNothing() throws Exception {
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addProcessor(app, "orders");
        assertJoined("orders");
        final String configBefore = read(config);
        final String mainBefore = read(main("orders"));
        TestAppFactory.addAgent(app, "researcher");
        assertEquals("one join per service, whatever the number of agents", 1,
                     count(read(config), "<filter>requester=orders</filter>"));
        assertEquals(mainBefore, read(main("orders")));
        assertTrue(read(config).length() > configBefore.length());
    }

    @Test
    public void removingTheLastAgentTakesTheJoinsOutAndLeavesTheCode() throws Exception {
        TestAppFactory.addProcessor(app, "orders");
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addAgent(app, "researcher");
        ServiceRemover.removeService(app, "assistant", false);
        assertJoined("orders");
        ServiceRemover.removeService(app, "researcher", false);
        assertFalse("no agent left, so no join", read(config).contains("<filter>requester=orders</filter>"));
        assertTrue("the calling code is the developer's now, and still compiles", Files.exists(helper("orders")));
        // An agent added again rejoins, without writing a second set of handlers.
        TestAppFactory.addAgent(app, "assistant");
        assertJoined("orders");
    }

    @Test
    public void anAgentIsRefusedBeforeAnythingIsWrittenWhenAServiceCannotBeJoined() throws Exception {
        TestAppFactory.addProcessor(app, "orders");
        Files.writeString(main("orders"), read(main("orders")) + "\n this is not java {", StandardCharsets.UTF_8);
        try {
            TestAppFactory.addAgent(app, "assistant");
            org.junit.Assert.fail("expected the agent to be refused");
        }
        catch (IllegalStateException refused) {
            assertTrue(refused.getMessage(), refused.getMessage().contains("'orders'"));
        }
        assertFalse("nothing scaffolded", Files.exists(app.resolve("test-demo-assistant")));
        assertFalse(read(config).contains("demo-agents"));
    }

    @Test
    public void aHandWrittenJoinAndHandlerAreKeptAndCompleted() throws Exception {
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addProcessor(app, "orders");
        // As someone wiring it by hand might have: a reply handler under another name, and a join that only receives.
        ServiceRemover.removeService(app, "assistant", false);
        Files.writeString(main("orders"), read(main("orders")).replace("public void onAgentReply(", "public void handleReply("),
                          StandardCharsets.UTF_8);
        Files.writeString(config, read(config).replace("<channel join=\"true\" name=\"agent-replies\">",
                          "<channel name=\"agent-replies\" join=\"true\">"), StandardCharsets.UTF_8);
        final String handWritten = "<bus name=\"demo-agents\"><channels><channel join=\"true\" name=\"agent-replies\">"
                                   + "<filter>requester=orders</filter></channel></channels></bus>";
        Files.writeString(config, read(config).replace("<bus name=\"demo-orders\"/>", "<bus name=\"demo-orders\"/>" + handWritten),
                          StandardCharsets.UTF_8);
        TestAppFactory.addAgent(app, "assistant");
        final String main = read(main("orders"));
        assertTrue(main.contains("public void handleReply("));
        assertFalse("no second handler for AgentReply", main.contains("public void onAgentReply("));
        assertEquals("the hand-written join is kept, not duplicated", 1, count(read(config), "<filter>requester=orders</filter>"));
        assertTrue("and can now send", read(config).contains("<channel join=\"false\" name=\"agents\"/>"));
    }

    @Test
    public void aServiceAddedToAnAppWhoseAgentPredatesTheTimeoutMessageStillCompiles() throws Exception {
        TestAppFactory.addAgent(app, "assistant");
        final Path roe = AppIntrospector.resolveRoeMessagesXmlFile(app);
        final String withoutTimeout = read(roe).replaceAll("(?s)\\s*<message id=\"\\d+\" name=\"AgentCallTimeout\">.*?</message>", "");
        assertFalse(withoutTimeout.contains("AgentCallTimeout"));
        Files.writeString(roe, withoutTimeout, StandardCharsets.UTF_8);
        TestAppFactory.addProcessor(app, "orders");
        assertTrue("the generated AgentCalls uses it, so it is added back", read(roe).contains("\"AgentCallTimeout\""));
    }

    @Test
    public void addingAServiceReportsWhatItChangedInTheOthers() throws Exception {
        // RUMI-594: the joins edit services the caller did not name; the add says which files.
        final ServiceBuilder first = new ServiceBuilder().createService(params("orders", ServiceBuilder.ServiceType.PROCESSOR));
        assertTrue("nothing else to change in an app without an agent", first.getOtherServicesChanged().isNoop());
        TestAppFactory.addWebservice(app, "gateway");

        final ServiceBuilder agent = new ServiceBuilder().createService(params("assistant", ServiceBuilder.ServiceType.AGENT));
        final com.neeve.appbuilder.model.ChangeSet others = agent.getOtherServicesChanged();
        assertFalse(others.isNoop());
        assertTrue(others.getReason(), others.getReason().contains("assistant"));
        for (String service : new String[] { "orders", "gateway" }) {
            assertTrue(service + "'s AgentCalls is reported created: " + others.getFilesCreated(), others.getFilesCreated().contains(helper(service)));
            assertTrue(service + "'s Main.java is reported modified: " + others.getFilesModified(), others.getFilesModified().contains(main(service)));
        }
        assertTrue(others.getFilesModified().contains(config));
        assertEquals("each file once", new java.util.HashSet<Path>(others.getFilesModified()).size(), others.getFilesModified().size());
        for (Path p : others.getFilesCreated()) {
            assertTrue("absolute, printable as-is: " + p, p.isAbsolute());
        }
        assertFalse("the agent's own files are not the others'", others.getFilesModified().stream().anyMatch(p -> p.toString().contains("assistant")));

        // A service added after the agent changes only itself; a second agent changes no one.
        assertTrue(new ServiceBuilder().createService(params("feeder", ServiceBuilder.ServiceType.DRIVER)).getOtherServicesChanged().isNoop());
        assertTrue(new ServiceBuilder().createService(params("researcher", ServiceBuilder.ServiceType.AGENT)).getOtherServicesChanged().isNoop());
    }

    private ServiceBuilder.ServiceParams params(String name, ServiceBuilder.ServiceType type) throws Exception {
        return new ServiceBuilder.ServiceParams(app.toString(), name, type,
            type == ServiceBuilder.ServiceType.DRIVER ? null : ServiceBuilder.ServiceHAModel.STATE_REPLICATION, false, 1);
    }

    private void assertJoined(String service) throws Exception {
        final String xml = read(config);
        assertEquals(service + " joins agent-replies addressed to it, once", 1, count(xml, "<filter>requester=" + service + "</filter>"));
        // It must LIST the agents channel to send on it (an app may use only the channels it lists), unjoined.
        assertTrue(service + " lists the agents channel unjoined",
                   Pattern.compile("<channel join=\"false\" name=\"agents\"/>\\s*<channel join=\"true\" name=\"agent-replies\">\\s*<filter>requester="
                                   + Pattern.quote(service) + "</filter>").matcher(xml).find());
        final String helper = read(helper(service));
        assertTrue(helper.contains(AgentCallers.MARKER));
        assertTrue(helper.contains("public static final String REQUESTER = \"" + service + "\";"));
        assertFalse("no token left unrendered", helper.contains("{{"));
        final String main = read(main(service));
        for (String handler : new String[] { "onAgentNotification(", "onAgentReply(", "onAgentCallTimeout(" }) {
            assertEquals(service + " has one " + handler, 1, count(main, "public void " + handler));
        }
        assertTrue(main.contains("import com.example.demo." + TokenUtils.toPackagePath(service) + ".agents.AgentCalls;"));
        // A bare driver or connector Main had no handler, so nothing imported the annotation the handlers use.
        assertTrue(service + " imports EventHandler", main.contains("import com.neeve.aep.annotations.EventHandler;"));
    }

    private Path main(String service) throws Exception {
        return AppIntrospector.resolveMainJavaFile(app, service);
    }

    private Path helper(String service) throws Exception {
        return main(service).getParent().resolve("agents").resolve("AgentCalls.java");
    }

    private static String read(Path file) throws Exception {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static int count(String text, String what) {
        final Matcher m = Pattern.compile(Pattern.quote(what)).matcher(text);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }
}
