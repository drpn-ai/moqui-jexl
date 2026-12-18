/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 *
 * To the extent possible under law, the author(s) have dedicated all
 * copyright and related and neighboring rights to this software to the
 * public domain worldwide. This software is distributed without any
 * warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication
 * along with this software (see the LICENSE.md file). If not, see
 * <http://creativecommons.org/publicdomain/zero/1.0/>.
 */
package org.moqui.jexl

import groovy.transform.CompileStatic
import org.moqui.Moqui
import org.moqui.context.ExecutionContextFactory
import org.moqui.util.SystemBinding
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The one lane user scripts run in, inside the application's own server. A few dedicated threads (never request
 * threads); one running script per owner key; a capped number waiting, each for a limited time; no start inside an open
 * transaction; a kill switch. A script that ignores its stop past the time limit plus a grace period is STUCK: its
 * thread is given up (a fresh one takes its place) but its owner stays blocked until it really ends, and once the
 * number of stuck runs reaches its cap every new run is held, so a pile of stuck threads can never grow.
 *
 * A run past its time is stopped by a flag (stopRequested), never by interrupting its thread: an interrupt that lands in
 * a Moqui transaction's commit closes Bitronix's journal, a FileChannel the whole server shares, and no transaction can
 * begin until restart (DAR-BE-499: prod down 2026-12-15 and 2026-12-18). Only JEXL evaluation, which never reaches
 * Moqui, is interrupted, inside interruptible(); everything else checks the flag between steps.
 *
 * Settings (SystemBinding.getPropOrEnv): jexl_scripts_enabled (true), jexl_lane_threads (2), jexl_lane_queue (4),
 * jexl_lane_wait_ms (30000), jexl_lane_grace_ms (1000), jexl_lane_stuck_cap (2). Thread and queue sizes are read when
 * the lane starts; the rest on every run.
 */
@CompileStatic
class ScriptLane {
    private static final Logger logger = LoggerFactory.getLogger(ScriptLane)

    private static final Closure<Boolean> DEFAULT_IN_TRANSACTION = { ->
        ExecutionContextFactory ecf = Moqui.getExecutionContextFactory()
        return ecf != null && ecf.getTransaction().isTransactionInPlace()
    }
    /** Whether the calling thread is inside a transaction; replaced in tests. */
    static Closure<Boolean> inTransaction = DEFAULT_IN_TRANSACTION

    /** Test seam: runs on the lane thread before the work is claimed (to simulate a thread that starts late). */
    static Closure beforeStart = null

    private static volatile Boolean runtimeEnabled = null
    private static final AtomicInteger THREAD_COUNT = new AtomicInteger()
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool({ Runnable task ->
        Thread thread = new Thread(task, "jexl-script-${THREAD_COUNT.incrementAndGet()}".toString())
        thread.daemon = true
        thread.priority = Thread.NORM_PRIORITY - 1
        return thread
    } as ThreadFactory)

    private static volatile Semaphore threadSlots = new Semaphore(intSetting('jexl_lane_threads', 2))
    private static volatile int queueCap = intSetting('jexl_lane_queue', 4)
    private static final ConcurrentHashMap<String, Semaphore> OWNERS = new ConcurrentHashMap<>()
    private static final AtomicInteger WAITING = new AtomicInteger()
    private static final AtomicInteger RUNNING = new AtomicInteger()
    private static final AtomicInteger STUCK = new AtomicInteger()
    private static final ThreadLocal<RunState> CURRENT = new ThreadLocal<>()

    /** Whether the lane run on this thread is past its time and must stop; false outside a lane run. */
    static boolean stopRequested() {
        RunState state = CURRENT.get()
        return state != null && state.stopRequested
    }

    /**
     * Runs work where an interrupt is safe: code that never reaches Moqui (no service, entity or transaction), such as
     * JEXL evaluation. A stop while it runs interrupts the thread; a stop already requested interrupts it at once. On
     * the way out any interrupt still pending is cleared, so it can never land in the Moqui code that follows. Outside
     * a lane run it just runs work.
     */
    static <T> T interruptible(Callable<T> work) {
        RunState state = CURRENT.get()
        if (state == null) return work.call()
        synchronized (state) {
            state.interruptible = true
            if (state.stopRequested) Thread.currentThread().interrupt()
        }
        try {
            return work.call()
        } finally {
            synchronized (state) {
                state.interruptible = false
                Thread.interrupted()
            }
        }
    }

    /** Asks a run to stop: sets its flag, and interrupts it only while it is inside interruptible(). */
    private static void requestStop(RunState state) {
        synchronized (state) {
            state.stopRequested = true
            if (state.interruptible && state.thread != null) state.thread.interrupt()
        }
    }

    static boolean enabled() {
        String setting = SystemBinding.getPropOrEnv('jexl_scripts_enabled')
        if (setting != null && setting.trim().equalsIgnoreCase('false')) return false
        return runtimeEnabled != Boolean.FALSE
    }

    /** The runtime toggle; the setting jexl_scripts_enabled=false still wins. */
    static void setEnabled(boolean enabled) { runtimeEnabled = enabled }

    static int stuckCount() { STUCK.get() }

    static int runningCount() { RUNNING.get() }

    static int waitingCount() { WAITING.get() }

    static void resetForTests() {
        inTransaction = DEFAULT_IN_TRANSACTION
        beforeStart = null
        runtimeEnabled = null
        threadSlots = new Semaphore(intSetting('jexl_lane_threads', 2))
        queueCap = intSetting('jexl_lane_queue', 4)
        OWNERS.clear()
        WAITING.set(0)
        RUNNING.set(0)
        STUCK.set(0)
    }

    /** A user script's run. */
    static LaneResult run(String ownerKey, long timeoutMs, Callable<Object> work) { run(ownerKey, timeoutMs, work, true) }

    /**
     * Runs work on a lane thread and waits for it, at most timeoutMs. userCode false (a .jexl file that ships with the
     * application) skips the transaction check and the kill switch; the owner slot, queue and stuck handling still apply.
     * Every user-script caller passes its owner (a user, a deployment owner); a user script that comes without one falls
     * back to one shared slot, so a forgotten key can never lift the one-at-a-time rule. Application code without an
     * owner takes no owner slot (the thread and queue caps still apply).
     */
    static LaneResult run(String ownerKey, long timeoutMs, Callable<Object> work, boolean userCode) {
        if (userCode && !enabled()) return LaneResult.of('DISABLED', 'Scripts are switched off on this server.')
        if (userCode && inTransaction.call()) {
            return LaneResult.of('IN_TRANSACTION', 'A script cannot start inside an open transaction.')
        }
        // NOTE: application code (userCode false) never waits on user scripts' back-pressure: no stuck cap, no queue,
        // no shared thread slot (it still has its time limit and stuck handling)
        int stuckNow = STUCK.get()
        if (userCode && stuckNow >= intSetting('jexl_lane_stuck_cap', 2)) {
            return LaneResult.of('HELD', "scripts are paused: ${stuckNow} stuck runs".toString())
        }
        if (userCode && WAITING.incrementAndGet() > queueCap) {
            WAITING.decrementAndGet()
            return LaneResult.of('BUSY', 'Scripts are busy right now; try again in a moment.')
        }

        String key = ownerKey ?: '-'
        Semaphore owner = (ownerKey || userCode) ? OWNERS.computeIfAbsent(key, { String k -> new Semaphore(1) }) : null
        Semaphore threads = userCode ? threadSlots : null
        long waitMs = intSetting('jexl_lane_wait_ms', 30_000)
        long deadline = System.currentTimeMillis() + waitMs
        try {
            if (owner != null && !owner.tryAcquire(waitMs, TimeUnit.MILLISECONDS)) {
                return LaneResult.of('HELD', "Another script of the same owner ran past ${waitMs} ms; this one was held.".toString())
            }
            if (threads != null && !threads.tryAcquire(Math.max(0L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS)) {
                owner?.release()
                return LaneResult.of('HELD', "Every script thread was busy for ${waitMs} ms; this run was held.".toString())
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt()
            return LaneResult.of('HELD', 'Interrupted while waiting for a script thread.')
        } finally {
            if (userCode) WAITING.decrementAndGet()
        }

        RunState state = new RunState()
        Future<Object> future = EXECUTOR.submit({ ->
            Closure hook = beforeStart
            if (hook != null) { try { hook.call() } catch (InterruptedException ignored) { Thread.interrupted() } }
            synchronized (state) {
                // NOTE: the caller gave up before this thread started and already returned the slots
                if (state.abandoned) return null
                state.started = true
                state.thread = Thread.currentThread()
            }
            RUNNING.incrementAndGet()
            CURRENT.set(state)
            try {
                return work.call()
            } finally {
                CURRENT.remove()
                RUNNING.decrementAndGet()
                synchronized (state) {
                    state.finished = true
                    if (state.stuck) {
                        STUCK.decrementAndGet()
                        logger.info("jexl script no longer stuck owner=${key} thread=${Thread.currentThread().name}")
                    } else {
                        threads?.release()
                    }
                    owner?.release()
                }
                state.done.countDown()
            }
        } as Callable<Object>)

        try {
            return new LaneResult('OK', future.get(timeoutMs, TimeUnit.MILLISECONDS), null, null, false)
        } catch (TimeoutException ignored) {
            requestStop(state)
            synchronized (state) {
                if (!state.started) {
                    // NOTE: never started: nothing will run its cleanup, so the slots go back here and it is not stuck
                    state.abandoned = true
                    threads?.release()
                    owner?.release()
                    return new LaneResult('TIME', null, null, "The script did not start within ${timeoutMs} ms.".toString(), false)
                }
            }
            boolean ended
            try {
                ended = state.done.await(intSetting('jexl_lane_grace_ms', 1_000), TimeUnit.MILLISECONDS)
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt()
                ended = false
            }
            boolean stuck = false
            if (!ended) {
                synchronized (state) {
                    if (!state.finished) {
                        state.stuck = true
                        stuck = true
                        STUCK.incrementAndGet()
                        // NOTE: the thread slot goes back now, so a fresh thread takes the stuck one's place
                        threads?.release()
                        logger.warn("jexl script stuck owner=${key} thread=jexl-script (ignored its stop past ${timeoutMs} ms)")
                    }
                }
            }
            return new LaneResult('TIME', null, null, "The script ran past ${timeoutMs} ms and was stopped.".toString(), stuck)
        } catch (ExecutionException e) {
            return new LaneResult('FAILED', null, e.cause ?: e, null, false)
        } catch (InterruptedException e) {
            requestStop(state)
            synchronized (state) {
                if (!state.started) {
                    state.abandoned = true
                    threads?.release()
                    owner?.release()
                }
            }
            Thread.currentThread().interrupt()
            return new LaneResult('FAILED', null, e, 'Interrupted while waiting for the script.', false)
        }
    }

    private static int intSetting(String name, int defaultValue) {
        String raw = SystemBinding.getPropOrEnv(name)
        if (raw == null || raw.trim().isEmpty()) return defaultValue
        try {
            int value = Integer.parseInt(raw.trim())
            return value >= 0 ? value : defaultValue
        } catch (NumberFormatException ignored) {
            return defaultValue
        }
    }

    private static class RunState {
        boolean started = false
        boolean abandoned = false
        boolean finished = false
        boolean stuck = false
        volatile boolean stopRequested = false
        boolean interruptible = false
        Thread thread = null
        final CountDownLatch done = new CountDownLatch(1)
    }
}

/** How a lane run ended: OK, HELD, DISABLED, BUSY, TIME, FAILED or IN_TRANSACTION. */
@CompileStatic
class LaneResult {
    final String status
    final Object value
    final Throwable error
    final String message
    final boolean stuck

    LaneResult(String status, Object value, Throwable error, String message, boolean stuck) {
        this.status = status
        this.value = value
        this.error = error
        this.message = message
        this.stuck = stuck
    }

    static LaneResult of(String status, String message) { new LaneResult(status, null, null, message, false) }
}
