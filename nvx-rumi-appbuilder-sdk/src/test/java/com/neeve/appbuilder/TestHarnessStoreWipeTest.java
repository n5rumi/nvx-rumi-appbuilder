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

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * A generated app's in-process tests must start from empty stores (RUMI-573).
 *
 * <p>The generated test profile puts each XVM's store under {@code ${ROOT_DIR}/store/<xvm>}, while the
 * generated {@code AbstractTest} used to wipe only {@code rdat}, so every run recovered the previous
 * run's state. That made test results depend on run history: a count read the previous runs' totals,
 * and recovered stores triggered a platform sequence-number bug that dropped messages. This pins the
 * harness's wipe to the directory the test profile actually stores into.
 */
public class TestHarnessStoreWipeTest {

    private static final String APP = "src/main/resources/templates/maven/app/{{ParentArtifactId}}/{{SystemArtifactId}}/";

    @Test
    public void harnessWipesTheDirectoryTheTestProfileStoresInto() throws IOException {
        final String config = read(APP + "conf/config.xml");
        final String profile = section(config, "<profile name=\"test\">", "</profile>");
        assertNotNull("the generated config has a test profile", profile);
        final String rootDir = value(profile, "ROOT_DIR");
        final String storeLocation = value(profile, "SERVICE_STORE_LOCATION");
        assertNotNull("the test profile sets ROOT_DIR", rootDir);
        assertNotNull("the test profile sets SERVICE_STORE_LOCATION", storeLocation);
        assertTrue("the test profile's stores live under ${ROOT_DIR}/store/ (was: " + storeLocation + "); "
                   + "if this moves, move the AbstractTest wipe with it",
                   storeLocation.startsWith("${ROOT_DIR}/store/"));
        assertTrue("the harness's test root is the test profile's ROOT_DIR (target/testbed)", "target/testbed".equals(rootDir));

        final String harness = read(APP + "src/test/java/{{AppPackagePath}}/AbstractTest.java");
        assertTrue("AbstractTest wipes target/testbed/store before the run",
                   Pattern.compile("new File\\(testRoot, \"store\"\\)[\\s\\S]{0,120}UtlFile\\.deleteDirectory\\(store\\)").matcher(harness).find());
        assertTrue("AbstractTest still wipes rdat", harness.contains("UtlFile.deleteDirectory(rdat)"));
        // ROOT_DIR is relative in the test profile, so without this the store follows the JVM's working
        // directory while the wipe follows basedir (code review of PR #41).
        assertTrue("AbstractTest pins the BARE ROOT_DIR to the testbed root it wipes",
                   harness.contains("env.setProperty(\"ROOT_DIR\", getTestbedRoot().getCanonicalPath())"));
        final String runner = read(APP + "src/main/java/{{AppPackagePath}}/InProcessRun.java");
        assertTrue("InProcessRun pins the BARE ROOT_DIR to its own run root",
                   runner.contains("env.setProperty(\"ROOT_DIR\", runRoot.getCanonicalPath())"));
        // The profile's own <ROOT_DIR> wins over x.env.ROOT_DIR, so that form is silently ignored: the store
        // stays wherever the profile's relative path resolves (verified on a generated app, PR #41).
        assertTrue("neither pins ROOT_DIR through x.env, which the test profile overrides",
                   !harness.contains("\"x.env.ROOT_DIR\"") && !runner.contains("\"x.env.ROOT_DIR\""));
    }

    private static String read(final String relative) throws IOException {
        final String basedir = System.getProperty("basedir");
        final File file = new File(basedir != null ? new File(basedir) : new File("."), relative);
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static String section(final String text, final String start, final String end) {
        final int from = text.indexOf(start);
        String result = null;
        if (from >= 0) {
            final int to = text.indexOf(end, from);
            result = to >= 0 ? text.substring(from, to) : null;
        }
        return result;
    }

    private static String value(final String xml, final String element) {
        final Matcher m = Pattern.compile("<" + Pattern.quote(element) + ">([^<]+)</" + Pattern.quote(element) + ">").matcher(xml);
        String result = null;
        if (m.find()) {
            result = m.group(1).trim();
        }
        return result;
    }
}
