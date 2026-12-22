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
    /** The same, once Maven has been killed on timeout: the caller has already waited its whole budget. */
    static final long OUTPUT_DRAIN_AFTER_TIMEOUT_MILLIS = 1_000;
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
     * same as the 3-argument form's (see below).
     *
     * <p>What the listener can rely on:
     * <ul>
     * <li>It is called on a thread this call owns, one call at a time and in Maven's output order, so it does
     *     not need to be thread-safe.</li>
     * <li>No call starts after this method returns or throws, and every call that started has returned, with a
     *     happens-before to the caller, unless one has been running for over
     *     {@value AppCompiler.LineRelay#CALL_WAIT_MILLIS} ms, in which case this method returns without it. That
     *     call is not interrupted; it may finish afterwards.</li>
     * <li>After Maven ends, this method waits up to {@value #OUTPUT_DRAIN_MILLIS} ms in all for the listener to
     *     take the remaining lines ({@value #OUTPUT_DRAIN_AFTER_TIMEOUT_MILLIS} ms after a timeout, which has
     *     used the caller's whole budget already); lines it has not taken by then are not delivered, and
     *     {@link CompileResult#getUndeliveredLines()} counts every line the listener did not receive, so a
     *     cut-off progress log can say so. Maven itself is never held back by the listener, and the verdict
     *     always reads all of Maven's output.</li>
     * <li>Maven runs without {@code -q}, so the listener sees its progress ({@code [INFO]} and {@code [WARNING]}
     *     lines included). The verdict is read from the lines {@code -q} would have printed, so it is the same
     *     as the 3-argument form's.</li>
     * <li>A line comes without its line terminator. Maven's standard output and standard error arrive as one
     *     stream, interleaved as Maven wrote them.</li>
     * <li>On timeout the lines already delivered stand, and the result reports the timeout as the 3-argument
     *     form does. On interruption, delivery stops and {@link InterruptedException} is thrown, as the
     *     3-argument form does.</li>
     * <li>A listener that throws (anything, an {@link Error} included) receives no further lines, counted as
     *     undelivered; the compile and its verdict are unaffected.</li>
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
        if (onLine == null) {
            command.add("-q"); // a caller watching the build needs Maven's progress, which -q suppresses
        }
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
            final List<String> lines = relay.finish(finished ? OUTPUT_DRAIN_MILLIS : OUTPUT_DRAIN_AFTER_TIMEOUT_MILLIS);
            final long durationMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            final int exitCode = finished ? process.exitValue() : -1;
            result = verdict(root, service, finished, exitCode, durationMillis, quietLines(lines))
                .withUndeliveredLines(relay.undelivered());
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
     * Carries Maven's output on two threads, so the listener can never hold Maven back (review of #62). The READER
     * drains the pipe as fast as Maven writes, keeping every line for the verdict and queueing it for the listener;
     * it never calls the listener. The DELIVERER takes lines off the queue and calls the listener, one call at a
     * time, under {@code _call}. {@link #close()} takes {@code _call} (bounded) before it closes delivery, so no
     * call starts afterwards.
     */
    static final class LineRelay {
        /** How long close() waits for a listener call in progress before it gives up on it. */
        static final long CALL_WAIT_MILLIS = 5_000;
        private static final String END = new String("end of output"); // compared by identity
        private final InputStream _in;
        private final Consumer<String> _onLine;
        private final List<String> _lines = new ArrayList<String>(); // guarded by itself
        private final java.util.concurrent.LinkedBlockingQueue<String> _queue = new java.util.concurrent.LinkedBlockingQueue<String>();
        // FAIR: the deliverer releases and retakes it per line, and an unfair lock let it barge ahead of close() for
        // close()'s whole wait.
        private final ReentrantLock _call = new ReentrantLock(true);
        private volatile boolean _open = true;
        private final java.util.concurrent.atomic.AtomicInteger _offered = new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicInteger _started = new java.util.concurrent.atomic.AtomicInteger();
        private final Thread _reader;
        private final Thread _deliverer;

        LineRelay(final InputStream in, final Consumer<String> onLine) {
            _in = in;
            _onLine = onLine;
            _reader = new Thread(this::read, "rumi-appbuilder-compile-output");
            _reader.setDaemon(true);
            _deliverer = new Thread(this::deliver, "rumi-appbuilder-compile-listener");
            _deliverer.setDaemon(true);
        }

        void start() {
            _reader.start();
            _deliverer.start();
        }

        /**
         * Splits exactly as {@link AppCompiler#readLines} does ({@code \r?\n}, keeping a final unterminated
         * remainder, even an empty one), so the verdict matches the 3-argument form's. The empty remainder
         * after a final newline is kept for the verdict but is not a line, so the listener never sees it.
         */
        private void read() {
            // InputStreamReader replaces bytes that are not UTF-8, so odd output never costs the verdict.
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(_in, StandardCharsets.UTF_8))) {
                final StringBuilder line = new StringBuilder();
                int c = reader.read();
                while (c != -1) {
                    if (c == '\n') {
                        final int end = line.length() > 0 && line.charAt(line.length() - 1) == '\r' ? line.length() - 1 : line.length();
                        keep(line.substring(0, end), true);
                        line.setLength(0);
                    }
                    else {
                        line.append((char)c);
                    }
                    c = reader.read();
                }
                keep(line.toString(), line.length() > 0);
            }
            catch (IOException closed) {
                // The stream was closed under us (finish gave up waiting): the lines read so far stand.
            }
            finally {
                _queue.add(END);
            }
        }

        private void keep(final String line, final boolean toListener) {
            synchronized (_lines) {
                _lines.add(line);
            }
            if (toListener) {
                _offered.incrementAndGet();
                _queue.add(line);
            }
        }

        private void deliver() {
            boolean going = true;
            while (going) {
                try {
                    final String line = _queue.take();
                    _call.lock();
                    try {
                        if (line == END || !_open) {
                            going = false;
                        }
                        else {
                            _started.incrementAndGet();
                            _onLine.accept(line);
                        }
                    }
                    catch (Throwable listenerFailure) {
                        // The caller's listener, whatever it threw (an AssertionError included): it gets no more
                        // lines, and the compile, whose output the reader drains regardless, goes on without it.
                        going = false;
                    }
                    finally {
                        _call.unlock();
                    }
                }
                catch (InterruptedException closing) {
                    going = false; // close() woke us from take()
                }
            }
        }

        /**
         * Waits (each bounded by {@code waitMillis}) for the reader to reach the end of Maven's output and for the
         * listener to take every line, then closes delivery and returns every line read. A reader still blocked
         * (a process outside Maven's tree holds the pipe) is left behind as a daemon; its lines so far stand.
         * Interrupted, pending or while it waits, it closes delivery at once and throws (review of #62).
         */
        List<String> finish(final long waitMillis) throws InterruptedException {
            boolean interrupted = false;
            final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
            try {
                _reader.join(waitMillis);
                final long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (left > 0) {
                    _deliverer.join(left); // one budget for both: the javadoc promises waitMillis, not twice it
                }
            }
            catch (InterruptedException e) {
                interrupted = true;
            }
            close();
            if (interrupted) {
                Thread.interrupted(); // close() restored the flag; it is reported by the exception instead
                throw new InterruptedException("interrupted while Maven's output was being delivered");
            }
            final List<String> lines;
            synchronized (_lines) {
                lines = new ArrayList<String>(_lines);
            }
            return lines;
        }

        /** Lines offered to the listener that no call started on. Meaningful once delivery is closed. */
        int undelivered() {
            return _offered.get() - _started.get();
        }

        /**
         * Closes delivery: no listener call starts after this returns. A call in progress is waited for up to
         * {@link #CALL_WAIT_MILLIS}; one still running then is left to finish on its own. Idempotent.
         */
        void close() {
            if (_open) { // only the first close waits: finish() closes, and the caller's finally closes again
                final boolean interrupted = Thread.interrupted(); // so the bounded wait below is not skipped
                boolean locked = false;
                try {
                    locked = _call.tryLock(CALL_WAIT_MILLIS, TimeUnit.MILLISECONDS);
                }
                catch (InterruptedException e) {
                    locked = false;
                }
                _open = false;
                if (locked) {
                    _call.unlock();
                    // Idle (no call can be in progress while we held the lock), so the interrupt can only wake it
                    // from take(). A call still running is NOT interrupted: that would land in the caller's own
                    // code (review of #62). It ends after that call, at its next line or END.
                    _deliverer.interrupt();
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (_reader.isAlive()) {
                try {
                    _in.close(); // best effort: a read already blocked may not wake, and the reader is a daemon
                }
                catch (IOException ignored) {
                    // nothing more to read from it either way
                }
            }
        }
    }

    /**
     * What {@code -q} would have printed: Maven ran without it so the listener could see progress, but the verdict
     * reads the output the 3-argument form reads, so a failure's output tail is the cause and not Maven's
     * {@code [INFO]} footer (review of #62).
     */
    static List<String> quietLines(final List<String> lines) {
        final List<String> quiet = new ArrayList<String>();
        for (String line : lines) {
            final String plain = MavenOutputParser.stripAnsi(line);
            if (!plain.startsWith("[INFO]") && !plain.startsWith("[WARNING]")) {
                quiet.add(line);
            }
        }
        return quiet;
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
