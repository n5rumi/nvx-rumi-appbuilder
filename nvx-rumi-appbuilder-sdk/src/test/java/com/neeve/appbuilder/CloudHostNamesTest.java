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

import com.neeve.appbuilder.test.TestAppFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * RUMI-701 (Girish, 2026-12-28): in the cloud profile each container's host is the container's own name plus the zone,
 * with dashes, never dots. A deployment launches one server per host, named after it, and Hetzner and Civo refuse a
 * dotted name on a server that publishes a port.
 */
public class CloudHostNamesTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void everyContainersCloudHostIsItsOwnNameWithDashes() throws Exception {
        Path app = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false).scaffoldAt(tmp.getRoot().toPath());
        TestAppFactory.addProcessor(app, "order-processor", ServiceBuilder.ServiceHAModel.STATE_REPLICATION, true, 1);
        TestAppFactory.addWebservice(app, "gateway");
        TestAppFactory.addDriver(app, "feeder");
        TestAppFactory.addConnector(app, "sink");
        TestAppFactory.addAgent(app, "assistant");
        TestAppFactory.addCredentialService(app, "vault");
        String xml = Files.readString(app.resolve("test-demo-system/conf/config.xml"));
        String cloud = xml.substring(xml.indexOf("<profile name=\"cloud\""));
        cloud = cloud.substring(0, cloud.indexOf("</profile>"));
        // each container's own body only: a template has no host, and must not borrow the next container's
        Matcher xvm = Pattern.compile("(?s)<xvm\\b[^>]*\\bname=\"([^\"]+)\"[^>]*>(.*?)</xvm>").matcher(cloud);
        Pattern host = Pattern.compile("<SERVICE_HOST>([^<]+)</SERVICE_HOST>");
        Pattern replicator = Pattern.compile("<SERVICE_CLUSTER_REPLICATOR_LOCALIFADDR>([^<]+)</SERVICE_CLUSTER_REPLICATOR_LOCALIFADDR>");
        int seen = 0;
        while (xvm.find()) {
            Matcher h = host.matcher(xvm.group(2));
            if (h.find()) {
                String expected = xvm.group(1) + ".${demo.zone::rumi.local}";
                assertEquals("host of " + xvm.group(1), expected, h.group(1));
                Matcher r = replicator.matcher(xvm.group(2));
                assertTrue("replicator address of " + xvm.group(1), r.find());
                assertEquals("replicator address of " + xvm.group(1), expected, r.group(1));
                assertFalse("no dots before the zone: " + xvm.group(1), xvm.group(1).contains("."));
                seen++;
            }
        }
        // order-processor x2 (clustered), gateway, feeder, sink, assistant, vault
        assertEquals("every container is checked", 7, seen);
        assertTrue(cloud, cloud.contains("<SERVICE_HOST>demo-order-processor-1-2.${demo.zone::rumi.local}</SERVICE_HOST>"));
        assertTrue(cloud, cloud.contains("<SERVICE_HOST>demo-feeder-1.${demo.zone::rumi.local}</SERVICE_HOST>"));
    }
}
