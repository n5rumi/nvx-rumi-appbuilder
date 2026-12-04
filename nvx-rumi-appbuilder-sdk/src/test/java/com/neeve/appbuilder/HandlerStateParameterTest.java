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

import com.neeve.appbuilder.model.HandlerDef;
import com.neeve.appbuilder.test.TestAppFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

/**
 * RUMI-533: a state-replication service's handler receives the service's state
 * as its second parameter, and that is the form {@code add_handler} writes.
 *
 * <p>The one-parameter form left the body to fetch state with
 * {@code _engine.<Repository>getApplicationState(message)}, which works but is
 * not how a Rumi handler reads state. The signature is fixed when the handler
 * is added, and {@code update_handler} replaces only the body, so the wrong
 * form could not be corrected through the tools.
 */
public class HandlerStateParameterTest {

    private Path tempDir;
    private Path appRoot;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("handler-state-");
        appRoot = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false).scaffoldAt(tempDir);
    }

    @After
    public void tearDown() throws IOException {
        TestAppFactory.deleteRecursive(tempDir);
    }

    private String mainOf(String service) throws IOException {
        return new String(Files.readAllBytes(AppIntrospector.resolveMainJavaFile(appRoot, service)), StandardCharsets.UTF_8);
    }

    private void addOrder(String service) throws Exception {
        MessageEditor.addMessage(appRoot, service, "Order",
            List.of(new com.neeve.appbuilder.model.FieldDef("sym", "String", java.util.Map.of())), false);
        JavaSourceEditor.addHandler(appRoot, service, "onOrder", "Order", "repository.setCount(repository.getCount() + 1);", false);
    }

    @Test
    public void aProcessorHandlerReceivesTheRepository() throws Exception {
        TestAppFactory.addProcessor(appRoot, "orders");
        addOrder("orders");
        assertTrue(mainOf("orders"), mainOf("orders").contains("onOrder(final Order message, final Repository repository)"));
    }

    @Test
    public void aWebserviceHandlerReceivesTheRepository() throws Exception {
        TestAppFactory.addWebservice(appRoot, "gateway");
        addOrder("gateway");
        assertTrue(mainOf("gateway"), mainOf("gateway").contains("onOrder(final Order message, final Repository repository)"));
    }

    @Test
    public void aDriverHandlerTakesTheMessageOnly() throws Exception {
        TestAppFactory.addDriver(appRoot, "feed");
        JavaSourceEditor.addHandler(appRoot, "feed", "onOrder", "Order", null, false);
        final String main = mainOf("feed");
        assertTrue(main, main.contains("onOrder(final Order message)"));
        assertFalse(main, main.contains("Repository repository"));
    }

    @Test
    public void aTwoParameterHandlerIsStillListedByItsMessage() throws Exception {
        TestAppFactory.addProcessor(appRoot, "orders");
        addOrder("orders");
        HandlerDef found = null;
        for (HandlerDef h : HandlerIntrospector.listHandlers(appRoot, "orders")) {
            if ("onOrder".equals(h.getMethodName())) {
                found = h;
            }
        }
        assertNotNull("the handler is listed", found);
        assertEquals("the message is the first parameter", "Order", found.getMessageType());
    }

    @Test
    public void noGeneratedServiceFetchesStateFromTheEngine() throws Exception {
        final Path withSamples = TestAppFactory.newApp("samples").packageName("com.example.samples").includeSamples(true)
            .scaffoldAt(tempDir.resolve("with-samples"));
        TestAppFactory.addProcessor(withSamples, "orders");
        TestAppFactory.addWebservice(withSamples, "gateway");
        for (String service : new String[] {"orders", "gateway"}) {
            final String main = new String(Files.readAllBytes(AppIntrospector.resolveMainJavaFile(withSamples, service)),
                                           StandardCharsets.UTF_8);
            assertFalse(service + ": " + main, main.contains("getApplicationState"));
            assertTrue(service + ": the sample handler takes the Repository", main.contains("final Repository repository)"));
        }
    }
    @Test
    public void anOldStyleBodyThatFetchesStateIsRefusedNamingTheFix() throws Exception {
        TestAppFactory.addProcessor(appRoot, "orders");
        MessageEditor.addMessage(appRoot, "orders", "Order",
            List.of(new com.neeve.appbuilder.model.FieldDef("sym", "String", java.util.Map.of())), false);
        final String before = mainOf("orders");
        try {
            JavaSourceEditor.addHandler(appRoot, "orders", "onOrder", "Order",
                "final Repository repository = _engine.<Repository>getApplicationState(message);", false);
            fail("expected IllegalArgumentException");
        }
        catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("'repository' parameter"));
        }
        assertEquals("nothing written", before, mainOf("orders"));
    }

    private static com.github.javaparser.ast.body.ClassOrInterfaceDeclaration classOf(String source) {
        return com.github.javaparser.StaticJavaParser.parse(source)
            .findFirst(com.github.javaparser.ast.body.ClassOrInterfaceDeclaration.class).get();
    }

    private static final String FACTORY =
        "    @AppStateFactoryAccessor public IAepApplicationStateFactory f() {\n" +
        "        return new IAepApplicationStateFactory() { public Repository createState(MessageView v) { return null; } };\n" +
        "    }\n";

    @Test
    public void stateReplicationIsReadFromTheAnnotationValueNotItsText() {
        assertEquals("Repository", JavaSourceEditor.stateTypeForHandlers(classOf(
            "@AppHAPolicy(value = AepEngine.HAPolicy.StateReplication) class Main {\n" + FACTORY + "}")));
        assertNull("event sourcing, with StateReplication only in a comment", JavaSourceEditor.stateTypeForHandlers(classOf(
            "@AppHAPolicy(value = AepEngine.HAPolicy.EventSourcing /* was StateReplication */) class Main {\n" + FACTORY + "}")));
        assertNull("no state factory accessor", JavaSourceEditor.stateTypeForHandlers(classOf(
            "@AppHAPolicy(AepEngine.HAPolicy.StateReplication) class Main {\n" +
            "    static class Helper { Foo createState() { return null; } }\n}")));
    }

    @Test
    public void aSecondParameterThatIsNotTheStateIsNotAHandlerShape() {
        final String cls = "@AppHAPolicy(value = AepEngine.HAPolicy.StateReplication) class Main {\n" + FACTORY +
            "    @EventHandler public void a(Order o, Repository r) {}\n" +
            "    @EventHandler public void b(Order o, Context c) {}\n" +
            "    @EventHandler public void c(Order o, Repository r, int x) {}\n}";
        final java.util.List<HandlerDef> handlers =
            HandlerIntrospector.parseHandlers(com.github.javaparser.StaticJavaParser.parse(cls));
        assertEquals("Order", handlers.get(0).getMessageType());
        assertNull(handlers.get(1).getMessageType());
        assertNull(handlers.get(2).getMessageType());
    }

    @Test
    public void updateHandlerRefusesAnOldStyleBodyToo() throws Exception {
        TestAppFactory.addProcessor(appRoot, "orders");
        MessageEditor.addMessage(appRoot, "orders", "Order",
            List.of(new com.neeve.appbuilder.model.FieldDef("sym", "String", java.util.Map.of())), false);
        JavaSourceEditor.addHandler(appRoot, "orders", "onOrder", "Order", null, false);
        final String before = mainOf("orders");
        try {
            JavaSourceEditor.updateHandler(appRoot, "orders", "onOrder",
                "final Repository r = _engine.<Repository>getApplicationState(message);", false);
            fail("expected IllegalArgumentException");
        }
        catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("'repository' parameter"));
        }
        assertEquals("nothing written", before, mainOf("orders"));
        assertTrue("a comment naming it is fine", JavaSourceEditor.updateHandler(appRoot, "orders", "onOrder",
            "// state arrives as a parameter, no getApplicationState needed\nrepository.setCount(1);", false).isApplied());
    }

    @Test
    public void aProcessorBodyCanStillUseTheEngine() throws Exception {
        TestAppFactory.addProcessor(appRoot, "orders");
        assertTrue(mainOf("orders").contains("public void setEngine(AepEngine engine)"));
    }

    @Test
    public void aQualifiedStateTypeIsStillTheState() {
        final String cls = "@AppHAPolicy(value = AepEngine.HAPolicy.StateReplication) class Main {\n" + FACTORY +
            "    @EventHandler public void a(Order o, com.example.state.Repository r) {}\n}";
        assertEquals("Order", HandlerIntrospector.parseHandlers(com.github.javaparser.StaticJavaParser.parse(cls))
            .get(0).getMessageType());
    }
}
