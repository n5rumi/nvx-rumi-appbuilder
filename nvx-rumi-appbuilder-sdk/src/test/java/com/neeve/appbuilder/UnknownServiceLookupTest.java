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
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Path;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** RUMI-685: a read-only lookup refuses a service the app does not have, rather than answering "none" for a typo. */
public class UnknownServiceLookupTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path app;

    @Before
    public void scaffold() throws Exception {
        app = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false).scaffoldAt(tmp.getRoot().toPath());
        TestAppFactory.addProcessor(app, "orders");
    }

    interface Lookup {
        void run() throws Exception;
    }

    private static void refused(String what, Lookup lookup) throws Exception {
        try {
            lookup.run();
            fail(what + " answered for a service that does not exist");
        } catch (IllegalArgumentException expected) {
            assertTrue(what + ": " + expected.getMessage(), expected.getMessage().contains("service 'ordrs' not found"));
        }
    }

    @Test
    public void everyReadOnlyLookupRefusesAnUnknownService() throws Exception {
        refused("getPurpose", () -> ServicePurposeEditor.getPurpose(app, "ordrs"));
        refused("getAllowedEngines", () -> EngineAccessEditor.getAllowedEngines(app, "ordrs"));
        refused("getAgentConnections", () -> AgentConnectionsEditor.getAgentConnections(app, "ordrs"));
        refused("listCredentialUses", () -> CredentialUseEditor.listCredentialUses(app, "ordrs"));
        refused("listRequestReplyTargets", () -> RequestReplyEditor.listRequestReplyTargets(app, "ordrs"));
        // a service that exists still answers "none"
        assertNull(ServicePurposeEditor.getPurpose(app, "orders"));
        assertTrue(RequestReplyEditor.listRequestReplyTargets(app, "orders").isEmpty());
    }
}
