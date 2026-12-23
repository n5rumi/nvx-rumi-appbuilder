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
import com.neeve.appbuilder.test.TestAppFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** RUMI-642: a service's purpose, the one hand-written part of what agents are told about it (option b). */
public class ServicePurposeEditorTest {
    private Path tempDir;
    private Path appRoot;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("purpose-");
        appRoot = TestAppFactory.newApp("demo").packageName("com.example.demo").scaffoldAt(tempDir);
        TestAppFactory.addProcessor(appRoot, "orders");
        TestAppFactory.addDriver(appRoot, "feeder");
    }

    @After
    public void tearDown() throws Exception {
        TestAppFactory.deleteRecursive(tempDir);
    }

    @Test
    public void anyServiceTypeCanHaveAPurposeSetReadAndCleared() throws Exception {
        assertNull(ServicePurposeEditor.getPurpose(appRoot, "orders"));
        ChangeSet set = ServicePurposeEditor.setPurpose(appRoot, "orders", "  Takes orders and tracks them to settlement. ", false);
        assertFalse(set.isNoop());
        assertEquals("Takes orders and tracks them to settlement.", ServicePurposeEditor.getPurpose(appRoot, "orders"));
        assertTrue(ServicePurposeEditor.setPurpose(appRoot, "orders", "Takes orders and tracks them to settlement.", false).isNoop());
        ServicePurposeEditor.setPurpose(appRoot, "feeder", "Feeds market prices in.", false);
        assertEquals("Feeds market prices in.", ServicePurposeEditor.getPurpose(appRoot, "feeder"));
        ServicePurposeEditor.setPurpose(appRoot, "orders", null, false);
        assertNull(ServicePurposeEditor.getPurpose(appRoot, "orders"));
    }

    @Test
    public void aPurposeIsRefusedWholeNeverStoredCut() throws Exception {
        ServicePurposeEditor.setPurpose(appRoot, "orders", "Takes orders.", false);
        assertRefused("x".repeat(ServicePurposeEditor.MAX_LENGTH + 1), "at most");
        assertRefused("Takes orders.\n\nAnd much more.", "one paragraph");
        assertRefused("Takes orders. api_key=abc123", "secret");
        assertRefused("Calls the bank with Bearer eyJhbGciOiJIUzI1NiJ9xyz", "secret");
        assertRefused("Uses sk-ant-0123456789abcdef0123456789abcdef to call", "secret");
        assertEquals("a refusal leaves the old purpose", "Takes orders.", ServicePurposeEditor.getPurpose(appRoot, "orders"));
        try {
            ServicePurposeEditor.setPurpose(appRoot, "nope", "x", false);
            fail("an unknown service is refused");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("not found"));
        }
    }

    private void assertRefused(String purpose, String expected) throws Exception {
        try {
            ServicePurposeEditor.setPurpose(appRoot, "orders", purpose, false);
            fail("expected a refusal containing '" + expected + "'");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(expected));
        }
    }
}
