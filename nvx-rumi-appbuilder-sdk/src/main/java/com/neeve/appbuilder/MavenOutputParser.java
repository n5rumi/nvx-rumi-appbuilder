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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.neeve.appbuilder.model.CompileError;

/**
 * Reads Maven's output into structured compile errors (RUMI-416, AC2). Pure: no process, no I/O except
 * looking for the module's pom.xml beside an error's file.
 *
 * <p>The formats, taken from real failures of a generated app (not guessed):
 * <ul>
 * <li>javac: {@code [ERROR] /abs/File.java:[47,61] cannot find symbol}, followed by continuation lines
 *     such as {@code [ERROR]   symbol:   method getQty()} and {@code [ERROR]   location: variable message of type ...}.
 *     Maven prints each javac error TWICE (under "COMPILATION ERROR" and again under "Failed to execute
 *     goal"), so errors are de-duplicated.</li>
 * <li>The Rumi code generator: {@code [ERROR] /abs/messages.xml [9:57]: Code generation failed: ...}.</li>
 * <li>A failure with no file, e.g. dependency resolution: {@code [ERROR] Failed to execute goal on project
 *     X: message} (with no plugin named, as Maven prints it for a resolution failure; a compile failure names
 *     the plugin between "goal" and "on project"). Reported only when nothing more specific was found for that module.</li>
 * </ul>
 * Colour codes are stripped first: Maven colourises under a TTY (RUMI-384, RUMI-464).
 */
public final class MavenOutputParser {
    private static final Pattern ANSI = Pattern.compile("\u001B\\[[;\\d]*m");
    private static final Pattern JAVAC = Pattern.compile("^\\[ERROR\\] (/.+?\\.java):\\[(\\d+),(\\d+)\\] (.*)$");
    private static final Pattern JAVAC_DETAIL = Pattern.compile("^\\[ERROR\\]\\s{2,}(\\S.*)$");
    private static final Pattern MODEL = Pattern.compile("^\\[ERROR\\] (/.+?\\.xml) \\[(\\d+):(\\d+)\\]: (.*)$");
    private static final Pattern GOAL = Pattern.compile("^\\[ERROR\\] Failed to execute goal(?: .*?)? on project ([^:\\s]+): (.*)$");
    private static final String GENERATED = "/target/generated-sources/";

    private MavenOutputParser() {
    }

    /** Strips ANSI colour codes. */
    public static String stripAnsi(final String line) {
        return ANSI.matcher(line).replaceAll("");
    }

    /**
     * Parses Maven's output lines into structured errors, in the order first seen, de-duplicated.
     *
     * @param lines   Maven's combined output
     * @param appRoot the app root, so files are reported relative to it and modules can be named
     */
    public static List<CompileError> parse(final List<String> lines, final Path appRoot) {
        final Map<String, Builder> errors = new LinkedHashMap<String, Builder>();
        final Map<String, String> goalFailures = new LinkedHashMap<String, String>();
        Builder current = null;
        for (String raw : lines) {
            final String line = stripAnsi(raw);
            final Matcher javac = JAVAC.matcher(line);
            final Matcher model = MODEL.matcher(line);
            final Matcher goal = GOAL.matcher(line);
            final Matcher detail = JAVAC_DETAIL.matcher(line);
            if (javac.matches()) {
                current = errors.computeIfAbsent(key(javac.group(1), javac.group(2), javac.group(3), javac.group(4)),
                                                 k -> new Builder(javac.group(1), javac.group(2), javac.group(3), javac.group(4)));
            }
            else if (model.matches()) {
                current = errors.computeIfAbsent(key(model.group(1), model.group(2), model.group(3), model.group(4)),
                                                 k -> new Builder(model.group(1), model.group(2), model.group(3), model.group(4)));
            }
            else if (goal.matches()) {
                goalFailures.putIfAbsent(goal.group(1), goal.group(2).trim());
                current = null;
            }
            else if (detail.matches() && current != null) {
                current.detail(detail.group(1).trim());
            }
            else {
                current = null;
            }
        }
        final List<CompileError> result = new ArrayList<CompileError>();
        // Maven's "on project X" names the ARTIFACT id, which need not be the module's directory name.
        final java.util.Set<String> artifactsWithFileErrors = new java.util.HashSet<String>();
        final Path root = canonical(appRoot);
        for (Builder b : errors.values()) {
            final CompileError error = b.build(appRoot);
            final String artifactId = artifactIdOf(error.getModule() == null ? root : root.resolve(error.getModule()));
            if (artifactId != null) {
                artifactsWithFileErrors.add(artifactId);
            }
            result.add(error);
        }
        for (Map.Entry<String, String> failure : goalFailures.entrySet()) {
            // A goal failure for a module that already has file errors only repeats them ("Compilation failure").
            if (!artifactsWithFileErrors.contains(failure.getKey())) {
                result.add(new CompileError(failure.getKey(), null, null, null, failure.getValue(),
                                            Collections.<String>emptyList(), false, null));
            }
        }
        return result;
    }

    private static final Pattern PARENT = Pattern.compile("<parent>.*?</parent>", Pattern.DOTALL);
    private static final Pattern ARTIFACT_ID = Pattern.compile("<artifactId>\\s*([^<\\s]+)\\s*</artifactId>");

    /** A module's own artifactId, read from its pom.xml (skipping the parent's), or null if it cannot be read. */
    static String artifactIdOf(final Path moduleDir) {
        String artifactId = null;
        try {
            final String pom = new String(Files.readAllBytes(moduleDir.resolve("pom.xml")), java.nio.charset.StandardCharsets.UTF_8);
            final Matcher m = ARTIFACT_ID.matcher(PARENT.matcher(pom).replaceFirst(""));
            if (m.find()) {
                artifactId = m.group(1);
            }
        }
        catch (java.io.IOException unreadable) {
            artifactId = null;
        }
        return artifactId;
    }

    private static String key(final String file, final String line, final String column, final String message) {
        return file + ":" + line + ":" + column + ":" + message;
    }

    /**
     * The canonical form of a path: symlinks resolved when it exists. Maven prints canonical paths
     * ({@code /private/var/...} on macOS) while a caller may name the app through a symlink
     * ({@code /var/...}); comparing the two unresolved puts every file "outside" the app.
     */
    static Path canonical(final Path path) {
        // Resolve the nearest EXISTING ancestor and re-attach the rest: a generated file named in an error
        // may be gone (or not built yet), and resolving only paths that exist would leave it un-canonical.
        final Path absolute = path.toAbsolutePath().normalize();
        Path existing = absolute;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        Path result = absolute;
        if (existing != null) {
            try {
                result = existing.toRealPath().resolve(existing.relativize(absolute));
            }
            catch (java.io.IOException unreadable) {
                result = absolute;
            }
        }
        return result;
    }

    /** The Maven module of a file: the nearest directory above it, within the app, that has a pom.xml. */
    static String moduleOf(final Path file, final Path appRoot) {
        String module = null;
        Path dir = canonical(file).getParent();
        final Path root = canonical(appRoot);
        while (module == null && dir != null && dir.startsWith(root) && !dir.equals(root)) {
            if (Files.isRegularFile(dir.resolve("pom.xml"))) {
                module = root.relativize(dir).toString();
            }
            dir = dir.getParent();
        }
        return module;
    }

    private static final class Builder {
        private final String file;
        private final Integer line;
        private final Integer column;
        private final String message;
        private final List<String> details = new ArrayList<String>();

        Builder(final String file, final String line, final String column, final String message) {
            this.file = file;
            this.line = Integer.valueOf(line);
            this.column = Integer.valueOf(column);
            this.message = message.trim();
        }

        void detail(final String text) {
            if (!details.contains(text)) {
                details.add(text);
            }
        }

        CompileError build(final Path appRoot) {
            final Path path = canonical(Path.of(file));
            final Path root = canonical(appRoot);
            final String relative = path.startsWith(root) ? root.relativize(path).toString() : file;
            return new CompileError(moduleOf(path, appRoot), relative, line, column, message, details,
                                    file.contains(GENERATED), null);
        }
    }
}
