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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.neeve.appbuilder.test.TestAppFactory;

/**
 * RUMI-581: a generated app's PARENT pom manages Jackson, so every module resolves one version.
 *
 * <p>RUMI-569 imported the Jackson BOM in the webservice's own pom. A BOM imported in one module manages only that
 * module, so the -system module (what the XAR and the in-process runner run) still resolved Jersey's 2.15.3. That
 * the generated app actually resolves one version everywhere is ci/verify-generated-app.sh's job (it reads every
 * module's dependency tree); this pins what the scaffolder writes, including into apps generated before the fix.
 */
public class JacksonParentPomTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final Pattern BOM_IMPORT = Pattern.compile(
        "<artifactId>jackson-bom</artifactId>\\s*<version>\\$\\{jackson\\.version\\}</version>\\s*<type>pom</type>\\s*<scope>import</scope>");

    @Test
    public void aNewAppsParentImportsTheJacksonBomFirst() throws Exception {
        final Path app = newApp();
        final String parent = read(app.resolve("pom.xml"));
        assertEquals(ServiceBuilder.JACKSON_VERSION, property(parent, "jackson.version"));
        assertEquals(1, count(BOM_IMPORT, parent));
        assertJacksonBomIsTheFirstManagedImport(parent);
    }

    @Test
    public void webserviceAndAgentDeclareNoJacksonOfTheirOwn() throws Exception {
        final Path app = newApp();
        TestAppFactory.addWebservice(app, "gateway");
        TestAppFactory.addAgent(app, "assistant");
        for (String module : new String[] { "test-demo-gateway", "test-demo-assistant" }) {
            final String pom = read(app.resolve(module).resolve("pom.xml"));
            assertFalse(module + " must not import a Jackson BOM: it would manage that module only",
                        pom.contains("jackson-bom"));
            assertFalse(module + " must not pin jackson.version: the parent's is the one", pom.contains("<jackson.version>"));
        }
        assertEquals("adding services must not add a second import", 1, count(BOM_IMPORT, read(app.resolve("pom.xml"))));
    }

    @Test
    public void addingAWebserviceToAnOlderAppMakesItsParentManageJackson() throws Exception {
        final Path app = olderApp();
        TestAppFactory.addWebservice(app, "gateway");
        final String parent = read(app.resolve("pom.xml"));
        assertEquals(ServiceBuilder.JACKSON_VERSION, property(parent, "jackson.version"));
        assertEquals(1, count(BOM_IMPORT, parent));
        assertJacksonBomIsTheFirstManagedImport(parent);

        // a second service that needs it adds nothing more
        TestAppFactory.addAgent(app, "assistant");
        final String after = read(app.resolve("pom.xml"));
        assertEquals(1, count(BOM_IMPORT, after));
        assertEquals(1, count(Pattern.compile("<jackson\\.version>"), after));
    }

    @Test
    public void addingAnAgentToAnOlderAppMakesItsParentManageJackson() throws Exception {
        // without it the agent's version-less jackson-databind does not resolve at all
        final Path app = olderApp();
        TestAppFactory.addAgent(app, "assistant");
        assertEquals(1, count(BOM_IMPORT, read(app.resolve("pom.xml"))));
    }

    @Test
    public void aDevelopersOwnJacksonVersionIsKept() throws Exception {
        final Path app = olderApp();
        final Path parentPom = app.resolve("pom.xml");
        write(parentPom, read(parentPom).replaceFirst("<properties>\n", "<properties>\n        <jackson.version>2.17.3</jackson.version>\n"));
        TestAppFactory.addWebservice(app, "gateway");
        final String parent = read(parentPom);
        assertEquals("2.17.3", property(parent, "jackson.version"));
        assertEquals(1, count(Pattern.compile("<jackson\\.version>"), parent));
        assertEquals(1, count(BOM_IMPORT, parent));
    }

    @Test
    public void aParentThatAlreadyImportsJacksonIsLeftAlone() throws Exception {
        final Path app = newApp();
        final Path parentPom = app.resolve("pom.xml");
        final String before = read(parentPom);
        ServiceBuilder.ensureParentManagesJackson(parentPom);
        assertEquals(before, read(parentPom));
    }

    @Test
    public void addingAProcessorToAnOlderAppLeavesItsJacksonAlone() throws Exception {
        final Path app = olderApp();
        TestAppFactory.addProcessor(app, "orders");
        assertFalse("a processor needs no Jackson beyond the kernel's, so the app's Jackson is not moved for it",
                    read(app.resolve("pom.xml")).contains("jackson"));
    }

    @Test
    public void aParentWithNoDependencyManagementGetsOne() throws Exception {
        final Path pom = tmp.newFile("pom.xml").toPath();
        write(pom, "<project>\n    <modelVersion>4.0.0</modelVersion>\n\n    <dependencies>\n    </dependencies>\n</project>\n");
        ServiceBuilder.ensureParentManagesJackson(pom);
        final String result = read(pom);
        assertBomIsManagedByTheProject(result);
        assertEquals(ServiceBuilder.JACKSON_VERSION, property(result, "jackson.version"));
        assertTrue(result, Pattern.compile("<dependencyManagement>\\s*<dependencies>\\s*<!--[^>]*-->\\s*<dependency>\\s*"
                                         + "<groupId>com\\.fasterxml\\.jackson</groupId>").matcher(result).find());
        assertTrue("the managed block comes before the dependencies", result.indexOf("<dependencyManagement>")
                   < result.indexOf("\n    <dependencies>"));
    }

    @Test
    public void anEmptyDependencyManagementIsCompletedNotSkipped() throws Exception {
        // review of #44: the next <dependencies> after an empty <dependencyManagement/> is the project's own, where an
        // import-scoped dependency fails the build
        final String result = ensured("<project>\n    <modelVersion>4.0.0</modelVersion>\n    <dependencyManagement/>\n"
            + "    <dependencies>\n        <dependency><groupId>x</groupId><artifactId>y</artifactId></dependency>\n"
            + "    </dependencies>\n</project>\n");
        assertBomIsManagedByTheProject(result);
    }

    @Test
    public void aDependencyManagementWithNoDependenciesGetsThem() throws Exception {
        final String result = ensured("<project>\n    <modelVersion>4.0.0</modelVersion>\n    <dependencyManagement>\n"
            + "    </dependencyManagement>\n    <dependencies>\n    </dependencies>\n</project>\n");
        assertBomIsManagedByTheProject(result);
    }

    @Test
    public void aProfilesDependencyManagementAndAPluginsDependenciesAreNotTheProjects() throws Exception {
        final String result = ensured("<project>\n    <modelVersion>4.0.0</modelVersion>\n    <build>\n        <plugins>\n"
            + "            <plugin>\n                <artifactId>p</artifactId>\n                <configuration>\n"
            + "                    <properties>\n                    </properties>\n                </configuration>\n"
            + "                <dependencies>\n                </dependencies>\n            </plugin>\n        </plugins>\n"
            + "    </build>\n    <profiles>\n        <profile>\n            <id>p</id>\n            <properties>\n"
            + "            </properties>\n            <dependencyManagement>\n                <dependencies>\n"
            + "                </dependencies>\n            </dependencyManagement>\n        </profile>\n    </profiles>\n"
            + "    <dependencies>\n    </dependencies>\n</project>\n");
        assertBomIsManagedByTheProject(result);
        final org.w3c.dom.Document doc = parse(result);
        assertEquals("jackson.version belongs to the project's properties", "project",
                     doc.getElementsByTagName("jackson.version").item(0).getParentNode().getParentNode().getNodeName());
    }

    /** An app as App Builder generated it before RUMI-581: its parent pom does not mention Jackson. */
    private Path olderApp() throws Exception {
        final Path app = newApp();
        final Path parentPom = app.resolve("pom.xml");
        String pom = read(parentPom);
        pom = pom.replaceAll("(?s)\\s*<!-- ONE Jackson for the whole app.*?<jackson\\.version>[^<]*</jackson\\.version>", "");
        pom = pom.replaceAll("(?s)\\s*<!-- First: when two imported BOMs.*?<artifactId>jackson-bom</artifactId>.*?</dependency>", "");
        assertFalse("the older-app fixture still mentions Jackson:\n" + pom, pom.contains("jackson"));
        write(parentPom, pom);
        return app;
    }

    private String ensured(final String pom) throws Exception {
        final Path file = tmp.newFolder().toPath().resolve("pom.xml");
        write(file, pom);
        ServiceBuilder.ensureParentManagesJackson(file);
        return read(file);
    }

    /** Exactly one jackson-bom, and it sits at project/dependencyManagement/dependencies/dependency. */
    private static void assertBomIsManagedByTheProject(final String pom) throws Exception {
        final org.w3c.dom.Document doc = parse(pom);
        final org.w3c.dom.NodeList artifacts = doc.getElementsByTagName("artifactId");
        int boms = 0;
        for (int i = 0; i < artifacts.getLength(); i++) {
            final org.w3c.dom.Node artifact = artifacts.item(i);
            if ("jackson-bom".equals(artifact.getTextContent())) {
                boms++;
                final org.w3c.dom.Node dependency = artifact.getParentNode();
                final org.w3c.dom.Node dependencies = dependency.getParentNode();
                final org.w3c.dom.Node management = dependencies.getParentNode();
                assertEquals(pom, "dependencies", dependencies.getNodeName());
                assertEquals(pom, "dependencyManagement", management.getNodeName());
                assertEquals(pom, "project", management.getParentNode().getNodeName());
            }
        }
        assertEquals(pom, 1, boms);
    }

    private static org.w3c.dom.Document parse(final String xml) throws Exception {
        return javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(new java.io.ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private Path newApp() throws Exception {
        return TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false)
                             .scaffoldAt(tmp.newFolder().toPath());
    }

    /** The jackson-bom import precedes every other import in the parent's dependencyManagement. */
    private static void assertJacksonBomIsTheFirstManagedImport(final String parent) {
        final int dm = parent.indexOf("<dependencyManagement>");
        assertTrue("no dependencyManagement", dm >= 0);
        final Matcher firstArtifact = Pattern.compile("<artifactId>([^<]+)</artifactId>").matcher(parent);
        assertTrue(firstArtifact.find(dm));
        assertEquals("the first managed import wins, so Jackson's must come first", "jackson-bom", firstArtifact.group(1));
    }

    private static String property(final String pom, final String name) {
        final Matcher m = Pattern.compile("<" + Pattern.quote(name) + ">([^<]+)</" + Pattern.quote(name) + ">").matcher(pom);
        String value = null;
        if (m.find()) {
            value = m.group(1).trim();
        }
        return value;
    }

    private static int count(final Pattern pattern, final String text) {
        final Matcher m = pattern.matcher(text);
        int n = 0;
        while (m.find()) {
            n++;
        }
        return n;
    }

    private static String read(final Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static void write(final Path file, final String text) throws IOException {
        Files.write(file, text.getBytes(StandardCharsets.UTF_8));
    }
}
