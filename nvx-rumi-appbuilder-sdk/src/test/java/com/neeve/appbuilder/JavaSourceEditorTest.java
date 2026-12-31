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
import com.neeve.appbuilder.model.HandlerDef;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.*;

public class JavaSourceEditorTest {

    private Path tempDir;
    private Path appRoot;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("javaedit-");
        appRoot = PhaseBTestSupport.scaffoldApp(tempDir, "trading", "com.example.trading");
    }

    @After
    public void tearDown() throws IOException {
        if (tempDir != null && Files.exists(tempDir)) {
            try (Stream<Path> walk = Files.walk(tempDir)) {
                walk.sorted((a, b) -> b.getNameCount() - a.getNameCount())
                    .forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) {} });
            }
        }
    }

    // ---- addHandler ---------------------------------------------------

    @Test
    public void addHandler_insertsMethodIntoClass() throws Exception {
        writeEmptyMain("feeder");

        ChangeSet result = JavaSourceEditor.addHandler(
            appRoot, "feeder", "onOrderRequest", "OrderRequest", null, false);

        assertTrue(result.isApplied());
        assertFalse(result.isNoop());
        assertEquals(1, result.getFilesModified().size());

        // The introspector should now see the new handler.
        List<HandlerDef> handlers = HandlerIntrospector.listHandlers(appRoot, "feeder");
        assertEquals(1, handlers.size());
        assertEquals("onOrderRequest", handlers.get(0).getMethodName());
        assertEquals("OrderRequest", handlers.get(0).getMessageType());
    }

    @Test
    public void addHandler_withExplicitBody() throws Exception {
        writeEmptyMain("feeder");

        ChangeSet result = JavaSourceEditor.addHandler(
            appRoot, "feeder", "onTick", "Tick",
            "System.out.println(\"got tick: \" + message);",
            false);
        assertTrue(result.isApplied());

        String written = readMain("feeder");
        assertTrue("body included", written.contains("System.out.println"));
        // Must still parse back successfully.
        assertEquals(1, HandlerIntrospector.listHandlers(appRoot, "feeder").size());
    }

    @Test
    public void addHandler_keepsTheBodysCommentsAsWritten() throws Exception {
        // RUMI-715: an inserted method was printed without its comments, so a body's comments (and the generated
        // request-reply guidance) never reached the file.
        writeEmptyMain("feeder");
        String body = "// lead comment\nif (message != null) {\n    // only a comment in this block\n}\n/* trailing */ int x = 1;";
        JavaSourceEditor.addHandler(appRoot, "feeder", "onTick", "Tick", body, false);
        String written = readMain("feeder");
        for (String comment : new String[] {"// lead comment", "// only a comment in this block", "/* trailing */"}) {
            assertTrue(comment + " was dropped:\n" + written, written.contains(comment));
        }
        assertFalse("no placeholder left behind", written.contains("__rumiHandlerBody"));
        // read back as written: the body round-trips through get and update without change
        String read = HandlerIntrospector.listHandlers(appRoot, "feeder", true).get(0).getBody();
        assertTrue(read, read.contains("// only a comment in this block") && read.contains("int x = 1;"));
        assertTrue("updating with what was read changes nothing",
                   JavaSourceEditor.updateHandler(appRoot, "feeder", "onTick", read, false).isNoop());
    }

    @Test
    public void aBodyEndingInALineCommentIsAccepted() throws Exception {
        // "{" + body + "}" put the closing brace inside the comment, so such a body did not parse (RUMI-715)
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onTick", "Tick", "int x = 1; // set x", false);
        assertTrue(readMain("feeder"), readMain("feeder").contains("int x = 1; // set x"));
        assertTrue(JavaSourceEditor.updateHandler(appRoot, "feeder", "onTick", "int y = 2; // set y", false).isApplied());
        // review of #79: the method's closing brace must not end up inside the comment; the file still parses
        List<HandlerDef> handlers = HandlerIntrospector.listHandlers(appRoot, "feeder", true);
        assertEquals(1, handlers.size());
        assertTrue(handlers.get(0).getBody(), handlers.get(0).getBody().contains("int y = 2; // set y"));
        assertTrue(readMain("feeder"), readMain("feeder").contains("int y = 2; // set y\n"));
    }

    @Test
    public void spliceBodyKeepsCodeBeforeThePlaceholderOutOfTheBody() {
        // review of #79: if the printer ever put code before the placeholder, it must not be copied onto every line
        String rendered = "class Main {\n    void m() { __P(); }\n}\n";
        String out = JavaSourceEditor.spliceBody(rendered, "__P", "int a = 1;\nint b = 2;");
        assertEquals("class Main {\n    void m() {\n        int a = 1;\n        int b = 2;\n    }\n}\n", out);
        assertEquals("    int a = 1;\n    int b = 2;",
                     JavaSourceEditor.spliceBody("    __P();", "__P", "int a = 1;\nint b = 2;"));
    }

    @Test
    public void addHandler_withNoBodyKeepsItsTodo() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onTick", "Tick", null, false);
        assertTrue(readMain("feeder"), readMain("feeder").contains("// TODO: implement handler"));
    }

    @Test
    public void addHandler_isIdempotent() throws Exception {
        writeEmptyMain("feeder");

        JavaSourceEditor.addHandler(appRoot, "feeder", "onOrder", "Order", null, false);
        // Second add with same name should be a noop.
        ChangeSet second = JavaSourceEditor.addHandler(
            appRoot, "feeder", "onOrder", "Order", null, false);

        assertFalse(second.isApplied());
        assertTrue(second.isNoop());
        assertNotNull(second.getReason());

        // Still only one handler in the file.
        assertEquals(1, HandlerIntrospector.listHandlers(appRoot, "feeder").size());
    }

    @Test
    public void addHandler_dryRunDoesNotTouchDisk() throws Exception {
        writeEmptyMain("feeder");
        String before = readMain("feeder");

        ChangeSet result = JavaSourceEditor.addHandler(
            appRoot, "feeder", "onOrder", "Order", null, true);

        assertFalse(result.isApplied());
        assertEquals(1, result.getFilesModified().size());
        assertEquals("file on disk unchanged", before, readMain("feeder"));
        assertTrue("introspector still reports zero handlers",
            HandlerIntrospector.listHandlers(appRoot, "feeder").isEmpty());
    }

    /**
     * The scaffolded Main.java used to import the message packages by
     * wildcard, so any handler parameter resolved for free. It now imports
     * single types (RUMI-389), which means the editor has to carry the import
     * for the message it inserts a handler for — otherwise every add_handler
     * would produce source that does not compile.
     *
     * <p>These three run against a REALLY scaffolded app rather than the stub
     * Main.java the tests above use: the import can only be resolved from the
     * models on disk, so a stub with no models would prove nothing.
     */
    @Test
    public void addHandler_importsTheMessageItHandles() throws Exception {
        Path realApp = scaffoldRealApp();
        MessageEditor.addMessage(realApp, SVC, "Tick", List.of(), false);

        JavaSourceEditor.addHandler(realApp, SVC, "onTick", "Tick", null, false);

        String written = Files.readString(AppIntrospector.resolveMainJavaFile(realApp, SVC));
        assertTrue("handler inserted", written.contains("onTick"));
        assertTrue("import added with the model's real namespace: " + written,
            written.contains("import com.example.demo." + SVC + ".messages.Tick;"));
    }

    /** A ROE-scoped message resolves to the ROE namespace, not the service's. */
    @Test
    public void addHandler_importsARoeScopedMessageFromTheRoeNamespace() throws Exception {
        Path realApp = scaffoldRealApp();
        MessageEditor.addMessage(realApp, SVC, FieldEditor.ModelScope.ROE_MESSAGES,
            "OrderPlaced", List.of(), false);

        JavaSourceEditor.addHandler(realApp, SVC, "onOrderPlaced", "OrderPlaced", null, false);

        String written = Files.readString(AppIntrospector.resolveMainJavaFile(realApp, SVC));
        assertTrue("import should name the ROE namespace: " + written,
            written.contains("import com.example.demo.roe.OrderPlaced;"));
    }

    /**
     * A type no model declares gets no import rather than a guessed one — the
     * same conservative posture the model validator takes. The handler is still
     * inserted; the caller asked for it.
     */
    @Test
    public void addHandler_addsNoImportForATypeNoModelDeclares() throws Exception {
        Path realApp = scaffoldRealApp();

        JavaSourceEditor.addHandler(realApp, SVC, "onMystery", "NoSuchMessage", null, false);

        String written = Files.readString(AppIntrospector.resolveMainJavaFile(realApp, SVC));
        assertTrue("handler still inserted", written.contains("onMystery"));
        assertFalse("no guessed import", written.contains("NoSuchMessage;"));
    }

    private static final String SVC = "gateway";

    private Path scaffoldRealApp() throws Exception {
        Path root = com.neeve.appbuilder.test.TestAppFactory.newApp("demo")
            .packageName("com.example.demo").scaffoldAt(tempDir.resolve("real"));
        com.neeve.appbuilder.test.TestAppFactory.addProcessor(root, SVC);
        return root;
    }

    @Test
    public void addHandler_preservesExistingMethodsAndComments() throws Exception {
        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, "feeder");
        Files.createDirectories(mainJava.getParent());
        Files.writeString(mainJava,
            "package com.example.trading.feeder;\n" +
            "\n" +
            "public class Main {\n" +
            "    // existing documentation comment\n" +
            "    public void pre() {}\n" +
            "}\n");

        JavaSourceEditor.addHandler(appRoot, "feeder", "onTick", "Tick", null, false);
        String written = readMain("feeder");

        assertTrue("pre method retained", written.contains("public void pre()"));
        assertTrue("comment retained", written.contains("existing documentation comment"));
        assertTrue("new handler added", written.contains("onTick"));
    }

    // ---- removeHandler ------------------------------------------------

    @Test
    public void removeHandler_removesMatchingMethod() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onA", "A", null, false);
        JavaSourceEditor.addHandler(appRoot, "feeder", "onB", "B", null, false);
        assertEquals(2, HandlerIntrospector.listHandlers(appRoot, "feeder").size());

        ChangeSet result = JavaSourceEditor.removeHandler(appRoot, "feeder", "onA", false);
        assertTrue(result.isApplied());
        assertFalse(result.isNoop());

        List<HandlerDef> remaining = HandlerIntrospector.listHandlers(appRoot, "feeder");
        assertEquals(1, remaining.size());
        assertEquals("onB", remaining.get(0).getMethodName());
    }

    @Test
    public void removeHandler_noopWhenAbsent() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onA", "A", null, false);

        ChangeSet result = JavaSourceEditor.removeHandler(appRoot, "feeder", "onDoesNotExist", false);
        assertFalse(result.isApplied());
        assertTrue(result.isNoop());

        // Original handler still present.
        assertEquals(1, HandlerIntrospector.listHandlers(appRoot, "feeder").size());
    }

    @Test
    public void removeHandler_dryRunDoesNotTouchDisk() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onA", "A", null, false);
        String before = readMain("feeder");

        ChangeSet result = JavaSourceEditor.removeHandler(appRoot, "feeder", "onA", true);
        assertFalse(result.isApplied());
        assertEquals("file on disk unchanged", before, readMain("feeder"));
        assertEquals(1, HandlerIntrospector.listHandlers(appRoot, "feeder").size());
    }

    @Test
    public void removeHandler_doesNotRemoveNonHandlerMethodsWithSameName() throws Exception {
        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, "feeder");
        Files.createDirectories(mainJava.getParent());
        Files.writeString(mainJava,
            "package com.example.trading.feeder;\n" +
            "public class Main {\n" +
            "    public void onTick() { /* not an event handler */ }\n" +
            "}\n");

        ChangeSet result = JavaSourceEditor.removeHandler(appRoot, "feeder", "onTick", false);
        assertTrue("no @EventHandler named onTick -> noop", result.isNoop());

        // Non-handler method with that name should still be there.
        String written = readMain("feeder");
        assertTrue(written.contains("onTick"));
    }

    // ---- add-then-remove round trip -----------------------------------

    @Test
    public void addThenRemove_returnsToEquivalentState() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onOrder", "Order", null, false);
        JavaSourceEditor.removeHandler(appRoot, "feeder", "onOrder", false);
        assertTrue("no handlers after add+remove round-trip",
            HandlerIntrospector.listHandlers(appRoot, "feeder").isEmpty());
    }

    // ---- ServiceIntrospector integration ------------------------------

    @Test
    public void serviceIntrospector_populatesHandlersAfterAdd() throws Exception {
        PhaseBTestSupport.writeParentPom(appRoot, "test-trading-roe", "test-trading-system", "test-trading-feeder");
        Files.createDirectories(appRoot.resolve("test-trading-feeder"));
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onTick", "Tick", null, false);

        var svc = ServiceIntrospector.getService(appRoot, "feeder");
        assertNotNull(svc);
        assertEquals(1, svc.getHandlers().size());
        assertEquals("onTick", svc.getHandlers().get(0).getMethodName());
    }

    // ---- updateHandler (RUMI-411) --------------------------------------

    @Test
    public void updateHandler_replacesBodyAndLeavesSignatureAlone() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onTick", "Tick", "int a = 1;", false);

        ChangeSet result = JavaSourceEditor.updateHandler(
            appRoot, "feeder", "onTick", "int b = 2;", false);

        assertTrue(result.isApplied());
        assertFalse(result.isNoop());

        String written = readMain("feeder");
        assertFalse("old body gone", written.contains("int a = 1;"));
        assertTrue("new body present", written.contains("int b = 2;"));
        assertTrue("signature untouched", written.contains("onTick(final Tick message)"));

        HandlerDef h = HandlerIntrospector.getHandler(appRoot, "feeder", "onTick");
        assertEquals("Tick", h.getMessageType());
        assertTrue(h.getBody().contains("int b = 2;"));
    }

    /**
     * The property the whole ticket rests on: read a body, hand it straight
     * back, and the file must be untouched. If this fails, an agent that
     * re-applies its model reformats hand-written code every pass.
     */
    @Test
    public void updateHandler_roundTripsByteIdentical() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onTick", "Tick",
            "if (message != null) {\n    doWork(message);   // keep this comment\n}", false);

        String before = readMain("feeder");
        String body = HandlerIntrospector.getHandler(appRoot, "feeder", "onTick").getBody();

        ChangeSet result = JavaSourceEditor.updateHandler(appRoot, "feeder", "onTick", body, false);

        assertTrue("an unchanged body is a noop, not a rewrite", result.isNoop());
        assertEquals("file must be byte-identical", before, readMain("feeder"));
    }

    @Test
    public void updateHandler_preservesSurroundingMembers() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onFirst", "Tick", "int a = 1;", false);
        JavaSourceEditor.addHandler(appRoot, "feeder", "onSecond", "Tick", "int b = 2;", false);

        JavaSourceEditor.updateHandler(appRoot, "feeder", "onFirst", "int c = 3;", false);

        String written = readMain("feeder");
        assertTrue("sibling handler untouched", written.contains("int b = 2;"));
        assertEquals(2, HandlerIntrospector.listHandlers(appRoot, "feeder").size());
    }

    @Test
    public void updateHandler_unknownHandlerIsANoop() throws Exception {
        writeEmptyMain("feeder");

        ChangeSet result = JavaSourceEditor.updateHandler(
            appRoot, "feeder", "onNothing", "int a = 1;", false);

        assertTrue(result.isNoop());
        assertFalse(result.isApplied());
    }

    @Test
    public void updateHandler_rejectsAnUnparseableBodyAndChangesNothing() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onTick", "Tick", "int a = 1;", false);
        String before = readMain("feeder");

        try {
            JavaSourceEditor.updateHandler(appRoot, "feeder", "onTick", "int a = ;", false);
            fail("expected IllegalArgumentException for an unparseable body");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("onTick"));
        }
        assertEquals("a rejected body must not damage the file", before, readMain("feeder"));
    }

    @Test
    public void updateHandler_dryRunDoesNotWrite() throws Exception {
        writeEmptyMain("feeder");
        JavaSourceEditor.addHandler(appRoot, "feeder", "onTick", "Tick", "int a = 1;", false);
        String before = readMain("feeder");

        ChangeSet result = JavaSourceEditor.updateHandler(
            appRoot, "feeder", "onTick", "int b = 2;", true);

        assertFalse(result.isApplied());
        assertEquals(1, result.getFilesModified().size());
        assertEquals(before, readMain("feeder"));
    }

    @Test
    public void getHandler_bodyIsNullWhenNotRead() throws Exception {
        // The four-arg HandlerDef is still used where only the declaration
        // matters; null there must stay distinguishable from an empty body.
        HandlerDef declOnly = new HandlerDef("onTick", "Tick", "void", 10);
        assertNull(declOnly.getBody());
    }

    // ---- RUMI-411 review follow-ups ------------------------------------

    /**
     * A bare CR is a line terminator to JavaParser but was invisible to the
     * offset walk, so every position after one was out by a line. A CR reaches
     * a Java file most easily inside a block comment, which puts the mismatch
     * in the middle of a method rather than anywhere obviously wrong — the
     * splice then wrote a mangled file and reported success.
     */
    @Test
    public void handlerBodyIsCorrectWhenTheFileContainsABareCarriageReturn() throws Exception {
        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, "feeder");
        Files.createDirectories(mainJava.getParent());
        Files.writeString(mainJava,
            "package com.example.trading.feeder;\n" +
            "\n" +
            "public class Main {\n" +
            "    /* one\rtwo */\n" +
            "    @EventHandler\n" +
            "    final public void onTick(final Tick message) {\n" +
            "        int marker = 1;\n" +
            "    }\n" +
            "}\n");

        HandlerDef h = HandlerIntrospector.getHandler(appRoot, "feeder", "onTick");
        assertNotNull(h);
        assertTrue("body must be the real body, not a slice from the wrong offset",
            h.getBody().contains("int marker = 1;"));
        assertFalse("must not have swallowed the closing brace", h.getBody().contains("public class"));

        assertTrue(JavaSourceEditor.updateHandler(appRoot, "feeder", "onTick",
            "int marker = 2;", false).isApplied());

        String written = readMain("feeder");
        assertTrue("the update landed", written.contains("int marker = 2;"));
        assertTrue("the class is still intact", written.contains("public class Main {"));
        assertTrue("the comment survived", written.contains("two */"));
        // Proof it is still a Java file rather than wreckage that happens to
        // contain the right substring.
        assertEquals(1, HandlerIntrospector.listHandlers(appRoot, "feeder").size());
    }

    /**
     * The read path walked the whole compilation unit and the write path looked
     * only at the primary class, so a handler on a nested class could be read
     * and then fail to update — returned as a no-op, which reads as success at
     * the MCP layer.
     */
    @Test
    public void aHandlerOnANestedClassCanBeUpdatedNotJustRead() throws Exception {
        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, "feeder");
        Files.createDirectories(mainJava.getParent());
        Files.writeString(mainJava,
            "package com.example.trading.feeder;\n" +
            "\n" +
            "public class Main {\n" +
            "    public static class Inner {\n" +
            "        @EventHandler\n" +
            "        final public void onNested(final Tick message) {\n" +
            "            int a = 1;\n" +
            "        }\n" +
            "    }\n" +
            "}\n");

        assertNotNull("the read path already sees it",
            HandlerIntrospector.getHandler(appRoot, "feeder", "onNested"));

        ChangeSet result = JavaSourceEditor.updateHandler(
            appRoot, "feeder", "onNested", "int a = 2;", false);

        assertFalse("a handler the read path returns must not be a no-op to write",
            result.isNoop());
        assertTrue(result.isApplied());
        assertTrue(readMain("feeder").contains("int a = 2;"));
    }

    // ---- helpers -------------------------------------------------------

    // ---- addHandler: the imports the body needs -----------------------

    /**
     * add_handler imported only the HANDLED message type. A request handler
     * almost always constructs a response, so the generated Main.java named a
     * type it had not imported and could not compile -- and add_handler had no
     * imports parameter either (unlike add_rest_endpoint), so there was no way
     * to supply it. The only remedy was to notice and hand-edit a file you did
     * not write; miss it and the build fails minutes later in generated code.
     */
    @Test
    public void addHandler_importsTheResponseTypeTheBodyBuilds() throws Exception {
        writeEmptyMain("feeder");
        writeTwoMessageModel("feeder");

        JavaSourceEditor.addHandler(appRoot, "feeder", "onGreetRequest", "GreetRequest",
            "final GreetResponse response = GreetResponse.create();\n"
            + "_messageSender.sendReply(message, response);",
            false);

        String written = readMain("feeder");
        assertTrue("the handled type is imported",
            written.contains("import com.example.trading.messages.GreetRequest;"));
        assertTrue("the type the BODY builds is imported too",
            written.contains("import com.example.trading.messages.GreetResponse;"));
    }

    /** Resolution comes from the models, so nothing is ever guessed. */
    @Test
    public void addHandler_doesNotInventAnImportForAnUnknownType() throws Exception {
        writeEmptyMain("feeder");
        writeTwoMessageModel("feeder");

        JavaSourceEditor.addHandler(appRoot, "feeder", "onGreetRequest", "GreetRequest",
            "final Mystery m = Mystery.of(message); System.out.println(m);", false);

        String written = readMain("feeder");
        assertFalse("a name absent from the models must not be imported",
            written.contains("Mystery;"));
    }

    /** imports carries what the models cannot: types from outside them. */
    @Test
    public void addHandler_acceptsExplicitImportsForNonModelTypes() throws Exception {
        writeEmptyMain("feeder");
        writeTwoMessageModel("feeder");

        JavaSourceEditor.addHandler(appRoot, "feeder", "onGreetRequest", "GreetRequest",
            "final List<String> seen = new ArrayList<>(); seen.add(message.toString());",
            java.util.Arrays.asList("java.util.List", "java.util.ArrayList"), false);

        String written = readMain("feeder");
        assertTrue(written.contains("import java.util.List;"));
        assertTrue(written.contains("import java.util.ArrayList;"));
    }

    @Test
    public void addHandler_refusesSomethingThatIsNotAnImport() throws Exception {
        writeEmptyMain("feeder");
        writeTwoMessageModel("feeder");

        try {
            JavaSourceEditor.addHandler(appRoot, "feeder", "onGreetRequest", "GreetRequest",
                "int x = 1;", java.util.Arrays.asList("not a type name!"), false);
            fail("expected a refusal");
        }
        catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("not an import"));
        }
    }

    /** The 6-arg form existing callers use must keep working. */
    @Test
    public void addHandler_sixArgFormStillWorks() throws Exception {
        writeEmptyMain("feeder");
        writeTwoMessageModel("feeder");

        ChangeSet result = JavaSourceEditor.addHandler(
            appRoot, "feeder", "onGreetRequest", "GreetRequest", "int x = 1;", false);
        assertTrue(result.isApplied());
    }

    private void writeTwoMessageModel(String serviceName) throws IOException {
        PhaseBTestSupport.writeMessagesXml(appRoot, serviceName,
            "<model xmlns=\"http://www.neeveresearch.com/schema/x-adml\" "
          + "namespace=\"com.example.trading.messages\">"
          + "<messages>"
          + "<message name=\"GreetRequest\"><fields>"
          + "<field name=\"personName\" type=\"String\" id=\"1\"/></fields></message>"
          + "<message name=\"GreetResponse\"><fields>"
          + "<field name=\"greeting\" type=\"String\" id=\"1\"/></fields></message>"
          + "</messages></model>");
    }

    private void writeEmptyMain(String serviceName) throws IOException {
        Path mainJava = AppIntrospector.resolveMainJavaFile(appRoot, serviceName);
        Files.createDirectories(mainJava.getParent());
        Files.writeString(mainJava,
            "package com.example.trading." + serviceName.replace('-', '.') + ";\n" +
            "\n" +
            "public class Main {\n" +
            "}\n");
    }

    private String readMain(String serviceName) throws IOException {
        return Files.readString(AppIntrospector.resolveMainJavaFile(appRoot, serviceName));
    }
}
