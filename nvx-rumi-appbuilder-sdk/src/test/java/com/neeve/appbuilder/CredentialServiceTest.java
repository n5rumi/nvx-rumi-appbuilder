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
import com.neeve.appbuilder.test.TestAppFactory;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** RUMI-644: the credential service type, its connector catalog, and services that use credentials. */
public class CredentialServiceTest {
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
    public void aCredentialServiceHasItsApiAndIsRecognised() throws Exception {
        TestAppFactory.addCredentialService(app, "vault");
        assertEquals(ServiceBuilder.ServiceType.CREDENTIAL, AppIntrospector.resolveServiceType(app, "vault"));
        String api = Files.readString(AppIntrospector.resolveApiXmlFile(app, "vault"));
        for (String op : new String[] {"setCredential", "deleteCredential", "getCredentialStatus", "startConnect", "finishConnect"}) {
            assertTrue(op, api.contains("name=\"" + op + "\""));
        }
        String roe = Files.readString(AppIntrospector.resolveRoeMessagesXmlFile(app));
        assertTrue(roe.contains("name=\"CredentialUpdate\"") && roe.contains("name=\"CredentialStatus\""));
        assertTrue("its catalog is under its own name",
                   Files.exists(CredentialConnectorEditor.catalogFile(app, "vault")));
    }

    @Test
    public void anAppHasOneCredentialServiceOfOnePartitionReplicated() throws Exception {
        TestAppFactory.addCredentialService(app, "vault");
        try {
            TestAppFactory.addCredentialService(app, "keys");
            fail("a second credential service");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("already has a credential service"));
        }
        try {
            new ServiceBuilder.ServiceParams(app.toString(), "keys", ServiceBuilder.ServiceType.CREDENTIAL,
                ServiceBuilder.ServiceHAModel.STATE_REPLICATION, false, 2);
            fail("partitioned");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("exactly one partition"));
        }
        try {
            new ServiceBuilder.ServiceParams(app.toString(), "keys", ServiceBuilder.ServiceType.CREDENTIAL,
                ServiceBuilder.ServiceHAModel.EVENT_SOURCING, false, 1);
            fail("event-sourced");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("STATE_REPLICATION"));
        }
    }

    @Test
    public void aConnectorHasItsChannelWhichTheCredentialServiceSendsOnAndAUserJoins() throws Exception {
        TestAppFactory.addCredentialService(app, "vault");
        TestAppFactory.addProcessor(app, "orders");
        ChangeSet added = CredentialConnectorEditor.addCredentialConnector(app,
            "{\"id\":\"crm\",\"name\":\"CRM\",\"kind\":\"rest\",\"url\":\"https://api.crm.example\",\"auth\":{\"type\":\"bearer\"}}", false);
        assertFalse(added.isNoop());
        assertEquals(1, CredentialConnectorEditor.listCredentialConnectors(app).size());
        String xml = Files.readString(config);
        assertTrue(xml, xml.contains("name=\"demo-credentials\"") && xml.contains("name=\"credentials-crm\""));
        assertTrue("the credential service lists it to send", xml.contains("<channel join=\"false\" name=\"credentials-crm\"/>")
                   || xml.contains("<channel name=\"credentials-crm\" join=\"false\"/>"));

        CredentialUseEditor.useCredentials(app, "orders", List.of("crm"), false);
        assertEquals(Map.of("orders", List.of("crm")), CredentialUseEditor.listCredentialUses(app, "orders"));
        Path main = AppIntrospector.resolveMainJavaFile(app, "orders");
        assertTrue(Files.readString(main).contains("Credentials.accept(message);"));
        assertTrue(Files.exists(main.getParent().resolve("credentials/Credentials.java")));
        assertTrue("again is a noop", CredentialUseEditor.useCredentials(app, "orders", List.of("crm"), false).isNoop());

        try {
            CredentialConnectorEditor.removeCredentialConnector(app, "crm", false);
            fail("in use");
        } catch (IllegalStateException expected) {
            // RUMI-687: one service "uses", and the real tool and its CLI command are named
            assertTrue(expected.getMessage(), expected.getMessage().contains("orders uses its credentials")
                       && expected.getMessage().contains("disable_credentials first; CLI: rumi dev credential-use remove"));
        }
        CredentialUseEditor.stopUsingCredentials(app, "orders", List.of("crm"), false);
        CredentialConnectorEditor.removeCredentialConnector(app, "crm", false);
        assertFalse("the bus goes with its last channel", Files.readString(config).contains("name=\"demo-credentials\""));
    }

    @Test
    public void aConnectorIsRefusedNamingWhatIsWrongAndNeverHoldsASecret() throws Exception {
        TestAppFactory.addCredentialService(app, "vault");
        String[][] cases = {
            {"{\"id\":\"Crm\",\"kind\":\"rest\",\"url\":\"https://x.example\",\"auth\":{\"type\":\"bearer\"}}", "id must match"},
            {"{\"id\":\"crm\",\"kind\":\"soap\",\"url\":\"https://x.example\",\"auth\":{\"type\":\"bearer\"}}", "kind is"},
            {"{\"id\":\"crm\",\"kind\":\"rest\",\"url\":\"http://x.example\",\"auth\":{\"type\":\"bearer\"}}", "https"},
            {"{\"id\":\"crm\",\"kind\":\"rest\",\"url\":\"https://u:p@x.example\",\"auth\":{\"type\":\"bearer\"}}", "user or password"},
            {"{\"id\":\"crm\",\"kind\":\"rest\",\"url\":\"https://x.example\",\"auth\":{\"type\":\"magic\"}}", "auth.type"},
            {"{\"id\":\"crm\",\"kind\":\"rest\",\"url\":\"https://x.example\",\"auth\":{\"type\":\"header\"}}", "auth.header"},
            {"{\"id\":\"crm\",\"kind\":\"rest\",\"url\":\"https://x.example\",\"auth\":{\"type\":\"oauth_user\",\"tokenUrl\":\"https://x.example/t\",\"authorizeUrl\":\"https://x.example/a\",\"clientIdEnv\":\"sk-live-123\"}}", "environment variable"},
            {"{\"id\":\"crm\",\"kind\":\"rest\",\"url\":\"https://x.example\",\"auth\":{\"type\":\"oauth_dcr\"}}", "kind must be mcp"},
            {"{\"id\":\"q2\",\"kind\":\"rest\",\"url\":\"https://x.example\",\"auth\":{\"type\":\"oauth_client_credentials\",\"tokenUrl\":\"https://x.example/t\",\"recipe\":\"q2\"}}", "bank_name"},
        };
        for (String[] c : cases) {
            try {
                CredentialConnectorEditor.addCredentialConnector(app, c[0], false);
                fail("accepted: " + c[0]);
            } catch (IllegalArgumentException expected) {
                assertTrue(c[0] + " -> " + expected.getMessage(), expected.getMessage().contains(c[1]));
            }
        }
        assertTrue(CredentialConnectorEditor.listCredentialConnectors(app).isEmpty());
    }

    @Test
    public void credentialsNeedACredentialServiceAndAKnownConnector() throws Exception {
        TestAppFactory.addProcessor(app, "orders");
        try {
            CredentialConnectorEditor.addCredentialConnector(app, "{}", false);
            fail("no credential service");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("no credential service"));
        }
        TestAppFactory.addCredentialService(app, "vault");
        try {
            CredentialUseEditor.useCredentials(app, "orders", List.of("crm"), false);
            fail("unknown connector");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("not a connector"));
        }
        try {
            CredentialUseEditor.useCredentials(app, "vault", List.of("crm"), false);
            fail("the credential service itself");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("is the credential service"));
        }
    }

    @Test
    public void anAgentIsGivenConnectorsWithWhatItMayDoAndUsesTheirCredentials() throws Exception {
        TestAppFactory.addCredentialService(app, "vault");
        TestAppFactory.addAgent(app, "assistant");
        CredentialConnectorEditor.addCredentialConnector(app,
            "{\"id\":\"crm\",\"kind\":\"rest\",\"url\":\"https://api.crm.example\",\"auth\":{\"type\":\"bearer\"}}", false);
        CredentialConnectorEditor.addCredentialConnector(app,
            "{\"id\":\"notes\",\"kind\":\"mcp\",\"url\":\"https://mcp.notes.example/mcp\",\"auth\":{\"type\":\"oauth_dcr\"}}", false);
        AgentConnectionsEditor.setAgentConnections(app, "assistant", Map.of("crm", List.of("get", "POST"), "notes", List.of("*")), false);
        assertEquals(List.of("GET", "POST"), AgentConnectionsEditor.getAgentConnections(app, "assistant").get("crm"));
        assertEquals(java.util.Set.of("crm", "notes"), new java.util.HashSet<>(CredentialUseEditor.listCredentialUses(app, "assistant").get("assistant")));
        for (Object[] refused : new Object[][] {
            {Map.of("crm", List.of("TRACE")), "HTTP methods"},
            {Map.of("notes", List.of("bad tool!")), "its tools by name"},
            {Map.of("crm", List.of()), "list what the agent may do"},
            {Map.of("nope", List.of("GET")), "not a connector"},
        }) {
            try {
                @SuppressWarnings("unchecked") Map<String, List<String>> m = (Map<String, List<String>>) refused[0];
                AgentConnectionsEditor.setAgentConnections(app, "assistant", m, false);
                fail("accepted " + refused[0]);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains((String) refused[1]));
            }
        }
        AgentConnectionsEditor.setAgentConnections(app, "assistant", Map.of(), false);
        assertTrue(AgentConnectionsEditor.getAgentConnections(app, "assistant").isEmpty());
        assertEquals(List.of(), CredentialUseEditor.listCredentialUses(app, "assistant").get("assistant"));
    }

    @Test
    public void reviewOf66AnEventSourcedServiceQ2WithoutExtrasAndReAddingACredentialService() throws Exception {
        TestAppFactory.addCredentialService(app, "vault");
        CredentialConnectorEditor.addCredentialConnector(app,
            "{\"id\":\"crm\",\"kind\":\"rest\",\"url\":\"https://api.crm.example\",\"auth\":{\"type\":\"bearer\"}}", false);
        TestAppFactory.addProcessor(app, "ledger", ServiceBuilder.ServiceHAModel.EVENT_SOURCING, false, 1);
        try {
            CredentialUseEditor.useCredentials(app, "ledger", List.of("crm"), false);
            fail("an event-sourced service would log every credential");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("event-sourced"));
        }
        String q2 = "{\"id\":\"q2\",\"kind\":\"rest\",\"url\":\"https://q2.example\",\"auth\":{\"type\":\"oauth_client_credentials\","
            + "\"tokenUrl\":\"https://q2.example/token\",\"recipe\":\"q2\"%s},\"fields\":[{\"name\":\"bank_name\",\"goesTo\":\"recipe\"},"
            + "{\"name\":\"environment_scope\",\"goesTo\":\"recipe\"}]}";
        try {
            CredentialConnectorEditor.addCredentialConnector(app, String.format(q2, ""), false);
            fail("the bank would be dropped");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("scopeExtras"));
        }
        assertFalse(CredentialConnectorEditor.addCredentialConnector(app, String.format(q2, ",\"scopeExtras\":[\"bank\"]"), false).isNoop());

        TestAppFactory.addProcessor(app, "orders");
        CredentialUseEditor.useCredentials(app, "orders", List.of("crm"), false);
        CredentialUseEditor.stopUsingCredentials(app, "orders", List.of("crm"), false);
        CredentialConnectorEditor.removeCredentialConnector(app, "crm", false);
        CredentialConnectorEditor.removeCredentialConnector(app, "q2", false);
        ServiceRemover.removeService(app, "vault", false);
        TestAppFactory.addCredentialService(app, "keys");
        assertEquals("the API left in ROE is taken as it is", ServiceBuilder.ServiceType.CREDENTIAL,
                     AppIntrospector.resolveServiceType(app, "keys"));
    }

    @Test
    public void aServiceWithACredentialsDirectoryOfItsOwnIsNotTheCredentialService() throws Exception {
        TestAppFactory.addProcessor(app, "orders");
        Path own = AppIntrospector.resolveServiceModuleDir(app, "orders").resolve("src/main/resources/credentials");
        Files.createDirectories(own);
        Files.writeString(own.resolve("tls.pem"), "not a catalog");
        assertEquals(ServiceBuilder.ServiceType.PROCESSOR, AppIntrospector.resolveServiceType(app, "orders"));
        TestAppFactory.addCredentialService(app, "vault");
        assertEquals(ServiceBuilder.ServiceType.CREDENTIAL, AppIntrospector.resolveServiceType(app, "vault"));
    }
}
