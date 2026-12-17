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
 * The generated webservice's server-stack pins must equal the App Builder REST service's own.
 *
 * <p>The template pom is the pom of GENERATED apps, so it ships to users, yet nothing tied its pins
 * to the REST service's. Jetty drifted nine patch releases behind unnoticed (RUMI-381), and the
 * generated webservice was left on a jackson-databind with known advisories that Dependabot could
 * not see, because it arrived transitively (RUMI-569). A security bump that moves one pom and not
 * the other now fails the build.
 */
public class TemplatePinSyncTest {

    private static final String[] SYNCED = { "jackson.version", "jetty.version" };

    @Test
    public void webserviceTemplatePinsMatchTheRestService() throws IOException {
        final String rest = read(new File(sdkDir(), "../nvx-rumi-appbuilder-rest/pom.xml"));
        final String template = read(new File(sdkDir(),
            "src/main/resources/templates/maven/service/webservice/sr/{{ServiceArtifactId}}/pom.xml"));
        for (String property : SYNCED) {
            final String restValue = property(rest, property);
            final String templateValue = property(template, property);
            assertNotNull("the REST service pom no longer declares " + property, restValue);
            assertNotNull("the webservice template pom no longer declares " + property, templateValue);
            assertEquals(property + " in the webservice template must equal the REST service's: bump both together",
                         restValue, templateValue);
        }
    }

    @Test
    public void agentTemplateJacksonMatchesTheRestService() throws IOException {
        // RUMI-557: the agent's connector parses the agent process's JSON lines with Jackson, pinned the same way.
        final String rest = read(new File(sdkDir(), "../nvx-rumi-appbuilder-rest/pom.xml"));
        final String agent = read(new File(sdkDir(),
            "src/main/resources/templates/maven/service/agent/sr/{{ServiceArtifactId}}/pom.xml"));
        assertEquals("jackson.version in the agent template must equal the REST service's: bump both together",
                     property(rest, "jackson.version"), property(agent, "jackson.version"));
    }

    @Test
    public void webserviceTemplateAlignsEveryJacksonModule() throws IOException {
        final String template = read(new File(sdkDir(),
            "src/main/resources/templates/maven/service/webservice/sr/{{ServiceArtifactId}}/pom.xml"));
        // Pinning databind alone leaves core, annotations and the Jakarta modules at Jersey's version.
        assertTrue("the webservice template must import jackson-bom at ${jackson.version}",
                   Pattern.compile("<artifactId>jackson-bom</artifactId>\\s*<version>\\$\\{jackson.version\\}</version>\\s*<type>pom</type>\\s*<scope>import</scope>")
                          .matcher(template).find());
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
