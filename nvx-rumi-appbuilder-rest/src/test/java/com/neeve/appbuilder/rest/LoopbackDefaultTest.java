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
package com.neeve.appbuilder.rest;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * RUMI-532: the REST service listens on loopback unless told otherwise.
 *
 * <p>It is a local tool, and every consumer (the Dev
 * MCP and the Sutra and Support agents behind it) calls it on 127.0.0.1. The default lives in two
 * places, the shipped {@code conf/config.xml} and the code's fallback, and
 * both are checked here so neither drifts back. The install smoke
 * ({@code install-bundle/install_smoke.sh}) checks the live sockets.
 */
public class LoopbackDefaultTest {

    private static final Path CONFIG = Paths.get("conf", "config.xml");

    private static String defaultOf(String config, String variable) {
        final Matcher m = Pattern.compile("\\$\\{" + variable + "::([^}]*)\\}").matcher(config);
        assertTrue(variable + " is no longer substituted in " + CONFIG, m.find());
        return m.group(1);
    }

    @Test
    public void theShippedConfigBindsHttpAndTheAcceptorToLoopback() throws Exception {
        final String config = new String(Files.readAllBytes(CONFIG), StandardCharsets.UTF_8);
        assertEquals("REST HTTP host", "127.0.0.1", defaultOf(config, "RUMI_APPBUILDER_REST_HOST"));
        assertEquals("Rumi acceptor host", "127.0.0.1", defaultOf(config, "RUMI_APPBUILDER_ACCEPTOR_HOST"));
    }

    @Test
    public void theCodeFallbackIsLoopbackToo() {
        assertEquals("127.0.0.1", Main.DEFAULT_HOST);
    }
}
