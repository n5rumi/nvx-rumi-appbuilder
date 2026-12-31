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
import java.util.Arrays;
import java.util.List;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.neeve.appbuilder.model.ChangeSet;
import com.neeve.appbuilder.test.TestAppFactory;

/** RUMI-561: reading and updating an agent service's model, turns, tools, purpose and system prompt. */
public class AgentEditorTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path app;

    @Before
    public void scaffold() throws Exception {
        app = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false).scaffoldAt(tmp.getRoot().toPath());
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addAgent(app, "researcher");
        TestAppFactory.addProcessor(app, "orders");
    }

    @Test
    public void aNewAgentReadsAsGenerated() throws Exception {
        final AgentEditor.AgentConfig config = AgentEditor.getAgentConfig(app, "assistant");
        assertEquals("claude-opus-5-5", config.getModel());
        assertEquals(10, config.getMaxTurns());
        assertEquals(List.of(), config.getAllowedTools());
        assertEquals("Assistant agent.", config.getPurpose());
        assertFalse(config.getSystemPrompt().isBlank());
    }

    @Test
    public void anUpdateIsReadBackAndTouchesOnlyThatAgent() throws Exception {
        final String prompt = "You answer questions about orders.\nKeep it short.\n";
        final ChangeSet changes = AgentEditor.updateAgentConfig(app, "Assistant", "claude-haiku-5-5", 3,
            List.of("Read", "Bash(git status:*)"), "Answers \"order\" questions \\ fast.", prompt, false);
        assertTrue(changes.isApplied());
        assertEquals("config.xml, Main.java and the system prompt", 3, changes.getFilesModified().size());

        final AgentEditor.AgentConfig config = AgentEditor.getAgentConfig(app, "assistant");
        assertEquals("claude-haiku-5-5", config.getModel());
        assertEquals(3, config.getMaxTurns());
        assertEquals(List.of("Read", "Bash(git status:*)"), config.getAllowedTools());
        assertEquals("Answers \"order\" questions \\ fast.", config.getPurpose());
        assertEquals(prompt, config.getSystemPrompt());

        // Written where the running service reads it: the global env entry its connector descriptor names.
        final String xml = Files.readString(app.resolve("test-demo-system/conf/config.xml"), StandardCharsets.UTF_8);
        assertTrue(xml, xml.replaceAll("\\s", "").contains("<assistant><agent><model>claude-haiku-5-5</model><maxTurns>3</maxTurns>"
                                                            + "<allowedTools>Read,Bash(gitstatus:*)</allowedTools></agent></assistant>"));
        // The other agent is untouched.
        final AgentEditor.AgentConfig other = AgentEditor.getAgentConfig(app, "researcher");
        assertEquals("claude-opus-5-5", other.getModel());
        assertEquals("Researcher agent.", other.getPurpose());
    }

    @Test
    public void anEmptyToolListMeansNoneAndTheSameValuesAreANoop() throws Exception {
        AgentEditor.updateAgentConfig(app, "assistant", null, null, List.of("Read"), null, null, false);
        AgentEditor.updateAgentConfig(app, "assistant", null, null, List.of(), null, null, false);
        assertEquals(List.of(), AgentEditor.getAgentConfig(app, "assistant").getAllowedTools());
        final ChangeSet again = AgentEditor.updateAgentConfig(app, "assistant", "claude-opus-5-5", 10, List.of(), "Assistant agent.", null, false);
        assertTrue(again.toString(), again.isNoop());
    }

    @Test
    public void aDryRunWritesNothing() throws Exception {
        final Path config = app.resolve("test-demo-system/conf/config.xml");
        final String before = Files.readString(config, StandardCharsets.UTF_8);
        final ChangeSet changes = AgentEditor.updateAgentConfig(app, "assistant", "claude-haiku-5-5", null, null, "A dry purpose.", null, true);
        assertFalse(changes.isApplied());
        assertEquals(2, changes.getFilesModified().size());
        assertEquals(before, Files.readString(config, StandardCharsets.UTF_8));
        assertEquals("Assistant agent.", AgentEditor.getAgentConfig(app, "assistant").getPurpose());
    }

    @Test
    public void invalidConfigurationIsRefusedAndChangesNothing() throws Exception {
        final Path config = app.resolve("test-demo-system/conf/config.xml");
        final String before = Files.readString(config, StandardCharsets.UTF_8);
        refused("is a processor service, not an agent service", () -> AgentEditor.updateAgentConfig(app, "orders", "claude-opus-5-5", null, null, null, null, false));
        refused("nothing to update", () -> AgentEditor.updateAgentConfig(app, "assistant", null, null, null, null, null, false));
        refused("is not a model id", () -> AgentEditor.updateAgentConfig(app, "assistant", "claude opus", null, null, null, null, false));
        refused("maxTurns must be between 1 and 1000", () -> AgentEditor.updateAgentConfig(app, "assistant", null, 0, null, null, null, false));
        refused("cannot be allowed", () -> AgentEditor.updateAgentConfig(app, "assistant", null, null, List.of("Read&x=1"), null, null, false));
        refused("cannot be allowed", () -> AgentEditor.updateAgentConfig(app, "assistant", null, null, List.of("Read,Write"), null, null, false));
        refused("cannot be allowed", () -> AgentEditor.updateAgentConfig(app, "assistant", null, null, List.of("Tool#1"), null, null, false));
        refused("cannot be allowed", () -> AgentEditor.updateAgentConfig(app, "assistant", null, null, List.of("a%20b"), null, null, false));
        refused("empty tool name", () -> AgentEditor.updateAgentConfig(app, "assistant", null, null, Arrays.asList(" Read"), null, null, false));
        refused("purpose must be one line", () -> AgentEditor.updateAgentConfig(app, "assistant", null, null, null, "two\nlines", null, false));
        refused("purpose must be one line", () -> AgentEditor.updateAgentConfig(app, "assistant", null, null, null, " ", null, false));
        refused("systemPrompt must be", () -> AgentEditor.updateAgentConfig(app, "assistant", null, null, null, null, "  \n", false));
        // A refusal anywhere stops the whole update: the valid model given with a bad purpose was not written.
        refused("purpose must be one line", () -> AgentEditor.updateAgentConfig(app, "assistant", "claude-haiku-5-5", null, null, "", null, false));
        assertEquals(before, Files.readString(config, StandardCharsets.UTF_8));
        assertEquals("claude-opus-5-5", AgentEditor.getAgentConfig(app, "assistant").getModel());
        refused("is a processor service", () -> AgentEditor.getAgentConfig(app, "orders"));
    }

    @Test
    public void anUpdateThatFailsPartWayWritesNothing() throws Exception {
        // A hand-edited purpose the editor cannot rewrite: the model given with it must not be written either.
        final Path main = AppIntrospector.resolveMainJavaFile(app, "assistant");
        Files.writeString(main, Files.readString(main, StandardCharsets.UTF_8)
            .replace("AGENT_PURPOSE = \"Assistant agent.\";", "AGENT_PURPOSE = PREFIX + \"agent.\"; static final String PREFIX = \"x\";"),
            StandardCharsets.UTF_8);
        final Path config = app.resolve("test-demo-system/conf/config.xml");
        final String before = Files.readString(config, StandardCharsets.UTF_8);
        try {
            AgentEditor.updateAgentConfig(app, "assistant", "claude-haiku-5-5", null, null, "New purpose.", null, false);
            fail("expected the hand-edited purpose to be refused");
        }
        catch (IllegalStateException refused) {
            assertEquals(before, Files.readString(config, StandardCharsets.UTF_8));
        }
    }

    @Test
    public void removingAnAgentTakesItsSettingsWithIt() throws Exception {
        AgentEditor.updateAgentConfig(app, "assistant", "claude-haiku-5-5", 3, List.of("Bash"), null, null, false);
        final Path config = app.resolve("test-demo-system/conf/config.xml");
        assertTrue(Files.readString(config, StandardCharsets.UTF_8).contains("claude-haiku-5-5"));
        ServiceRemover.removeService(app, "assistant", false);
        final String after = Files.readString(config, StandardCharsets.UTF_8);
        assertFalse(after, after.contains("claude-haiku-5-5"));
        assertFalse(after, after.contains("<assistant>"));
        TestAppFactory.addAgent(app, "assistant");
        final AgentEditor.AgentConfig config2 = AgentEditor.getAgentConfig(app, "assistant");
        assertEquals("claude-opus-5-5", config2.getModel());
        assertEquals(List.of(), config2.getAllowedTools());
        // The other agent's settings are its own, and stay.
        AgentEditor.updateAgentConfig(app, "researcher", "claude-sonnet-5-5", null, null, null, null, false);
        ServiceRemover.removeService(app, "assistant", false);
        assertEquals("claude-sonnet-5-5", AgentEditor.getAgentConfig(app, "researcher").getModel());
    }

    @Test
    public void javaLiteralsRoundTrip() {
        final String text = "say \"hi\" \\ then \u0001";
        assertEquals(text, AgentEditor.unescape(AgentEditor.javaLiteral(text).replaceAll("^\"|\"$", "")));
    }

    interface Call {
        Object run() throws Exception;
    }

    private static void refused(final String expected, final Call call) throws Exception {
        try {
            call.run();
            fail("expected a refusal containing '" + expected + "'");
        }
        catch (IllegalArgumentException refusal) {
            assertTrue("'" + refusal.getMessage() + "' should contain '" + expected + "'", refusal.getMessage().contains(expected));
        }
    }

    private Path agentResources(final String agent) throws Exception {
        return AppIntrospector.resolveServiceModuleDir(app, agent).resolve("src/main/resources/agent");
    }

    @Test
    public void eachAgentKeepsItsScriptAndPromptUnderItsOwnName() throws Exception {
        // RUMI-671: agents' jars can share one classloader (in-process, tests), where a shared path gave every agent the
        // first jar's prompt.
        for (String agent : new String[] {"assistant", "researcher"}) {
            final Path dir = agentResources(agent);
            assertTrue(agent, Files.isRegularFile(dir.resolve(agent).resolve("agent_process.py")));
            assertTrue(agent, Files.isRegularFile(dir.resolve(agent).resolve("system_prompt.md")));
            assertFalse(agent + " still ships the shared path", Files.exists(dir.resolve("agent_process.py")));
            assertFalse(agent + " still ships the shared path", Files.exists(dir.resolve("system_prompt.md")));
            final Path connector;
            try (java.util.stream.Stream<Path> files = Files.walk(AppIntrospector.resolveServiceModuleDir(app, agent))) {
                connector = files.filter(f -> f.getFileName().toString().equals("AgentConnector.java")).findFirst().get();
            }
            assertTrue("the connector reads its own agent's resources",
                       Files.readString(connector, StandardCharsets.UTF_8).contains("\"/agent/" + agent + "/\""));
        }
        AgentEditor.updateAgentConfig(app, "assistant", null, null, null, null, "You assist.\n", false);
        assertEquals("You assist.\n", Files.readString(agentResources("assistant").resolve("assistant/system_prompt.md"),
                                                         StandardCharsets.UTF_8));
        assertFalse("the other agent's prompt is its own",
                    "You assist.\n".equals(AgentEditor.getAgentConfig(app, "researcher").getSystemPrompt()));
    }

    @Test
    public void anAgentGeneratedBefore1038KeepsItsSharedPaths() throws Exception {
        // Its own connector still reads agent/<file>, so the editor and the type check must find it there.
        final Path dir = agentResources("assistant");
        Files.move(dir.resolve("assistant/agent_process.py"), dir.resolve("agent_process.py"));
        Files.move(dir.resolve("assistant/system_prompt.md"), dir.resolve("system_prompt.md"));
        Files.delete(dir.resolve("assistant"));
        assertEquals(ServiceBuilder.ServiceType.AGENT, AppIntrospector.resolveServiceType(app, "assistant"));
        AgentEditor.updateAgentConfig(app, "assistant", null, null, null, null, "Old layout.\n", false);
        assertEquals("Old layout.\n", Files.readString(dir.resolve("system_prompt.md"), StandardCharsets.UTF_8));
        assertEquals("Old layout.\n", AgentEditor.getAgentConfig(app, "assistant").getSystemPrompt());
        assertFalse("no new-layout copy is made beside it", Files.exists(dir.resolve("assistant")));
    }

    @Test
    public void aHalfMovedAgentIsEditedWhereItsConnectorReads() throws Exception {
        // Review of #78: the layout follows the script, never each file on its own. Script still at the old path, prompt
        // moved: the old connector reads agent/system_prompt.md, so that is the file meant; it is missing, and the
        // read says so rather than editing a prompt the agent would never load.
        final Path dir = agentResources("assistant");
        Files.move(dir.resolve("assistant/agent_process.py"), dir.resolve("agent_process.py"));
        assertEquals(ServiceBuilder.ServiceType.AGENT, AppIntrospector.resolveServiceType(app, "assistant"));
        try {
            AgentEditor.updateAgentConfig(app, "assistant", null, null, null, null, "Edited.\n", false);
            fail("edited the moved prompt, which the agent's connector does not read");
        }
        catch (java.nio.file.NoSuchFileException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().endsWith("agent/system_prompt.md"));
        }
        assertFalse("the moved prompt was not changed", Files.readString(dir.resolve("assistant/system_prompt.md"),
                                                                          StandardCharsets.UTF_8).contains("Edited."));
    }

    @Test
    public void aMultiWordAgentsFolderIsTheOneItsConnectorReads() throws Exception {
        // review of #78: the folder is {{ServiceTokenName}}, the kebab-case name, which agentResource derives too
        TestAppFactory.addAgent(app, "orderHelper");
        final Path dir = agentResources("order-helper");
        assertTrue(Files.isRegularFile(dir.resolve("order-helper/agent_process.py")));
        assertEquals(ServiceBuilder.ServiceType.AGENT, AppIntrospector.resolveServiceType(app, "orderHelper"));
        AgentEditor.updateAgentConfig(app, "orderHelper", null, null, null, null, "Helps with orders.\n", false);
        assertEquals("Helps with orders.\n", Files.readString(dir.resolve("order-helper/system_prompt.md"), StandardCharsets.UTF_8));
        final Path connector;
        try (java.util.stream.Stream<Path> files = Files.walk(AppIntrospector.resolveServiceModuleDir(app, "orderHelper"))) {
            connector = files.filter(f -> f.getFileName().toString().equals("AgentConnector.java")).findFirst().get();
        }
        assertTrue(Files.readString(connector, StandardCharsets.UTF_8).contains("\"/agent/order-helper/\""));
    }
}
