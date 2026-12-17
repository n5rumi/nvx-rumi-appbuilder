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
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * A generated app's server-stack and Jackson pins must equal the App Builder REST service's own.
 *
 * <p>The template pom is the pom of GENERATED apps, so it ships to users, yet nothing tied its pins
 * to the REST service's. Jetty drifted nine patch releases behind unnoticed (RUMI-381), and the
 * generated webservice was left on a jackson-databind with known advisories that Dependabot could
 * not see, because it arrived transitively (RUMI-569). A security bump that moves one pom and not
 * the other now fails the build. RUMI-581 moved the Jackson pin to the app's parent pom, because in the webservice's
 * pom it managed only that module and the app's -system module still shipped Jersey's 2.15.3.
 */
public class TemplatePinSyncTest {

    private static final String PARENT = "src/main/resources/templates/maven/app/{{ParentArtifactId}}/pom.xml";
    private static final String WEBSERVICE = "src/main/resources/templates/maven/service/webservice/sr/{{ServiceArtifactId}}/pom.xml";
    private static final String AGENT = "src/main/resources/templates/maven/service/agent/sr/{{ServiceArtifactId}}/pom.xml";

    @Test
    public void webserviceTemplateJettyMatchesTheRestService() throws IOException {
        final String rest = read(new File(sdkDir(), "../nvx-rumi-appbuilder-rest/pom.xml"));
        final String template = read(new File(sdkDir(), WEBSERVICE));
        assertNotNull("the REST service pom no longer declares jetty.version", property(rest, "jetty.version"));
        assertEquals("jetty.version in the webservice template must equal the REST service's: bump both together",
                     property(rest, "jetty.version"), property(template, "jetty.version"));
    }

    @Test
    public void parentTemplateJacksonMatchesTheRestService() throws IOException {
        // RUMI-581: the app's PARENT pins Jackson for every module; a pin in one service's pom reached only that module.
        final String rest = read(new File(sdkDir(), "../nvx-rumi-appbuilder-rest/pom.xml"));
        final String parent = read(new File(sdkDir(), PARENT));
        assertNotNull("the REST service pom no longer declares jackson.version", property(rest, "jackson.version"));
        assertEquals("jackson.version in the app's parent template must equal the REST service's: bump both together",
                     property(rest, "jackson.version"), property(parent, "jackson.version"));
        assertEquals("ServiceBuilder.JACKSON_VERSION (what an older app's parent is given) must equal the parent template's",
                     property(parent, "jackson.version"), ServiceBuilder.JACKSON_VERSION);
    }

    @Test
    public void parentTemplateAlignsEveryJacksonModule() throws IOException {
        // Pinning databind alone leaves core, annotations and the Jakarta modules at Jersey's version.
        assertTrue("the parent template must import jackson-bom at ${jackson.version}",
                   Pattern.compile("<artifactId>jackson-bom</artifactId>\\s*<version>\\$\\{jackson.version\\}</version>\\s*<type>pom</type>\\s*<scope>import</scope>")
                          .matcher(read(new File(sdkDir(), PARENT))).find());
    }

    @Test
    public void serviceTemplatesLeaveJacksonToTheParent() throws IOException {
        // A second pin in a service would be a second place to forget on the next bump, and would manage only that module.
        for (String path : new String[] { WEBSERVICE, AGENT }) {
            final String pom = read(new File(sdkDir(), path));
            assertFalse(path + " must not declare jackson.version", pom.contains("<jackson.version>"));
            assertFalse(path + " must not import jackson-bom", pom.contains("jackson-bom"));
        }
    }

    private static File sdkDir() {
        final String basedir = System.getProperty("basedir");
        return basedir != null ? new File(basedir) : new File(".");
    }

    private static String read(final File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static String property(final String pom, final String name) {
        final Matcher m = Pattern.compile("<" + Pattern.quote(name) + ">([^<]+)</" + Pattern.quote(name) + ">").matcher(pom);
        String value = null;
        if (m.find()) {
            value = m.group(1).trim();
        }
        return value;
    }
}
