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
import static org.junit.Assert.fail;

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
            assertJoined(service, "assistant");
        }
        // The webservice's REST code calls through the engine: it also forwards what AgentCalls.ask injects.
        assertTrue(read(main("gateway")).contains("public void onAgentRequest("));
        assertFalse(read(main("orders")).contains("public void onAgentRequest("));
        // The agent answers on request-reply (its startTurn operation) and keeps only the broadcasts' join; it gets no
        // calling helper of its own.
        assertTrue(read(AppIntrospector.resolveApiXmlFile(app, "assistant")).contains("name=\"startTurn\""));
        assertFalse(read(config).contains("agent-replies"));
        assertFalse(Files.exists(helper("assistant")));
    }

    @Test
    public void aServiceAddedLaterIsEnabledAndASecondAgentIsEnabledForEveryone() throws Exception {
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addProcessor(app, "orders");
        assertJoined("orders", "assistant");
        final String mainBefore = read(main("orders"));
        TestAppFactory.addAgent(app, "researcher");
        assertJoined("orders", "researcher");
        assertEquals("one replies bus and one replies filter per service, whatever the number of agents", 1,
                     count(read(config), "<filter>clientId=demo-orders-1</filter>"));
        assertEquals("the second agent adds no handler: AgentReply and the timeout are handled already", mainBefore, read(main("orders")));
        // the two agents can ask each other
        assertTrue(read(config).contains("name=\"assistant-to-researcher\""));
        assertTrue(read(config).contains("name=\"researcher-to-assistant\""));
    }

    @Test
    public void removingTheLastAgentTakesTheJoinsOutAndLeavesTheCode() throws Exception {
        TestAppFactory.addProcessor(app, "orders");
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addAgent(app, "researcher");
        ServiceRemover.removeService(app, "assistant", false);
        assertFalse("removing an agent disables its callers", read(config).contains("orders-to-assistant"));
        assertJoined("orders", "researcher");
        ServiceRemover.removeService(app, "researcher", false);
        assertFalse("no agent left, so nothing to call", read(config).contains("orders-to-"));
        assertFalse(read(config).contains("orders-replies"));
        assertTrue("the calling code is the developer's now, and still compiles", Files.exists(helper("orders")));
        // An agent added again is enabled again, without writing a second set of handlers.
        TestAppFactory.addAgent(app, "assistant");
        assertJoined("orders", "assistant");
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
    public void aHandWrittenReplyHandlerIsKept() throws Exception {
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addProcessor(app, "orders");
        // As someone writing it by hand might have: the reply handler under another name.
        ServiceRemover.removeService(app, "assistant", false);
        Files.writeString(main("orders"), read(main("orders")).replace("public void onAgentReply(", "public void handleReply("),
                          StandardCharsets.UTF_8);
        TestAppFactory.addAgent(app, "assistant");
        final String main = read(main("orders"));
        assertTrue(main.contains("public void handleReply("));
        assertFalse("no second handler for AgentReply", main.contains("public void onAgentReply("));
        assertJoined("orders", "assistant", false);
    }

    @Test
    public void aPartitionedServiceIsLeftOutRatherThanStoppingTheAgentHalfway() throws Exception {
        TestAppFactory.addProcessor(app, "ledger", ServiceBuilder.ServiceHAModel.STATE_REPLICATION, false, 2);
        TestAppFactory.addProcessor(app, "orders");
        final ServiceBuilder builder = new ServiceBuilder().createService(params("assistant", ServiceBuilder.ServiceType.AGENT));
        assertJoined("orders", "assistant");
        assertFalse("the partitioned service is not enabled", read(config).contains("name=\"ledger-to-assistant\""));
        assertFalse(Files.exists(main("ledger").getParent().resolve("agents/AgentCalls.java")));
        assertTrue(builder.getOtherServicesChanged().getReason(), builder.getOtherServicesChanged().getReason().contains("several partitions"));
        // and a partitioned service added later is created, calling no agent, and the report says why
        final ServiceBuilder journal = new ServiceBuilder().createService(params("journal", ServiceBuilder.ServiceType.PROCESSOR, 2));
        assertFalse(read(config).contains("name=\"journal-to-assistant\""));
        assertTrue(journal.getOtherServicesChanged().isNoop());
        assertTrue(journal.getOtherServicesChanged().getReason(), journal.getOtherServicesChanged().getReason().contains("several partitions"));
    }

    @Test
    public void anAgentWhoseOnlyOtherServicesArePartitionedSaysSoThoughNothingChanged() throws Exception {
        TestAppFactory.addProcessor(app, "ledger", ServiceBuilder.ServiceHAModel.STATE_REPLICATION, false, 2);
        final ServiceBuilder builder = new ServiceBuilder().createService(params("assistant", ServiceBuilder.ServiceType.AGENT));
        assertTrue(builder.getOtherServicesChanged().isNoop());
        assertTrue(builder.getOtherServicesChanged().getReason(), builder.getOtherServicesChanged().getReason().contains("Left out: service 'ledger'"));
    }

    @Test
    public void anAgentFromAnEarlierReleaseIsLeftOutAndTheUserFieldIsAdded() throws Exception {
        TestAppFactory.addAgent(app, "assistant");
        // as 1.0.35 made it: no startTurn operation, and an AgentRequest without userId
        Files.delete(AppIntrospector.resolveApiXmlFile(app, "assistant"));
        final Path roe = AppIntrospector.resolveRoeMessagesXmlFile(app);
        Files.writeString(roe, read(roe).replaceAll("\\s*<field [^>]*name=\"userId\"[^>]*/>", ""), StandardCharsets.UTF_8);
        assertFalse(read(roe).contains("\"userId\""));
        final ServiceBuilder builder = new ServiceBuilder().createService(params("orders", ServiceBuilder.ServiceType.PROCESSOR));
        assertTrue("the shared message gets the field the new AgentCalls uses", read(roe).contains("\"userId\""));
        assertFalse("an old agent cannot be called with request-reply", read(config).contains("name=\"orders-to-assistant\""));
        assertFalse(Files.exists(main("orders").getParent().resolve("agents/AgentCalls.java")));
        assertTrue(builder.getOtherServicesChanged().getReason(), builder.getOtherServicesChanged().getReason().contains("earlier App Builder"));
    }

    @Test
    public void aPairingRequestReplyRefusesStopsTheAgentBeforeAnyServiceIsChanged() throws Exception {
        TestAppFactory.addProcessor(app, "orders");
        TestAppFactory.addProcessor(app, "payments");
        // payments has its own requests/RequestReply.java, which App Builder will not overwrite
        final Path own = main("payments").getParent().resolve("requests/RequestReply.java");
        Files.createDirectories(own.getParent());
        Files.writeString(own, "package x;\nclass RequestReply {}\n", StandardCharsets.UTF_8);
        final String ordersMain = read(main("orders"));
        final String paymentsMain = read(main("payments"));
        final String before = read(config);
        try {
            TestAppFactory.addAgent(app, "assistant");
            fail("payments cannot be enabled");
        }
        catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("RequestReply.java"));
        }
        assertEquals("no service was changed", ordersMain, read(main("orders")));
        assertEquals(paymentsMain, read(main("payments")));
        assertFalse(read(config).contains("-to-assistant"));
        assertFalse(Files.exists(main("orders").getParent().resolve("agents/AgentCalls.java")));
    }

    @Test
    public void anAgentsOwnRequestsStillReachRequestReply() throws Exception {
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addProcessor(app, "orders");
        MessageEditor.addMessage(app, "orders", FieldEditor.ModelScope.ROE_MESSAGES, "Lookup",
            java.util.List.of(new com.neeve.appbuilder.model.FieldDef("id", "String", java.util.Map.of())), false);
        MessageEditor.addMessage(app, "orders", FieldEditor.ModelScope.ROE_MESSAGES, "Found",
            java.util.List.of(new com.neeve.appbuilder.model.FieldDef("ok", "Boolean", java.util.Map.of())), false);
        ApiOperationEditor.addOperation(app, "orders", "lookup", "Lookup", "Found", false);
        RequestReplyEditor.enableRequestReplyWith(app, "assistant", "orders", false);
        final String main = read(main("assistant"));
        assertTrue("an engine ask's reply goes to the turn, any other to RequestReply: " + main,
                   main.contains("if (!answerEngineReply(message, repository) && RequestReply.of(_engine, _messageSender).onReply(message.getRequestId()))"));
    }

    @Test
    public void aDryRunOfRemovingAnAgentIsNotRefusedForItsOwnCallers() throws Exception {
        TestAppFactory.addProcessor(app, "orders");
        TestAppFactory.addAgent(app, "assistant");
        final String before = read(config);
        final com.neeve.appbuilder.model.ChangeSet cs = ServiceRemover.removeService(app, "assistant", true);
        assertFalse(cs.isApplied());
        assertTrue("the callers' disabling is in the plan: " + cs.getFilesModified(), cs.getFilesModified().stream().anyMatch(p -> p.endsWith("config.xml")));
        assertEquals("a dry run writes nothing", before, read(config));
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

        // A service added after the agent changes no other service's module, but the shared config.xml gains its buses to
        // the agent, and that is reported (RUMI-691); a second agent changes every service, which can then call it.
        final com.neeve.appbuilder.model.ChangeSet feeder =
            new ServiceBuilder().createService(params("feeder", ServiceBuilder.ServiceType.DRIVER)).getOtherServicesChanged();
        assertFalse(feeder.getReason(), feeder.isNoop());
        assertTrue(feeder.getReason(), feeder.getReason().contains("feeder was enabled for request-reply with every agent"));
        assertEquals("only the shared config.xml: " + feeder.getFilesModified(), java.util.List.of(config.toAbsolutePath().normalize()),
                     feeder.getFilesModified().stream().map(p -> p.toAbsolutePath().normalize()).collect(java.util.stream.Collectors.toList()));
        assertFalse(new ServiceBuilder().createService(params("researcher", ServiceBuilder.ServiceType.AGENT)).getOtherServicesChanged().isNoop());
    }

    private ServiceBuilder.ServiceParams params(String name, ServiceBuilder.ServiceType type) throws Exception {
        return params(name, type, 1);
    }

    private ServiceBuilder.ServiceParams params(String name, ServiceBuilder.ServiceType type, int partitions) throws Exception {
        return new ServiceBuilder.ServiceParams(app.toString(), name, type,
            type == ServiceBuilder.ServiceType.DRIVER ? null : ServiceBuilder.ServiceHAModel.STATE_REPLICATION, false, partitions);
    }

    private void assertJoined(String service, String agent) throws Exception {
        assertJoined(service, agent, true);
    }

    /** {@code service} is enabled for request-reply with {@code agent} (RUMI-642), and has the calling helper. */
    private void assertJoined(String service, String agent, boolean generatedReplyHandler) throws Exception {
        final String xml = read(config);
        assertTrue(service + " has its bus to " + agent, xml.contains("name=\"" + service + "-to-" + agent + "\""));
        assertTrue(service + "'s requests go to the agent's ENGINE", xml.contains("<key>demo-" + agent + "-1</key>"));
        assertEquals(service + " joins its replies once", 1, count(xml, "<filter>clientId=demo-" + service + "-1</filter>"));
        final String helper = read(helper(service));
        assertTrue(helper.contains(AgentCallers.MARKER));
        assertTrue(helper.contains("public static final String REQUESTER = \"" + service + "\";"));
        assertTrue(helper.contains("sendMessage(REQUESTER + \"-to-\" + agent, \"requests\", message)"));
        assertFalse("no token left unrendered", helper.contains("{{"));
        final String main = read(main(service));
        for (String handler : generatedReplyHandler
                ? new String[] { "onAgentNotification(", "onAgentReply(", "onAgentCallTimeout(" }
                : new String[] { "onAgentNotification(", "onAgentCallTimeout(" }) {
            assertEquals(service + " has one " + handler, 1, count(main, "public void " + handler));
        }
        assertTrue(main.contains("import com.example.demo." + TokenUtils.toPackagePath(service) + ".agents.AgentCalls;"));
        if (generatedReplyHandler) {
            // the agent's reply must reach AgentCalls, which completes the waiting call: enabling request-reply first
            // gave AgentReply to the generic RequestReply handler and every webservice ask timed out (the gate caught it)
            assertTrue(service + "'s onAgentReply hands the reply to AgentCalls: " + main,
                       main.contains("AgentCalls.of(_engine, _messageSender).onReply(message)"));
        }
        // A bare driver or connector Main had no handler, so nothing imported the annotation the handlers use.
        assertTrue(service + " imports EventHandler", main.contains("import com.neeve.aep.annotations.EventHandler;"));
        assertTrue(service + "'s buses connect on their own on loopback", main.contains(RequestReplyEditor.BUSES_MARKER));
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
