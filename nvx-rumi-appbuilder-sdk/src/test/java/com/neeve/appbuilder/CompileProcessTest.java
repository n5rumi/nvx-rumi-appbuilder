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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.neeve.appbuilder.model.CompileError;
import com.neeve.appbuilder.model.CompileResult;
import com.neeve.appbuilder.model.FieldDef;
import com.neeve.appbuilder.test.TestAppFactory;

/**
 * RUMI-416, from the code review of #42: the compile is TRANSIENT on every exit path, one compile runs
 * per app at a time, and the verdict survives odd output and odd layouts. The process tests replace Maven
 * with a shell script (-Drumi.appbuilder.mvn) that records its pid and sleeps, so they check a REAL process.
 */
public class CompileProcessTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @After
    public void clear() {
        System.clearProperty("rumi.appbuilder.mvn");
    }

    @Test
    public void anInterruptedCompileLeavesNoProcessBehind() throws Exception {
        final Path app = appWithPom();
        final Path pidFile = tmp.getRoot().toPath().resolve("pid");
        useFakeMaven("echo $$ > '" + pidFile + "'; exec sleep 60");
        final AtomicReference<Throwable> thrown = new AtomicReference<Throwable>();
        final Thread caller = new Thread(() -> {
            try {
                AppCompiler.compile(app, null, 60_000);
            }
            catch (Throwable t) {
                thrown.set(t);
            }
        });
        caller.start();
        final long pid = waitForPid(pidFile);
        caller.interrupt();
        caller.join(20_000);
        assertFalse("the caller returned", caller.isAlive());
        assertTrue("the interruption reached the caller", thrown.get() instanceof InterruptedException);
        assertFalse("the 'Maven' process was killed, not orphaned", alive(pid));
    }

    @Test
    public void aTimedOutCompileKillsTheProcessAndSaysSo() throws Exception {
        final Path app = appWithPom();
        final Path pidFile = tmp.getRoot().toPath().resolve("pid");
        useFakeMaven("echo $$ > '" + pidFile + "'; exec sleep 60");
        final CompileResult r = AppCompiler.compile(app, null, 1_500);
        assertTrue(r.isTimedOut());
        assertFalse(r.isSuccess());
        assertFalse("the timed-out process was killed", alive(Long.parseLong(Files.readString(pidFile).trim())));
    }

    @Test
    public void twoCompilesOfOneAppDoNotOverlap() throws Exception {
        final Path app = appWithPom();
        final Path log = tmp.getRoot().toPath().resolve("runs.log");
        useFakeMaven("echo start >> '" + log + "'; sleep 1; echo end >> '" + log + "'");
        final Thread a = new Thread(() -> compileQuietly(app));
        final Thread b = new Thread(() -> compileQuietly(app));
        a.start();
        b.start();
        a.join(30_000);
        b.join(30_000);
        assertEquals("one build ran to completion before the other started",
                     Arrays.asList("start", "end", "start", "end"), Files.readAllLines(log));
    }

    @Test
    public void outputThatIsNotUtf8StillGivesAVerdict() throws Exception {
        final Path out = tmp.getRoot().toPath().resolve("maven.log");
        Files.write(out, new byte[] { 'o', 'k', '\n', (byte)0xFF, (byte)0xFE, 'x', '\n' });
        final List<String> lines = AppCompiler.readLines(out);
        assertEquals("ok", lines.get(0));
        assertTrue("the bad bytes were replaced, not fatal", lines.get(1).endsWith("x"));
    }

    @Test
    public void aGoalFailureIsMatchedByArtifactIdNotDirectory() throws Exception {
        final Path root = tmp.newFolder("app").toPath();
        Files.writeString(root.resolve("pom.xml"), "<project><artifactId>app</artifactId></project>");
        final Path module = Files.createDirectories(root.resolve("services/orders"));
        Files.writeString(module.resolve("pom.xml"),
            "<project><parent><artifactId>app</artifactId></parent><artifactId>orders-svc</artifactId></project>");
        final Path source = module.resolve("src/main/java/X.java");
        final List<String> lines = Arrays.asList(
            "[ERROR] " + source + ":[3,9] cannot find symbol",
            "[ERROR] Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile (default-compile) on project orders-svc: Compilation failure",
            "[ERROR] " + source + ":[3,9] cannot find symbol");
        final List<CompileError> errors = MavenOutputParser.parse(lines, root);
        assertEquals("one error: the goal failure repeats it, matched by artifactId", 1, errors.size());
        assertEquals("services/orders", errors.get(0).getModule());
    }

    @Test
    public void anAppUnderATargetDirectoryIsStillAttributed() throws Exception {
        final Path parent = tmp.newFolder("project", "target", "it-apps").toPath();
        final Path app = TestAppFactory.newApp("demo").packageName("com.example.demo").includeSamples(false).scaffoldAt(parent);
        TestAppFactory.addProcessor(app, "orders");
        MessageEditor.addMessage(app, "orders", FieldEditor.ModelScope.ROE_MESSAGES, "NewOrder",
            Arrays.asList(new FieldDef("orderId", "String", Map.of()), new FieldDef("quantity", "Integer", Map.of())), false);
        final List<String> lines;
        try (InputStream in = getClass().getResourceAsStream("/compile/renamed.log")) {
            lines = Arrays.asList(new String(in.readAllBytes(), StandardCharsets.UTF_8)
                                      .replace("@APP@", app.toAbsolutePath().normalize().toString()).split("\n"));
        }
        final List<CompileError> errors = AppCompiler.verdict(app, null, true, 1, 0, lines).getErrors();
        assertEquals(1, errors.size());
        assertNotNull("models were indexed although the app's own path contains /target/", errors.get(0).getAttribution());
        assertEquals("NewOrder", errors.get(0).getAttribution().getType());
    }

    // RUMI-634: the line listener. Each test is one promise from AppCompiler.compile's javadoc.

    @Test
    public void everyLineReachesTheListenerInOrderWithoutTerminatorsBeforeCompileReturns() throws Exception {
        final Path app = appWithPom();
        useFakeMaven("echo one; printf 'two\\r\\n'; echo three >&2; sleep 0.2; printf 'four'");
        final List<String> seen = new java.util.ArrayList<String>();
        final List<String> threads = new java.util.ArrayList<String>();
        final CompileResult r = AppCompiler.compile(app, null, 30_000, line -> {
            seen.add(line); // a plain ArrayList: the listener need not be thread-safe
            threads.add(Thread.currentThread().getName());
            try {
                Thread.sleep(200); // a slow listener: Maven has exited long before the last line is delivered
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(r.isSuccess());
        assertEquals("stdout and stderr as one stream, in order, no terminators, an unterminated last line kept",
                     Arrays.asList("one", "two", "three", "four"), seen);
        assertFalse("lines come from the reader thread, not the caller's",
                    threads.contains(Thread.currentThread().getName()));
        assertEquals("the listener saw every line", Integer.valueOf(0), r.getUndeliveredLines());
    }

    @Test
    public void linesArriveWhileMavenIsStillRunning() throws Exception {
        final Path app = appWithPom();
        useFakeMaven("echo early; sleep 3; echo late");
        final CountDownLatch early = new CountDownLatch(1);
        final AtomicReference<CompileResult> result = new AtomicReference<CompileResult>();
        final Thread caller = new Thread(() -> {
            try {
                result.set(AppCompiler.compile(app, null, 30_000, line -> {
                    if ("early".equals(line)) {
                        early.countDown();
                    }
                }));
            }
            catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        caller.start();
        assertTrue("the first line arrived", early.await(10, TimeUnit.SECONDS));
        assertTrue("... while the compile was still running", caller.isAlive());
        caller.join(30_000);
        assertTrue(result.get().isSuccess());
    }

    @Test
    public void onTimeoutTheLinesDeliveredStandAndNoneArriveAfterwards() throws Exception {
        final Path app = appWithPom();
        final Path pidFile = tmp.getRoot().toPath().resolve("pid");
        useFakeMaven("echo before; echo $$ > '" + pidFile + "'; exec sleep 60");
        final List<String> seen = new CopyOnWriteArrayList<String>();
        final CompileResult r = AppCompiler.compile(app, null, 1_500, seen::add);
        assertTrue("the result says it timed out", r.isTimedOut());
        assertFalse(r.isSuccess());
        assertEquals(Arrays.asList("before"), seen);
        assertFalse("the timed-out process was killed", alive(Long.parseLong(Files.readString(pidFile).trim())));
    }

    @Test
    public void anInterruptedCompileWithAListenerLeavesNoProcessAndStopsDelivery() throws Exception {
        final Path app = appWithPom();
        final Path pidFile = tmp.getRoot().toPath().resolve("pid");
        useFakeMaven("echo $$ > '" + pidFile + "'; while true; do echo tick; sleep 0.02; done");
        final AtomicInteger delivered = new AtomicInteger();
        final AtomicReference<Throwable> thrown = new AtomicReference<Throwable>();
        final Thread caller = new Thread(() -> {
            try {
                AppCompiler.compile(app, null, 60_000, line -> delivered.incrementAndGet());
            }
            catch (Throwable t) {
                thrown.set(t);
            }
        });
        caller.start();
        final long pid = waitForPid(pidFile);
        caller.interrupt();
        caller.join(20_000);
        assertFalse("the caller returned", caller.isAlive());
        assertTrue("the interruption reached the caller", thrown.get() instanceof InterruptedException);
        final int atReturn = delivered.get();
        Thread.sleep(300);
        assertEquals("no line reached the listener after compile threw", atReturn, delivered.get());
        assertFalse("the 'Maven' process was killed, not orphaned", alive(pid));
    }

    @Test
    public void aListenerThatThrowsDoesNotChangeTheCompile() throws Exception {
        final Path app = appWithPom();
        useFakeMaven("echo one; echo two; exit 0");
        final AtomicInteger calls = new AtomicInteger();
        final CompileResult r = AppCompiler.compile(app, null, 30_000, line -> {
            calls.incrementAndGet();
            throw new IllegalStateException("the caller's bug");
        });
        assertTrue("the compile's verdict is unaffected", r.isSuccess());
        assertEquals("a listener that threw receives no further lines", 1, calls.get());
        assertEquals("and the line it missed is counted", Integer.valueOf(1), r.getUndeliveredLines());
    }

    @Test
    public void aListenerThatThrowsAnErrorDoesNotStopMavenBeingDrained() throws Exception {
        // Review of #62: an Error escaping the reader left nothing draining the pipe, and a build writing more than
        // the pipe holds (about 64 KB) blocked until the timeout.
        final Path app = appWithPom();
        useFakeMaven("i=0; while [ $i -lt 4000 ]; do echo \"[INFO] line $i of a long build output\"; i=$((i+1)); done; exit 0");
        final AtomicInteger calls = new AtomicInteger();
        final CompileResult r = AppCompiler.compile(app, null, 20_000, line -> {
            calls.incrementAndGet();
            throw new AssertionError("the caller's failed assertion");
        });
        assertFalse("the build was drained to the end, not left blocked until the timeout", r.isTimedOut());
        assertTrue(r.isSuccess());
        assertEquals(1, calls.get());
    }

    @Test
    public void aSlowListenerNeitherHoldsMavenBackNorCostsTheVerdict() throws Exception {
        // Review of #62: the reader called the listener inline, so a slow one filled the pipe, stalled Maven into its
        // timeout, and cut the output the verdict read. Now the verdict reads everything and Maven runs free.
        final Path app = appWithPom();
        // Like Maven, it prints its [INFO] lines only without -q.
        useFakeMaven("case \" $* \" in *\" -q \"*) ;; *) i=0; while [ $i -lt 3000 ]; do echo \"[INFO] line $i of a long build output\"; "
                     + "i=$((i+1)); done;; esac; echo '[ERROR] the end'; exit 1");
        final CompileResult without = AppCompiler.compile(app, null, 30_000);
        final AtomicInteger calls = new AtomicInteger();
        final CompileResult with = AppCompiler.compile(app, null, 30_000, line -> {
            calls.incrementAndGet();
            try {
                Thread.sleep(20); // 3000 lines would take a minute
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertFalse("Maven was not held back into its timeout", with.isTimedOut());
        assertEquals("the verdict read all of Maven's output", without.getOutputTail(), with.getOutputTail());
        assertTrue("the listener got lines, but not the minute's worth it could not take in time", calls.get() > 0 && calls.get() < 3001);
        assertEquals("every line it did not get is counted, so a cut-off progress log can say so",
                     3001, calls.get() + with.getUndeliveredLines());
        assertEquals("no listener, no count (absent from the REST JSON)", null, without.getUndeliveredLines());
    }

    @Test
    public void aStuckListenerNeitherHangsTheCompileNorKeepsTheAppLocked() throws Exception {
        // Review of #62: close() waited on the listener's monitor, so a listener blocked on a full stdout hung compile
        // for ever, holding the per-app lock.
        final Path app = appWithPom();
        useFakeMaven("echo one; echo two; exit 0");
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        final long started = System.currentTimeMillis();
        final CompileResult r = AppCompiler.compile(app, null, 30_000, line -> {
            calls.incrementAndGet();
            boolean released = false;
            while (!released) { // blocked, like a write to a pipe nobody reads; an interrupt does not free it
                try {
                    released = release.await(1, TimeUnit.HOURS);
                }
                catch (InterruptedException e) {
                    interrupted.set(true);
                }
            }
        });
        assertTrue("compile returned", r.isSuccess());
        final long took = System.currentTimeMillis() - started;
        assertTrue("within the drain and close bounds, not twice the drain: took " + took + " ms",
                   took < AppCompiler.OUTPUT_DRAIN_MILLIS + AppCompiler.LineRelay.CALL_WAIT_MILLIS + 4_000);
        assertFalse("the listener's call was not interrupted under it", interrupted.get());
        assertEquals("the line it never got is counted", Integer.valueOf(1), r.getUndeliveredLines());
        final int atReturn = calls.get();
        release.countDown();
        Thread.sleep(300);
        assertEquals("no call started after compile returned", atReturn, calls.get());
        assertTrue("the app is not left locked", AppCompiler.compile(app, null, 30_000).isSuccess());
    }

    @Test
    public void anInterruptWhileTheListenerCatchesUpStopsDeliveryAndThrows() throws Exception {
        // Review of #62: finish() swallowed the interrupt, let the listener run on for its whole drain, then returned.
        final Path app = appWithPom();
        final Path done = tmp.getRoot().toPath().resolve("done");
        useFakeMaven("i=0; while [ $i -lt 3000 ]; do echo \"[INFO] line $i\"; i=$((i+1)); done; touch '" + done + "'; exit 0");
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<Throwable> thrown = new AtomicReference<Throwable>();
        final Thread caller = new Thread(() -> {
            try {
                AppCompiler.compile(app, null, 30_000, line -> {
                    calls.incrementAndGet();
                    try {
                        Thread.sleep(20);
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            catch (Throwable t) {
                thrown.set(t);
            }
        });
        caller.start();
        final long deadline = System.currentTimeMillis() + 20_000;
        while (!Files.exists(done) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        Thread.sleep(200); // Maven has exited; the listener is catching up
        final long interruptedAt = System.currentTimeMillis();
        caller.interrupt();
        caller.join(20_000);
        assertFalse("the caller returned", caller.isAlive());
        assertTrue("promptly, not after the listener caught up", System.currentTimeMillis() - interruptedAt < 7_000);
        assertTrue("the interruption reached the caller", thrown.get() instanceof InterruptedException);
        final int atThrow = calls.get();
        Thread.sleep(300);
        assertEquals("no line reached the listener after compile threw", atThrow, calls.get());
    }

    @Test
    public void theVerdictReadsWhatQuietWouldHavePrinted() throws Exception {
        // Review of #62: without -q, Maven's [INFO] footer pushed the cause out of a failure's 40-line output tail.
        final Path app = appWithPom();
        useFakeMaven("echo '[ERROR] Could not resolve dependencies: the cause'; "
                     + "i=0; while [ $i -lt 60 ]; do echo \"[INFO] footer $i\"; i=$((i+1)); done; echo '[WARNING] noise'; exit 1");
        final CompileResult r = AppCompiler.compile(app, null, 30_000, line -> { });
        assertTrue("the cause is in the tail", r.getOutputTail().contains("[ERROR] Could not resolve dependencies: the cause"));
        assertTrue("and no [INFO]/[WARNING] line is",
                   r.getOutputTail().stream().noneMatch(l -> l.startsWith("[INFO]") || l.startsWith("[WARNING]")));
    }

    @Test
    public void aTimedOutCompileWithASlowListenerReturnsSoonAfterTheTimeout() throws Exception {
        // Review of #62: after a timeout the full drain still ran, so compile returned well past its budget.
        final Path app = appWithPom();
        useFakeMaven("i=0; while [ $i -lt 2000 ]; do echo \"[INFO] line $i\"; i=$((i+1)); done; exec sleep 60");
        final long started = System.currentTimeMillis();
        final CompileResult r = AppCompiler.compile(app, null, 2_000, line -> {
            try {
                Thread.sleep(20);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(r.isTimedOut());
        final long took = System.currentTimeMillis() - started;
        assertTrue("returned soon after its timeout, not after the full drain: took " + took + " ms",
                   took < 2_000 + AppCompiler.OUTPUT_DRAIN_AFTER_TIMEOUT_MILLIS + 4_000);
        assertTrue("and says what the listener missed", r.getUndeliveredLines() > 0);
    }

    @Test
    public void aListenerSeesMavensProgressSoMavenRunsWithoutQuiet() throws Exception {
        // Review of #62: with -q a build that is working prints nothing, so a listener had no progress to show.
        final Path app = appWithPom();
        final Path args = tmp.getRoot().toPath().resolve("args");
        useFakeMaven("echo \"$@\" >> '" + args + "'");
        AppCompiler.compile(app, null, 30_000);
        AppCompiler.compile(app, null, 30_000, line -> { });
        final List<String> runs = Files.readAllLines(args);
        assertTrue("the 3-argument form stays quiet", Arrays.asList(runs.get(0).split(" ")).contains("-q"));
        assertFalse("a listener gets Maven's progress", Arrays.asList(runs.get(1).split(" ")).contains("-q"));
    }

    @Test
    public void theVerdictIsTheSameWithOrWithoutAListener() throws Exception {
        final Path app = appWithPom();
        useFakeMaven("echo '[ERROR] something went wrong'; printf 'last\\n'; exit 1");
        final CompileResult without = AppCompiler.compile(app, null, 30_000);
        final CompileResult withNull = AppCompiler.compile(app, null, 30_000, null);
        final CompileResult with = AppCompiler.compile(app, null, 30_000, line -> { });
        assertFalse(without.isSuccess());
        assertEquals(without.getOutputTail(), withNull.getOutputTail());
        assertEquals("the relay splits Maven's output exactly as the file reader does",
                     without.getOutputTail(), with.getOutputTail());
        assertEquals(without.getExitCode(), with.getExitCode());
        assertEquals(without.getErrors().size(), with.getErrors().size());
    }

    private void compileQuietly(final Path app) {
        try {
            AppCompiler.compile(app, null, 30_000);
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Path appWithPom() throws Exception {
        final Path app = tmp.newFolder("fakeapp").toPath();
        Files.writeString(app.resolve("pom.xml"), "<project><artifactId>fake</artifactId></project>");
        return app;
    }

    private void useFakeMaven(final String body) throws Exception {
        Assume.assumeTrue("needs a POSIX shell", Files.isExecutable(Path.of("/bin/sh")));
        final Path script = tmp.getRoot().toPath().resolve("fake-mvn.sh");
        Files.writeString(script, "#!/bin/sh\n" + body + "\n");
        script.toFile().setExecutable(true);
        System.setProperty("rumi.appbuilder.mvn", script.toString());
    }

    private static long waitForPid(final Path pidFile) throws Exception {
        final long deadline = System.currentTimeMillis() + 10_000;
        while (!(Files.exists(pidFile) && !Files.readString(pidFile).trim().isEmpty()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        return Long.parseLong(Files.readString(pidFile).trim());
    }

    private static boolean alive(final long pid) throws InterruptedException {
        final long deadline = System.currentTimeMillis() + 5_000;
        boolean alive = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        while (alive && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
            alive = ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
        }
        return alive;
    }
}
