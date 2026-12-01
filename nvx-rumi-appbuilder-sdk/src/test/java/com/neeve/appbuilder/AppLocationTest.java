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

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.neeve.appbuilder.test.AppBuilderAssertions;
import com.neeve.appbuilder.test.TestAppFactory;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/**
 * RUMI-531: an app is wherever it was found, not wherever its {@code .rumi}
 * says it was created.
 *
 * <p>The stored {@code appDir} is what the creator typed. The CLI quickstart
 * default is {@code "."}, and resolving that again against the caller's
 * working directory aimed every write somewhere else: {@code service add}
 * from inside the app failed with "{@code <root>/<root>} is not a valid Rumi
 * application root". A moved, cloned or renamed app broke the same way with
 * an absolute value.
 */
public class AppLocationTest {

    private Path tempDir;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("app-location-");
    }

    @After
    public void tearDown() throws IOException {
        TestAppFactory.deleteRecursive(tempDir);
    }

    @Test
    public void aRelativeStoredAppDirDoesNotRedirectWrites() throws Exception {
        Path appRoot = TestAppFactory.newApp("quick").scaffoldAt(tempDir.resolve("created"));
        rewriteStoredAppDir(appRoot, ".");

        ApplicationBuilder.AppParams params = ApplicationBuilder.AppParams.read(appRoot);
        assertEquals(appRoot.toAbsolutePath().normalize().toString(), params.getAppRoot());
        assertEquals(appRoot.toAbsolutePath().normalize().getParent().toString(), params.getAppDir());

        assertEquals("the AppDir token follows the real location, not the stored value",
                     params.getAppDir(), params.getTokenMap().get(TokenUtils.toToken("AppDir")));

        TestAppFactory.addProcessor(appRoot, "probe");
        AppBuilderAssertions.assertServiceExists(appRoot, "probe");
    }

    @Test
    public void aMovedAndRenamedAppIsEditedWhereItNowIs() throws Exception {
        Path original = TestAppFactory.newApp("orders").scaffoldAt(tempDir.resolve("before"));
        Path moved = tempDir.resolve("after").resolve("renamed-by-hand");
        Files.createDirectories(moved.getParent());
        Files.move(original, moved);

        ApplicationBuilder.AppParams params = ApplicationBuilder.AppParams.read(moved);
        assertEquals(moved.toAbsolutePath().normalize().toString(), params.getAppRoot());

        TestAppFactory.addProcessor(moved, "probe");
        AppBuilderAssertions.assertServiceExists(moved, "probe");
        assertFalse("nothing may be written at the old location", Files.exists(original));
    }

    @Test
    public void createRecordsTheAppDirAbsoluteAndNormalised() throws Exception {
        Path appRoot = TestAppFactory.newApp("abs").scaffoldAt(tempDir.resolve("x").resolve("..").resolve("y"));

        String stored = readStoredJson(appRoot).get("appDir").getAsString();
        assertEquals(tempDir.resolve("y").toAbsolutePath().normalize().toString(), stored);
    }

    @Test
    public void anEmptyRumiFileIsRefusedByName() throws Exception {
        Path appRoot = Files.createDirectories(tempDir.resolve("truncated"));
        Files.createFile(appRoot.resolve(".rumi"));
        try {
            ApplicationBuilder.AppParams.read(appRoot);
            fail("expected IllegalArgumentException");
        }
        catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(".rumi is empty or unreadable"));
        }
    }

    private static JsonObject readStoredJson(Path appRoot) throws IOException {
        String json = new String(Files.readAllBytes(appRoot.resolve(".rumi")), StandardCharsets.UTF_8);
        return new Gson().fromJson(json, JsonObject.class);
    }

    private static void rewriteStoredAppDir(Path appRoot, String appDir) throws IOException {
        JsonObject json = readStoredJson(appRoot);
        json.addProperty("appDir", appDir);
        Files.write(appRoot.resolve(".rumi"), new Gson().toJson(json).getBytes(StandardCharsets.UTF_8));
    }
}
