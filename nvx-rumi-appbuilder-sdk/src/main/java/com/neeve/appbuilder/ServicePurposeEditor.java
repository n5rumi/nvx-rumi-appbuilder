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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * A service's purpose (RUMI-642, Girish's option b): a sentence or two, for any service type, saying what the service
 * is for. It is the only part of a service's description written by hand: an agent allowed to call the service is
 * shown it beside what the models say (the api.xml operations and the ROE documentation of their messages), so nothing
 * else can drift from the code. Stored in {@code src/main/purpose.txt} in the service's module, which an agent's build
 * copies.
 *
 * <p>Checked when written, and refused whole, never stored cut: at most {@link #MAX_LENGTH} characters, one paragraph,
 * and nothing that looks like a secret, since it reaches agents' context as written.
 */
public final class ServicePurposeEditor {
    private ServicePurposeEditor() {}

    /** A purpose is a sentence or two, not a document. */
    public static final int MAX_LENGTH = 500;
    static final String FILE = "src/main/purpose.txt";

    /** Long runs that look like keys or tokens, and the usual ways a credential is written down. */
    private static final Pattern SECRET = Pattern.compile(
        "(?i)(bearer\\s+\\S{8,}|\\b(api[_-]?key|secret|password|passwd|token)\\s*[:=]\\s*\\S+|\\b[A-Za-z0-9+/_-]{32,}={0,2})");

    /**
     * Set {@code service}'s purpose; null or blank clears it.
     *
     * @return the file written or deleted, or a no-op when it is already so.
     */
    public static ChangeSet setPurpose(Path appRoot, String service, String purpose, boolean dryRun) throws IOException {
        Path module = AppIntrospector.resolveServiceModuleDir(appRoot, service);
        if (!Files.isDirectory(module)) {
            throw new IllegalArgumentException("service '" + service + "' not found under " + appRoot);
        }
        String text = check(purpose);
        Path file = module.resolve(FILE);
        String current = Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8).trim() : "";
        ChangeSet result;
        if (current.equals(text)) {
            result = ChangeSet.noop(text.isEmpty() ? service + " has no purpose" : TokenUtils.possessive(service) + " purpose is already that");
        } else if (text.isEmpty()) {
            if (!dryRun) Files.delete(file);
            result = ChangeSet.builder().addDeleted(file).applied(!dryRun).build();
        } else {
            if (!dryRun) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, text + "\n", StandardCharsets.UTF_8);
            }
            ChangeSet.Builder cs = ChangeSet.builder();
            if (current.isEmpty()) cs.addCreated(file); else cs.addModified(file);
            result = cs.reason("Agents allowed to call " + service + " are shown this purpose, with its api.xml operations"
                + " and the ROE documentation of their messages.").applied(!dryRun).build();
        }
        return result;
    }

    /**
     * The purpose as it would be stored (trimmed; empty for none), or a refusal: too long, more than one paragraph, or
     * looking like it holds a secret. For callers that must refuse before anything is written (add_service).
     */
    public static String check(String purpose) {
        String text = purpose == null ? "" : purpose.trim();
        if (text.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("a purpose is at most " + MAX_LENGTH + " characters (this one has "
                + text.length() + "): say what the service is for in a sentence or two; what it does with each message"
                + " comes from its api.xml and the ROE documentation, which agents read too");
        }
        if (text.contains("\n\n")) {
            throw new IllegalArgumentException("a purpose is one paragraph: say what the service is for in a sentence or two");
        }
        if (SECRET.matcher(text).find()) {
            throw new IllegalArgumentException("the purpose looks like it holds a secret (a key, a token or a password);"
                + " it is shown to agents as written, so it must never hold one");
        }
        return text;
    }

    /** {@code service}'s purpose, or null when it has none. */
    public static String getPurpose(Path appRoot, String service) throws IOException {
        AppIntrospector.requireService(appRoot, service);
        Path file = AppIntrospector.resolveServiceModuleDir(appRoot, service).resolve(FILE);
        String text = Files.exists(file) ? Files.readString(file, StandardCharsets.UTF_8).trim() : "";
        return text.isEmpty() ? null : text;
    }
}
