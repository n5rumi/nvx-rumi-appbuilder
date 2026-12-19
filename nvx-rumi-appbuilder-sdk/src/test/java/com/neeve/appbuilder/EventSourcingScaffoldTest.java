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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.neeve.appbuilder.ServiceBuilder.ServiceHAModel;
import com.neeve.appbuilder.ServiceBuilder.ServiceType;
import com.neeve.appbuilder.model.FieldDef;
import com.neeve.appbuilder.model.ServiceInfo;
import com.neeve.appbuilder.test.TestAppFactory;

/**
 * RUMI-597: a processor or webservice can be event-sourced. Its state is plain Java, so the scaffold carries no state
 * model, no state factory and no state parameter on its handlers; the builder still recognises it, reports its HA
 * model, and refuses state-model edits with an error that says why. The release gate builds and RUNS these services
 * (EventSourcingTest); this pins what is written.
 */
public class EventSourcingScaffoldTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void anEventSourcedProcessorHasPlainJavaStateAndNoStateModel() throws Exception {
        for (boolean samples : new boolean[] { true, false }) {
            final Path app = scaffold(samples);
            TestAppFactory.addProcessor(app, "ledger", ServiceHAModel.EVENT_SOURCING, true, 1);

            assertFalse("no state model", Files.exists(AppIntrospector.resolveStateXmlFile(app, "ledger")));
            final String main = read(AppIntrospector.resolveMainJavaFile(app, "ledger"));
            assertTrue(main.contains("@AppHAPolicy(value = AepEngine.HAPolicy.EventSourcing)"));
            assertFalse("no state factory", main.contains("AppStateFactoryAccessor"));
            assertFalse("no state root", main.contains("Repository"));
            assertEquals("handlers take the message only", samples,
                main.contains("on" + "LedgerEchoRequest(final LedgerEchoRequest request) {"));
            assertEquals("the sample's state is a field", samples, main.contains("private long _echoCount;"));

            final String pom = read(AppIntrospector.resolveServiceModuleDir(app, "ledger").resolve("pom.xml"));
            assertFalse("no state code generation", pom.contains("state.xml"));

            final String config = read(app.resolve("test-demo-system/conf/config.xml"));
            assertFalse("no state factory registered", config.contains("ledger.state.StateFactory"));
            assertTrue(config.contains("<factory name=\"com.example.demo.ledger.messages.MessageFactory\"/>"));
        }
    }

    @Test
    public void anEventSourcedWebserviceHasPlainJavaStateAndNoStateModel() throws Exception {
        for (boolean samples : new boolean[] { true, false }) {
            final Path app = scaffold(samples);
            TestAppFactory.addWebservice(app, "gateway", ServiceHAModel.EVENT_SOURCING, false);

            assertFalse(Files.exists(AppIntrospector.resolveStateXmlFile(app, "gateway")));
            final String main = read(AppIntrospector.resolveMainJavaFile(app, "gateway"));
            assertTrue(main.contains("@AppHAPolicy(value = AepEngine.HAPolicy.EventSourcing)"));
            assertFalse(main.contains("AppStateFactoryAccessor"));
            assertFalse(main.contains("Repository"));
            assertEquals(samples, main.contains("onEchoRequest(final EchoRequest request) {"));
            assertFalse(read(app.resolve("test-demo-system/conf/config.xml")).contains("gateway.state.StateFactory"));
        }
    }

    @Test
    public void theBuilderRecognisesEachServiceAndReportsItsHaModel() throws Exception {
        final Path app = scaffold(false);
        TestAppFactory.addProcessor(app, "ledger", ServiceHAModel.EVENT_SOURCING, false, 1);
        TestAppFactory.addProcessor(app, "orders");
        TestAppFactory.addWebservice(app, "gateway", ServiceHAModel.EVENT_SOURCING, false);
        TestAppFactory.addDriver(app, "feeder");
        TestAppFactory.addConnector(app, "sink");

        // Without its state.xml the event-sourced processor used to be taken for a driver.
        assertEquals(ServiceType.PROCESSOR, AppIntrospector.resolveServiceType(app, "ledger"));
        assertEquals(ServiceType.WEBSERVICE, AppIntrospector.resolveServiceType(app, "gateway"));
        assertEquals(ServiceType.DRIVER, AppIntrospector.resolveServiceType(app, "feeder"));
        assertEquals(ServiceType.CONNECTOR, AppIntrospector.resolveServiceType(app, "sink"));

        final ServiceInfo ledger = ServiceIntrospector.getService(app, "ledger");
        assertEquals(ServiceHAModel.EVENT_SOURCING, ledger.getHaModel());
        assertTrue(ledger.getStateEntities().isEmpty());
        assertEquals(ServiceHAModel.STATE_REPLICATION, ServiceIntrospector.getService(app, "orders").getHaModel());
        assertEquals(ServiceHAModel.EVENT_SOURCING, ServiceIntrospector.getService(app, "gateway").getHaModel());
        assertNull(ServiceIntrospector.getService(app, "feeder").getHaModel());
        assertNull(ServiceIntrospector.getService(app, "sink").getHaModel());
    }

    @Test
    public void aMainThatDoesNotParseIsStillRecognisedByItsAnnotation() throws Exception {
        final Path app = scaffold(false);
        TestAppFactory.addProcessor(app, "ledger", ServiceHAModel.EVENT_SOURCING, false, 1);
        final Path main = AppIntrospector.resolveMainJavaFile(app, "ledger");
        Files.write(main, (read(main) + "\n this is not java {").getBytes(StandardCharsets.UTF_8));

        assertEquals(ServiceType.PROCESSOR, AppIntrospector.resolveServiceType(app, "ledger"));
        assertEquals(ServiceHAModel.EVENT_SOURCING, AppIntrospector.resolveServiceHAModel(app, "ledger"));
    }

    @Test
    public void aHandlerAddedToAnEventSourcedServiceTakesTheMessageOnly() throws Exception {
        final Path app = scaffold(false);
        TestAppFactory.addProcessor(app, "ledger", ServiceHAModel.EVENT_SOURCING, false, 1);
        MessageEditor.addMessage(app, "ledger", FieldEditor.ModelScope.ROE_MESSAGES, "Deposit",
            List.of(new FieldDef("amount", "Long", Map.of())), false);
        JavaSourceEditor.addHandler(app, "ledger", "onDeposit", "Deposit", "_balance += message.getAmount();", false);

        final String main = read(AppIntrospector.resolveMainJavaFile(app, "ledger"));
        assertTrue(main, main.contains("onDeposit(final Deposit message)"));
    }

    @Test
    public void stateModelEditsAreRefusedNamingWhereTheStateLives() throws Exception {
        final Path app = scaffold(false);
        TestAppFactory.addProcessor(app, "ledger", ServiceHAModel.EVENT_SOURCING, false, 1);

        refused(() -> StateEditor.addStateEntity(app, "ledger", "Account", List.of(new FieldDef("id", "String", Map.of())), false));
        refused(() -> CollectionEditor.addCollection(app, "ledger", "Accounts", "StringMap", "Account", false));
        refused(() -> FieldEditor.addField(app, "ledger", FieldEditor.ModelScope.SERVICE_STATE, "Repository", "count",
            "Long", Map.of(), false));
    }

    private static void refused(final Edit edit) throws Exception {
        try {
            edit.run();
            fail("a state-model edit on an event-sourced service was accepted");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("'ledger' is event-sourced"));
            assertTrue(expected.getMessage(), expected.getMessage().contains("Main.java"));
        }
    }

    private interface Edit {
        void run() throws Exception;
    }

    private Path scaffold(final boolean samples) throws Exception {
        return TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(samples)
            .scaffoldAt(tmp.newFolder().toPath());
    }

    private static String read(final Path file) throws Exception {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
