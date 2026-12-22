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

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import com.neeve.appbuilder.model.CompileError;
import com.neeve.appbuilder.model.CompileResult;
import com.neeve.appbuilder.model.ServiceInfo;

/**
 * Compiles an app (or one service and what it depends on) and returns a verdict in terms of the model
 * (RUMI-416).
 *
 * <p>This is App Builder's only process execution, and it is TRANSIENT by construction: the Maven process
 * is started, waited for, and reaped (its whole process tree killed on timeout) inside the call. Nothing
 * here owns a port, a log file or a liveness marker; that line is in CLAUDE.md ("The process rule").
 *
 * <p>Maven runs {@code test-compile}, so code generation, main code and test code are all checked. Tests
 * are not run. The executable is {@code mvn} on the PATH, or {@code $RUMI_APPBUILDER_MVN}.
 */
public final class AppCompiler {
    /** Default upper bound on one compile, in milliseconds. */
    public static final long DEFAULT_TIMEOUT_MILLIS = 10L * 60L * 1000L;
    /** Lines of output returned when the build failed and nothing structured could be read from it. */
    static final int OUTPUT_TAIL_LINES = 40;
    /** How long the reader of Maven's output is waited for once Maven has exited or been killed. */
    static final long OUTPUT_DRAIN_MILLIS = 10_000;
    /** One lock per canonical app root. */
    private static final java.util.concurrent.ConcurrentMap<Path, ReentrantLock> LOCKS = new java.util.concurrent.ConcurrentHashMap<Path, ReentrantLock>();

    private AppCompiler() {
    }

    /**
     * Compiles the app at {@code appRoot}, or only {@code service} and the modules it depends on.
     *
     * @param appRoot       the app root
     * @param service       a service name, or null for the whole app
     * @param timeoutMillis upper bound; on expiry the Maven process tree is killed and the result says so
     */
    public static CompileResult compile(final Path appRoot, final String service, final long timeoutMillis)
        throws IOException, InterruptedException {
        return compile(appRoot, service, timeoutMillis, null);
    }

    /**
     * Compiles as {@link #compile(Path, String, long)} does, and passes each line of Maven's output to
     * {@code onLine} as Maven writes it (RUMI-634), for a caller that shows progress. The verdict is the
     * same as the 3-argument form's.
     *
     * <p>What the listener can rely on:
     * <ul>
     * <li>It is called on a reader thread that this call owns, one call at a time and in Maven's output
     *     order, so it does not need to be thread-safe.</li>
     * <li>Every line it will ever receive has been delivered before this method returns or throws,
     *     timeout included: the reader is joined, so the caller's thread sees everything the listener
     *     did. If the reader cannot finish (it is stuck reading after Maven was killed), delivery is
     *     closed first, so no line arrives after this method has returned or thrown.</li>
     * <li>A line comes without its line terminator. Maven's standard output and standard error arrive
     *     as one stream, interleaved as Maven wrote them.</li>
     * <li>On timeout the lines already delivered stand, and the result reports the timeout as the
     *     3-argument form does. On interruption, delivery stops and {@link InterruptedException} is
     *     thrown, as the 3-argument form does.</li>
     * <li>A listener that throws (anything, an {@link Error} included) receives no further lines; the compile and
     *     its verdict are unaffected. A listener should return promptly: it holds up the reader, and
     *     this method waits for a call in progress before it returns.</li>
     * <li>A null {@code onLine} behaves exactly like the 3-argument form.</li>
     * </ul>
     *
     * @param appRoot       the app root
     * @param service       a service name, or null for the whole app
     * @param timeoutMillis upper bound; on expiry the Maven process tree is killed and the result says so
     * @param onLine        receives each line of Maven's output, or null
     */
    public static CompileResult compile(final Path appRoot, final String service, final long timeoutMillis,
                                        final Consumer<String> onLine)
        throws IOException, InterruptedException {
        final Path root = appRoot.toAbsolutePath().normalize();
        if (!Files.isRegularFile(root.resolve("pom.xml"))) {
            throw new IllegalArgumentException("no app at " + root + ": there is no pom.xml there");
        }
        final List<String> command = new ArrayList<String>();
        command.add(mavenExecutable());
        command.add("-q");
        command.add("-B");
        command.add("-Dstyle.color=never");
        if (service != null && !service.isEmpty()) {
            final ServiceInfo info = ServiceIntrospector.getService(root, service);
            if (info == null) {
                throw new IllegalArgumentException("no service named '" + service + "' in the app at " + root);
            }
            command.add("-pl");
            command.add(root.relativize(info.getModuleDir().toAbsolutePath().normalize()).toString());
            command.add("-am");
        }
        command.add("test-compile");

        // One compile per app at a time: two Maven builds sharing target/ produce spurious errors (half-written
        // generated classes) that would then be attributed to the model. A second caller waits its turn.
        final ReentrantLock lock = LOCKS.computeIfAbsent(MavenOutputParser.canonical(root), k -> new ReentrantLock());
        CompileResult result = null;
        if (!lock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS)) {
            result = new CompileResult(false, -1, true, timeoutMillis, service == null || service.isEmpty() ? "app" : service,
                                       Collections.<CompileError>emptyList(),
                                       Collections.singletonList("another compile of this app was still running after "
                                                                 + timeoutMillis + " ms; nothing was compiled"));
        }
        else {
            try {
                result = onLine == null ? runMaven(root, service, command, timeoutMillis)
                                         : runMavenRelayingLines(root, service, command, timeoutMillis, onLine);
            }
            finally {
                lock.unlock();
            }
        }
        return result;
    }

    /** Runs Maven and builds the verdict. The process is reaped on EVERY exit path, interruption included. */
    private static CompileResult runMaven(final Path root, final String service, final List<String> command, final long timeoutMillis)
        throws IOException, InterruptedException {
        final File output = File.createTempFile("rumi-appbuilder-compile-", ".log");
        Process process = null;
        CompileResult result;
        try {
            // -B -Dstyle.color=never are on the command line; an inherited MAVEN_ARGS (settings, profiles) is kept.
            final ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true)
                                                                      .redirectOutput(output);
            final long started = System.nanoTime();
            process = builder.start();
            final boolean finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
            if (!finished) {
                killTree(process);
            }
            final long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            final int exitCode = finished ? process.exitValue() : -1;
            result = verdict(root, service, finished, exitCode, durationMillis, readLines(output.toPath()));
        }
        finally {
            // Interrupted (service shutdown, request cancelled) or failed while reading: never leave a build behind.
            if (process != null && process.isAlive()) {
                killTree(process);
            }
            Files.deleteIfExists(output.toPath());
        }
        return result;
    }

    /**
     * Runs Maven with its output piped to a {@link LineRelay}, which hands each line to the listener and
     * keeps it for the verdict. The process is reaped, and the relay closed, on EVERY exit path.
     */
    private static CompileResult runMavenRelayingLines(final Path root, final String service, final List<String> command,
                                                       final long timeoutMillis, final Consumer<String> onLine)
        throws IOException, InterruptedException {
        Process process = null;
        LineRelay relay = null;
        CompileResult result;
        try {
            final ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true);
            final long started = System.nanoTime();
            process = builder.start();
            relay = new LineRelay(process.getInputStream(), onLine);
            relay.start();
            final boolean finished = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS);
            if (!finished) {
                killTree(process);
            }
            final List<String> lines = relay.finish(OUTPUT_DRAIN_MILLIS);
            final long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            final int exitCode = finished ? process.exitValue() : -1;
            result = verdict(root, service, finished, exitCode, durationMillis, lines);
        }
        finally {
            if (process != null && process.isAlive()) {
                killTree(process);
            }
            if (relay != null) {
                relay.close();
            }
        }
        return result;
    }

    /**
     * Reads Maven's output on its own thread, keeps every line, and passes each to the listener while
     * delivery is open. Delivery and {@link #close()} share a monitor, so once {@code close()} has
     * returned no further call reaches the listener, and a call in progress has completed.
     */
    static final class LineRelay extends Thread {
        private final InputStream _in;
        private final Consumer<String> _onLine;
        private final List<String> _lines = new ArrayList<String>();
        private final Object _delivery = new Object();
        private boolean _open = true;
        private boolean _listenerFailed;

        LineRelay(final InputStream in, final Consumer<String> onLine) {
            super("rumi-appbuilder-compile-output");
            setDaemon(true);
            _in = in;
            _onLine = onLine;
        }

        /**
         * Splits exactly as {@link AppCompiler#readLines} does ({@code \r?\n}, keeping a final unterminated
         * remainder, even an empty one), so the verdict matches the 3-argument form's. The empty remainder
         * after a final newline is kept for the verdict but is not a line, so the listener never sees it.
         */
        @Override
        public void run() {
            // InputStreamReader replaces bytes that are not UTF-8, so odd output never costs the verdict.
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(_in, StandardCharsets.UTF_8))) {
                final StringBuilder line = new StringBuilder();
                int c = reader.read();
                while (c != -1) {
                    if (c == '\n') {
                        final int end = line.length() > 0 && line.charAt(line.length() - 1) == '\r' ? line.length() - 1 : line.length();
                        deliver(line.substring(0, end), true);
                        line.setLength(0);
                    }
                    else {
                        line.append((char)c);
                    }
                    c = reader.read();
                }
                deliver(line.toString(), line.length() > 0);
            }
            catch (IOException closed) {
                // The stream was closed under us (finish gave up waiting): the lines read so far stand.
            }
        }

        private void deliver(final String line, final boolean toListener) {
            synchronized (_delivery) {
                _lines.add(line);
                if (toListener && _open && !_listenerFailed) {
                    try {
                        _onLine.accept(line);
                    }
                    catch (Throwable listenerFailure) {
                        // The caller's listener, whatever it threw (an AssertionError included): the compile goes on
                        // without it. Letting it end this thread would leave nothing draining Maven's pipe, and a
                        // build that fills it would then block until the timeout.
                        _listenerFailed = true;
                    }
                }
            }
        }

        /**
         * Waits for the reader to reach the end of Maven's output, then closes delivery and returns every
         * line read. If the reader does not finish in time (a process still holds the pipe), the stream is
         * closed to release it.
         */
        List<String> finish(final long waitMillis) throws InterruptedException {
            try {
                join(waitMillis);
                if (isAlive()) {
                    closeStream();
                    join(waitMillis);
                }
            }
            finally {
                close();
            }
            final List<String> lines;
            synchronized (_delivery) {
                lines = new ArrayList<String>(_lines);
            }
            return lines;
        }

        /** Closes delivery: no call reaches the listener after this returns. Idempotent. */
        void close() {
            synchronized (_delivery) {
                _open = false;
            }
            if (isAlive()) {
                closeStream();
            }
        }

        private void closeStream() {
            try {
                _in.close();
            }
            catch (IOException ignored) {
                // nothing more to read from it either way
            }
        }
    }

    /** Reads Maven's output leniently: a byte that is not UTF-8 is replaced, never fatal to the verdict. */
    static List<String> readLines(final Path file) throws IOException {
        final String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        return java.util.Arrays.asList(text.split("\\r?\\n", -1));
    }

    /** Builds the verdict from Maven's exit and output. Separate from the process for testing. */
    static CompileResult verdict(final Path root, final String service, final boolean finished, final int exitCode,
                                 final long durationMillis, final List<String> lines) throws IOException {
        final boolean success = finished && exitCode == 0;
        final List<CompileError> errors = success
            ? Collections.<CompileError>emptyList()
            : CompileAttributor.attribute(root, MavenOutputParser.parse(lines, root));
        final List<String> tail = new ArrayList<String>();
        if (!success && errors.isEmpty()) {
            // Never report a failure with nothing to go on.
            for (String line : lines.subList(Math.max(0, lines.size() - OUTPUT_TAIL_LINES), lines.size())) {
                tail.add(MavenOutputParser.stripAnsi(line));
            }
        }
        return new CompileResult(success, exitCode, !finished, durationMillis,
                                 service == null || service.isEmpty() ? "app" : service, errors, tail);
    }

    /** {@code -Drumi.appbuilder.mvn}, then {@code $RUMI_APPBUILDER_MVN}, then {@code mvn} on the PATH. */
    private static String mavenExecutable() {
        final String property = System.getProperty("rumi.appbuilder.mvn");
        final String env = System.getenv("RUMI_APPBUILDER_MVN");
        String executable = "mvn";
        if (property != null && !property.isEmpty()) {
            executable = property;
        }
        else if (env != null && !env.isEmpty()) {
            executable = env;
        }
        return executable;
    }

    /** Kills Maven and every process it started (forked compilers, plugins), then waits briefly for them. */
    private static void killTree(final Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(10, TimeUnit.SECONDS);
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); // keep the caller's interrupt; the kill was already issued
        }
    }
}
