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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.neeve.appbuilder.model.CompileError;
import com.neeve.appbuilder.model.CompileResult;
import com.neeve.appbuilder.model.ErrorAttribution;
import com.neeve.appbuilder.model.FieldDef;
import com.neeve.appbuilder.test.TestAppFactory;

/**
 * RUMI-416: a failed compile is reported as structured errors (AC2), attributed to the model element that
 * produced them (AC4). The fixtures are REAL Maven output from three ways a generated app breaks, captured
 * from the same app this test scaffolds, with the app's path replaced by {@code @APP@}.
 */
public class CompileVerdictTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path app;
    private Path roeModel;

    @Before
    public void scaffold() throws Exception {
        app = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false).scaffoldAt(tmp.getRoot().toPath());
        TestAppFactory.addProcessor(app, "orders");
        MessageEditor.addMessage(app, "orders", FieldEditor.ModelScope.ROE_MESSAGES, "NewOrder",
            Arrays.asList(new FieldDef("orderId", "String", Map.of()), new FieldDef("qty", "Integer", Map.of())), false);
        roeModel = app.resolve("test-demo-roe/src/main/models/com/example/demo/roe/messages.xml");
        assertTrue("the scaffolded app has the ROE model the fixtures name", Files.isRegularFile(roeModel));
    }

    @Test
    public void handlerUsingARenamedFieldIsAttributedToTheMessage() throws Exception {
        editModel("name=\"qty\"", "name=\"quantity\""); // the model change the fixture was captured after
        final List<CompileError> errors = verdict("renamed.log").getErrors();
        assertEquals("one error, de-duplicated (Maven prints each javac error twice)", 1, errors.size());
        final CompileError e = errors.get(0);
        assertEquals("test-demo-orders", e.getModule());
        assertEquals("test-demo-orders/src/main/java/com/example/demo/orders/Main.java", e.getFile());
        assertEquals(Integer.valueOf(47), e.getLine());
        assertEquals(Integer.valueOf(61), e.getColumn());
        assertEquals("cannot find symbol", e.getMessage());
        assertTrue(e.getDetails().contains("symbol:   method getQty()"));
        assertFalse(e.isGenerated());
        final ErrorAttribution a = e.getAttribution();
        assertNotNull("attributed to the model", a);
        assertEquals("test-demo-roe/src/main/models/com/example/demo/roe/messages.xml", a.getModelFile());
        assertEquals("message", a.getKind());
        assertEquals("NewOrder", a.getType());
        assertEquals("qty", a.getField());
        assertTrue(a.getNote(), a.getNote().contains("has no field 'qty'") && a.getNote().contains("orderId, quantity"));
    }

    @Test
    public void anAppNamedThroughASymlinkStillGetsRelativeFilesAndModules() throws Exception {
        // Maven prints canonical paths (/private/var/... on macOS); a caller may name the app through a
        // symlink (/var/...). Found by verify-mcp-end-to-end.sh: module came back null and file absolute.
        editModel("name=\"qty\"", "name=\"quantity\"");
        final Path link = tmp.getRoot().toPath().resolve("linked-app");
        Files.createSymbolicLink(link, app.toRealPath());
        final List<String> lines;
        try (InputStream in = getClass().getResourceAsStream("/compile/renamed.log")) {
            lines = Arrays.asList(new String(in.readAllBytes(), StandardCharsets.UTF_8)
                                      .replace("@APP@", app.toRealPath().toString()).split("\n"));
        }
        final List<CompileError> errors = AppCompiler.verdict(link, null, true, 1, 0, lines).getErrors();
        assertEquals("one error: the goal-failure line is recognised as the same module", 1, errors.size());
        assertEquals("test-demo-orders", errors.get(0).getModule());
        assertEquals("test-demo-orders/src/main/java/com/example/demo/orders/Main.java", errors.get(0).getFile());
        assertNotNull(errors.get(0).getAttribution());
        assertEquals("test-demo-roe/src/main/models/com/example/demo/roe/messages.xml", errors.get(0).getAttribution().getModelFile());
    }

    @Test
    public void errorInGeneratedCodeIsAttributedToTheFieldThatProducedIt() throws Exception {
        editModel("name=\"qty\" type=\"Integer\"", "name=\"created\" type=\"Integer\"");
        final List<CompileError> errors = verdict("flagname.log").getErrors();
        assertEquals(1, errors.size());
        final CompileError e = errors.get(0);
        assertEquals("test-demo-roe", e.getModule());
        assertTrue(e.getFile(), e.getFile().startsWith("test-demo-roe/target/generated-sources/rumi/adm/"));
        assertTrue("flagged as generated code", e.isGenerated());
        final ErrorAttribution a = e.getAttribution();
        assertNotNull(a);
        assertEquals("NewOrder", a.getType());
        assertEquals("the generated accessor clearCreated() names the field", "created", a.getField());
        assertTrue(a.getNote(), a.getNote().contains("Do not edit the generated file"));
    }

    @Test
    public void codeGeneratorRejectionIsAttributedToTheModelFileAndField() throws Exception {
        final List<CompileError> errors = verdict("badtype.log").getErrors();
        assertEquals(1, errors.size());
        final CompileError e = errors.get(0);
        assertEquals("test-demo-roe/src/main/models/com/example/demo/roe/messages.xml", e.getFile());
        assertEquals(Integer.valueOf(9), e.getLine());
        assertTrue(e.getMessage(), e.getMessage().startsWith("Code generation failed: unknown type 'NoSuchType'"));
        final ErrorAttribution a = e.getAttribution();
        assertNotNull(a);
        assertEquals("message", a.getKind());
        assertEquals("NewOrder", a.getType());
        assertEquals("qty", a.getField());
    }

    @Test
    public void anErrorNotTracedToTheModelIsLeftUnattributed() throws Exception {
        final List<String> lines = Arrays.asList(
            "[ERROR] " + app.resolve("test-demo-orders/src/main/java/com/example/demo/orders/Main.java") + ":[10,5] ';' expected");
        final List<CompileError> errors = AppCompiler.verdict(app, null, true, 1, 0, lines).getErrors();
        assertEquals(1, errors.size());
        assertNull("never guessed", errors.get(0).getAttribution());
    }

    @Test
    public void aFailureWithNoFileStillSaysWhatFailed() throws Exception {
        final List<String> lines = Arrays.asList(
            "[ERROR] Failed to execute goal on project test-demo-orders: Could not resolve dependencies for project com.example:test-demo-orders:jar:1.0.0-SNAPSHOT");
        final CompileResult r = AppCompiler.verdict(app, "orders", true, 1, 0, lines);
        assertFalse(r.isSuccess());
        assertEquals("orders", r.getScope());
        assertEquals(1, r.getErrors().size());
        assertEquals("test-demo-orders", r.getErrors().get(0).getModule());
        assertTrue(r.getErrors().get(0).getMessage().startsWith("Could not resolve dependencies"));
    }

    @Test
    public void aFailureNothingCouldBeReadFromReturnsTheOutputTail() throws Exception {
        final CompileResult r = AppCompiler.verdict(app, null, true, 1, 0, Arrays.asList("something odd", "BUILD FAILURE"));
        assertFalse(r.isSuccess());
        assertTrue(r.getErrors().isEmpty());
        assertEquals(Arrays.asList("something odd", "BUILD FAILURE"), r.getOutputTail());
    }

    @Test
    public void aTimeoutIsAFailureAndSaysSo() throws Exception {
        final CompileResult r = AppCompiler.verdict(app, null, false, -1, 600_000, Collections.<String>emptyList());
        assertFalse(r.isSuccess());
        assertTrue(r.isTimedOut());
    }

    @Test
    public void successHasNoErrors() throws Exception {
        final CompileResult r = AppCompiler.verdict(app, null, true, 0, 1_000, Arrays.asList("[ERROR] stale noise"));
        assertTrue(r.isSuccess());
        assertTrue(r.getErrors().isEmpty());
        assertTrue(r.getOutputTail().isEmpty());
    }

    @Test(expected = IllegalArgumentException.class)
    public void compilingSomethingThatIsNotAnAppIsRefused() throws Exception {
        AppCompiler.compile(tmp.newFolder("empty").toPath(), null, 1_000);
    }

    private CompileResult verdict(final String fixture) throws IOException {
        final List<String> lines;
        try (InputStream in = getClass().getResourceAsStream("/compile/" + fixture)) {
            lines = Arrays.asList(new String(in.readAllBytes(), StandardCharsets.UTF_8)
                                      .replace("@APP@", app.toAbsolutePath().normalize().toString()).split("\n"));
        }
        final CompileResult r = AppCompiler.verdict(app, null, true, 1, 0, lines);
        assertFalse(r.isSuccess());
        return r;
    }

    private void editModel(final String from, final String to) throws IOException {
        final String xml = new String(Files.readAllBytes(roeModel), StandardCharsets.UTF_8);
        assertTrue("the model has " + from, xml.contains(from));
        Files.write(roeModel, xml.replace(from, to).getBytes(StandardCharsets.UTF_8));
    }
}
