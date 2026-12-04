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
package com.neeve.appbuilder.rest.dto;

import com.neeve.appbuilder.ApplicationBuilder;
import com.neeve.appbuilder.BuildVersions;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * RUMI-534: {@code create_app} without a Rumi version scaffolds against the
 * version this App Builder was built and gated on.
 *
 * <p>It used to be required with no guidance, so an agent had to invent one;
 * a clean-room run went to the docs and picked 4.0.4.
 */
public class AppParamsRequestDefaultsTest {

    private static AppParamsRequest request(String rumiVersion, String bindingsVersion) {
        return new AppParamsRequest("demo", System.getProperty("java.io.tmpdir"), "com.demo", "com.demo", "demo",
                                    rumiVersion, bindingsVersion, null, null, null, null, null, null);
    }

    @Test
    public void anUnsetRumiVersionIsTheOneThisBuilderWasBuiltAgainst() {
        ApplicationBuilder.AppParams params = request(null, null).toSdk();
        assertEquals(BuildVersions.rumiVersion(), params.getRumiVersion());
        assertEquals("bindings follow the defaulted Rumi version",
                     BuildVersions.rumiVersion(), params.getRumiBindingsVersion());
    }

    @Test
    public void aBlankVersionIsTreatedAsUnset() {
        ApplicationBuilder.AppParams params = request(" ", "").toSdk();
        assertEquals(BuildVersions.rumiVersion(), params.getRumiVersion());
        assertEquals(BuildVersions.rumiVersion(), params.getRumiBindingsVersion());
        ApplicationBuilder.AppParams mgmt = new AppParamsRequest("demo", System.getProperty("java.io.tmpdir"), "com.demo",
                                                                 "com.demo", "demo", null, null, "", null, null, null, null, null).toSdk();
        assertEquals(BuildVersions.managementVersion(), mgmt.getRumiMgmtVersion());
    }

    @Test
    public void anExplicitRumiVersionIsKept() {
        ApplicationBuilder.AppParams params = request("4.0.640", null).toSdk();
        assertEquals("4.0.640", params.getRumiVersion());
        assertEquals("4.0.640", params.getRumiBindingsVersion());
    }

    @Test
    public void anExplicitBindingsVersionIsKept() {
        ApplicationBuilder.AppParams params = request(null, "4.0.99").toSdk();
        assertEquals(BuildVersions.rumiVersion(), params.getRumiVersion());
        assertEquals("4.0.99", params.getRumiBindingsVersion());
    }
}
