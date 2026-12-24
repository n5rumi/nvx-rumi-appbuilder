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

import com.neeve.appbuilder.model.ChangeSet;
import com.neeve.appbuilder.model.FieldDef;
import com.neeve.appbuilder.test.TestAppFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** RUMI-642: the engines an agent may call, and what setting them writes. */
public class EngineAccessEditorTest {
    private Path tempDir;
    private Path appRoot;
    private Path agentModule;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("engines-");
        appRoot = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false).scaffoldAt(tempDir);
        TestAppFactory.addProcessor(appRoot, "orders");
        TestAppFactory.addAgent(appRoot, "assistant");
        MessageEditor.addMessage(appRoot, "orders", FieldEditor.ModelScope.ROE_MESSAGES, "LookupOrder",
            List.of(new FieldDef("orderId", "String", Map.of())), false);
        MessageEditor.addMessage(appRoot, "orders", FieldEditor.ModelScope.ROE_MESSAGES, "OrderFound",
            List.of(new FieldDef("status", "String", Map.of())), false);
        ApiOperationEditor.addOperation(appRoot, "orders", "lookupOrder", "LookupOrder", "OrderFound", false);
        agentModule = AppIntrospector.resolveServiceModuleDir(appRoot, "assistant");
    }

    @After
    public void tearDown() throws Exception {
        TestAppFactory.deleteRecursive(tempDir);
    }

    @Test
    public void theListMarksRequestsWiringMessagesAreRefusedAndTheUserMustBeALong() throws Exception {
        EngineAccessEditor.setAllowedEngines(appRoot, "assistant", Map.of("orders", List.of("LookupOrder")), false);
        String list = Files.readString(agentModule.resolve(EngineAccessEditor.listFile("assistant")));
        assertTrue("a request names its reply, so the agent never sends it one way: " + list, list.contains("orders: LookupOrder -> OrderFound"));
        try {
            EngineAccessEditor.setAllowedEngines(appRoot, "assistant", Map.of("orders", List.of("AgentReply")), false);
            fail("App Builder's own wiring is not an engine's to be sent");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("takes no AgentReply"));
        }
        MessageEditor.addMessage(appRoot, "orders", FieldEditor.ModelScope.ROE_MESSAGES, "Audit",
            List.of(new FieldDef("userId", "String", Map.of())), false);
        JavaSourceEditor.addHandler(appRoot, "orders", "onAudit", "Audit", "System.out.println(message);", false);
        try {
            EngineAccessEditor.setAllowedEngines(appRoot, "assistant", Map.of("orders", List.of("Audit")), false);
            fail("a userId the turn's user cannot fill");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("userId of type String"));
        }
    }

    @Test
    public void aRefusedRequestReplyWritesNothing() throws Exception {
        TestAppFactory.addProcessor(appRoot, "ledger", ServiceBuilder.ServiceHAModel.STATE_REPLICATION, false, 2);
        MessageEditor.addMessage(appRoot, "ledger", FieldEditor.ModelScope.ROE_MESSAGES, "Post",
            List.of(new FieldDef("amount", "Long", Map.of())), false);
        MessageEditor.addMessage(appRoot, "ledger", FieldEditor.ModelScope.ROE_MESSAGES, "Posted",
            List.of(new FieldDef("ok", "Boolean", Map.of())), false);
        ApiOperationEditor.addOperation(appRoot, "ledger", "post", "Post", "Posted", false);
        String pom = Files.readString(agentModule.resolve("pom.xml"));
        try {
            EngineAccessEditor.setAllowedEngines(appRoot, "assistant", Map.of("ledger", List.of("Post")), false);
            fail("a partitioned engine cannot be asked");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("partitions"));
        }
        assertFalse(Files.exists(agentModule.resolve(EngineAccessEditor.listFile("assistant"))));
        assertEquals(pom, Files.readString(agentModule.resolve("pom.xml")));
    }

    @Test
    public void allowingAnEngineWritesTheListTheCopyStepsAndTheRequestReply() throws Exception {
        ChangeSet cs = EngineAccessEditor.setAllowedEngines(appRoot, "assistant", Map.of("orders", List.of("LookupOrder")), false);
        assertFalse(cs.isNoop());
        assertTrue("an engine without a purpose is warned about: " + cs.getReason(), cs.getReason().contains("no purpose"));
        // RUMI-686: the warning names the CLI command, and every file is reported once
        assertTrue(cs.getReason(), cs.getReason().contains("(CLI: rumi dev service purpose <service> --set)"));
        assertEquals("each file once: " + cs.getFilesModified(), new java.util.HashSet<>(cs.getFilesModified()).size(),
                     cs.getFilesModified().size());
        assertEquals(Map.of("orders", List.of("LookupOrder")), EngineAccessEditor.getAllowedEngines(appRoot, "assistant"));
        String pom = Files.readString(agentModule.resolve("pom.xml"));
        assertTrue(pom, pom.contains(EngineAccessEditor.POM_BEGIN));
        assertTrue(pom, pom.contains("<outputDirectory>${project.build.outputDirectory}/agent/assistant/engines/orders</outputDirectory>"));
        assertTrue(pom, pom.contains("<include>purpose.txt</include>") && pom.contains("<include>api.xml</include>"));
        assertTrue(pom, pom.contains("agent/assistant/engines/roe"));
        String cfg = Files.readString(ConnectorSupport.configPath(appRoot, AppIntrospector.loadAppParams(appRoot).getTokenMap()));
        assertTrue("the agent can ask the engine", cfg.contains("name=\"assistant-to-orders\""));
        assertTrue(EngineAccessEditor.setAllowedEngines(appRoot, "assistant", Map.of("orders", List.of("LookupOrder")), false).isNoop());

        ServicePurposeEditor.setPurpose(appRoot, "orders", "Takes orders.", false);
        EngineAccessEditor.setAllowedEngines(appRoot, "assistant", Map.of(), false);
        assertTrue(EngineAccessEditor.getAllowedEngines(appRoot, "assistant").isEmpty());
        assertFalse("no copy steps for no engines", Files.readString(agentModule.resolve("pom.xml")).contains(EngineAccessEditor.POM_BEGIN));
        cfg = Files.readString(ConnectorSupport.configPath(appRoot, AppIntrospector.loadAppParams(appRoot).getTokenMap()));
        assertFalse("the agent can no longer ask it", cfg.contains("name=\"assistant-to-orders\""));
    }

    @Test
    public void refusals() throws Exception {
        assertRefused("orders", Map.of("assistant", List.of("LookupOrder")), "not an agent service");
        TestAppFactory.addAgent(appRoot, "researcher");
        assertRefused("assistant", Map.of("researcher", List.of("AgentRequest")), "is an agent, not an engine");
        assertRefused("assistant", Map.of("orders", List.of("Nope")), "not in the shared ROE model");
        assertRefused("assistant", Map.of("orders", List.of("OrderFound")), "takes no OrderFound");
        assertRefused("assistant", Map.of("orders", List.of()), "list the messages");
        assertRefused("assistant", Map.of("ghost", List.of("LookupOrder")), "not found");
    }

    private void assertRefused(String agent, Map<String, List<String>> engines, String expected) throws Exception {
        try {
            EngineAccessEditor.setAllowedEngines(appRoot, agent, engines, false);
            fail("expected a refusal containing '" + expected + "'");
        } catch (IllegalArgumentException | IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(expected));
        }
    }
}
