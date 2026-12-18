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

import spock.lang.Specification

import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/** The lane every user script runs in: owner slots, a capped queue, holds, the kill switch and stuck threads. */
class ScriptLaneTests extends Specification {
    static final List<String> PROPS = ['jexl_lane_threads', 'jexl_lane_queue', 'jexl_lane_wait_ms', 'jexl_lane_grace_ms',
                                       'jexl_lane_stuck_cap', 'jexl_scripts_enabled']

    def setup() { reset() }

    /**
     * resetForTests, then no open transaction: the real check boots Moqui (~30 s) on whichever caller runs first, and
     * the callers queued behind that boot then race for their owner slot. The two transaction tests set their own.
     */
    private static void reset() {
        ScriptLane.resetForTests()
        ScriptLane.inTransaction = { -> false }
    }

    def cleanup() {
        PROPS.each { System.clearProperty(it) }
        ScriptLane.resetForTests()
    }

    private static LaneResultHolder async(String owner, long timeoutMs, Callable<Object> work) {
        LaneResultHolder holder = new LaneResultHolder()
        holder.thread = Thread.start { holder.result = ScriptLane.run(owner, timeoutMs, work) }
        return holder
    }

    def "oneOwnerRunsOneAtATime"() {
        given:
        CountDownLatch release = new CountDownLatch(1)
        CountDownLatch firstStarted = new CountDownLatch(1)
        AtomicBoolean secondStartedEarly = new AtomicBoolean(false)
        AtomicBoolean firstDone = new AtomicBoolean(false)

        when:
        LaneResultHolder first = async('A', 5_000L, { firstStarted.countDown(); release.await(); firstDone.set(true); 1 } as Callable<Object>)
        firstStarted.await(2, TimeUnit.SECONDS)
        LaneResultHolder second = async('A', 5_000L, { if (!firstDone.get()) secondStartedEarly.set(true); 2 } as Callable<Object>)
        LaneResult other = ScriptLane.run('B', 5_000L, { 3 } as Callable<Object>)
        release.countDown()
        first.thread.join(); second.thread.join()

        then:
        other.status == 'OK' && other.value == 3
        first.result.value == 1
        second.result.value == 2
        !secondStartedEarly.get()
    }

    def "aFullQueueIsBusy"() {
        given:
        System.setProperty('jexl_lane_threads', '1')
        System.setProperty('jexl_lane_queue', '1')
        reset()
        CountDownLatch release = new CountDownLatch(1)
        CountDownLatch started = new CountDownLatch(1)

        when:
        LaneResultHolder running = async('A', 5_000L, { started.countDown(); release.await(); 1 } as Callable<Object>)
        started.await(2, TimeUnit.SECONDS)
        LaneResultHolder waiting = async('B', 5_000L, { 2 } as Callable<Object>)
        Thread.sleep(200)
        LaneResult third = ScriptLane.run('C', 5_000L, { 3 } as Callable<Object>)
        release.countDown()
        running.thread.join(); waiting.thread.join()

        then:
        third.status == 'BUSY'
        waiting.result.status == 'OK'
    }

    def "aLongWaitIsHeld"() {
        given:
        System.setProperty('jexl_lane_wait_ms', '50')
        reset()
        CountDownLatch release = new CountDownLatch(1)
        CountDownLatch started = new CountDownLatch(1)

        when:
        LaneResultHolder running = async('A', 5_000L, { started.countDown(); release.await(); 1 } as Callable<Object>)
        started.await(2, TimeUnit.SECONDS)
        LaneResult held = ScriptLane.run('A', 5_000L, { 2 } as Callable<Object>)
        release.countDown()
        running.thread.join()

        then:
        held.status == 'HELD'
    }

    def "theKillSwitchStopsNewRuns"() {
        given:
        AtomicBoolean ran = new AtomicBoolean(false)

        when:
        ScriptLane.setEnabled(false)
        LaneResult off = ScriptLane.run('A', 1_000L, { ran.set(true); 1 } as Callable<Object>)
        ScriptLane.setEnabled(true)
        LaneResult on = ScriptLane.run('A', 1_000L, { 2 } as Callable<Object>)

        then:
        off.status == 'DISABLED'
        !ran.get()
        on.status == 'OK'
    }

    def "theSettingAlsoStopsRuns"() {
        given:
        System.setProperty('jexl_scripts_enabled', 'false')

        expect:
        ScriptLane.run('A', 1_000L, { 1 } as Callable<Object>).status == 'DISABLED'
    }

    def "insideATransactionIsRefused"() {
        given:
        ScriptLane.inTransaction = { -> true }

        expect:
        ScriptLane.run('A', 1_000L, { 1 } as Callable<Object>).status == 'IN_TRANSACTION'
    }

    def "applicationCodeSkipsTheTransactionAndSwitchChecks"() {
        given:
        ScriptLane.inTransaction = { -> true }
        ScriptLane.setEnabled(false)

        expect:
        ScriptLane.run('.jexl', 1_000L, { 1 } as Callable<Object>, false).status == 'OK'
    }

    def "aFailureCarriesItsCause"() {
        when:
        LaneResult failed = ScriptLane.run('A', 1_000L, { throw new IllegalStateException('boom') } as Callable<Object>)

        then:
        failed.status == 'FAILED'
        failed.error instanceof IllegalStateException
    }

    def "stuckRunsPastTheCapPauseTheLane"() {
        given:
        System.setProperty('jexl_lane_stuck_cap', '2')
        System.setProperty('jexl_lane_grace_ms', '50')
        reset()
        AtomicBoolean spin = new AtomicBoolean(true)
        Callable<Object> ignoresInterrupts = { ->
            while (spin.get()) { Thread.onSpinWait() }
            return 0
        } as Callable<Object>

        when:
        LaneResult one = ScriptLane.run('A', 50L, ignoresInterrupts)
        LaneResult two = ScriptLane.run('B', 50L, ignoresInterrupts)
        int stuckBefore = ScriptLane.stuckCount()
        LaneResult paused = ScriptLane.run('C', 1_000L, { 3 } as Callable<Object>)
        spin.set(false)
        long until = System.currentTimeMillis() + 2_000L
        while (ScriptLane.stuckCount() > 0 && System.currentTimeMillis() < until) Thread.sleep(10)
        LaneResult after = ScriptLane.run('C', 1_000L, { 4 } as Callable<Object>)

        then:
        one.status == 'TIME' && one.stuck
        two.status == 'TIME' && two.stuck
        stuckBefore == 2
        paused.status == 'HELD'
        paused.message.contains('scripts are paused: 2 stuck runs')
        after.status == 'OK' && after.value == 4
    }

    def "aRunPastItsTimeNeverClosesAFileChannelItIsWriting"() {
        // DAR-BE-499: Bitronix's journal is one JVM-wide FileChannel; an interrupt during its write closes it
        // (ClosedByInterruptException) and no transaction can begin until restart (prod 2026-12-15, 2026-12-18)
        given:
        System.setProperty('jexl_lane_grace_ms', '50')
        reset()
        File file = File.createTempFile('jexl-lane-journal', '.log')
        file.deleteOnExit()
        FileChannel journal = FileChannel.open(file.toPath(), StandardOpenOption.WRITE)
        CountDownLatch ended = new CountDownLatch(1)
        AtomicReference<Throwable> failure = new AtomicReference<>()

        when:
        LaneResult timed = ScriptLane.run('A', 50L, { ->
            try {
                long until = System.currentTimeMillis() + 400L
                while (System.currentTimeMillis() < until) journal.write(ByteBuffer.wrap(new byte[512]))
            } catch (Throwable t) {
                failure.set(t)
            } finally {
                ended.countDown()
            }
            return 1
        } as Callable<Object>)
        ended.await(3, TimeUnit.SECONDS)
        int written = journal.isOpen() ? journal.write(ByteBuffer.wrap(new byte[8])) : -1

        then:
        timed.status == 'TIME'
        failure.get() == null
        journal.isOpen()
        written == 8

        cleanup:
        journal?.close()
        long until = System.currentTimeMillis() + 2_000L
        while (ScriptLane.stuckCount() > 0 && System.currentTimeMillis() < until) Thread.sleep(10)
    }

    def "aRunThatChecksTheStopFlagIsNotStuck"() {
        given:
        AtomicBoolean interrupted = new AtomicBoolean(false)

        when:
        LaneResult timed = ScriptLane.run('A', 50L, { ->
            long until = System.currentTimeMillis() + 10_000L
            while (!ScriptLane.stopRequested() && System.currentTimeMillis() < until) Thread.onSpinWait()
            interrupted.set(Thread.currentThread().isInterrupted())
            1
        } as Callable<Object>)

        then:
        timed.status == 'TIME'
        !timed.stuck
        !interrupted.get()
        ScriptLane.stuckCount() == 0
        !ScriptLane.stopRequested()
    }

    def "onlyAnInterruptibleSectionIsInterruptedAndItLeavesNoInterruptBehind"() {
        given:
        AtomicBoolean sectionInterrupted = new AtomicBoolean(false)
        AtomicBoolean pendingAfter = new AtomicBoolean(true)
        AtomicBoolean stopSeenAfter = new AtomicBoolean(false)
        CountDownLatch ended = new CountDownLatch(1)

        when:
        LaneResult timed = ScriptLane.run('A', 50L, { ->
            try {
                ScriptLane.interruptible({ -> Thread.sleep(10_000L); 0 } as Callable<Object>)
            } catch (InterruptedException ignored) {
                sectionInterrupted.set(true)
            }
            pendingAfter.set(Thread.currentThread().isInterrupted())
            stopSeenAfter.set(ScriptLane.stopRequested())
            ended.countDown()
            1
        } as Callable<Object>)
        ended.await(3, TimeUnit.SECONDS)

        then:
        timed.status == 'TIME'
        !timed.stuck
        sectionInterrupted.get()
        !pendingAfter.get()
        stopSeenAfter.get()
    }

    def "aStopAlreadyRequestedInterruptsASectionAtOnce"() {
        given:
        AtomicBoolean interruptedAtOnce = new AtomicBoolean(false)
        CountDownLatch ended = new CountDownLatch(1)

        when:
        LaneResult timed = ScriptLane.run('A', 50L, { ->
            while (!ScriptLane.stopRequested()) Thread.onSpinWait()
            try {
                ScriptLane.interruptible({ -> Thread.sleep(10_000L); 0 } as Callable<Object>)
            } catch (InterruptedException ignored) {
                interruptedAtOnce.set(true)
            }
            ended.countDown()
            1
        } as Callable<Object>)
        ended.await(3, TimeUnit.SECONDS)

        then:
        timed.status == 'TIME'
        interruptedAtOnce.get()
    }

    def "outsideALaneRunNothingIsStoppedOrInterrupted"() {
        expect:
        !ScriptLane.stopRequested()
        ScriptLane.interruptible({ -> 7 } as Callable<Object>) == 7
        !Thread.currentThread().isInterrupted()
    }

    def "applicationCodeWithoutAnOwnerDoesNotSerialize"() {
        given:
        CountDownLatch release = new CountDownLatch(1)
        CountDownLatch firstStarted = new CountDownLatch(1)

        when:
        Thread first = Thread.start { ScriptLane.run(null, 5_000L, { firstStarted.countDown(); release.await(); 1 } as Callable<Object>, false) }
        firstStarted.await(2, TimeUnit.SECONDS)
        LaneResult second = ScriptLane.run(null, 1_000L, { 2 } as Callable<Object>, false)
        release.countDown()
        first.join()

        then:
        second.status == 'OK'
    }

    def "aUserScriptWithoutAnOwnerFallsBackToOneSharedSlot"() {
        given:
        System.setProperty('jexl_lane_wait_ms', '100')
        reset()
        CountDownLatch release = new CountDownLatch(1)
        CountDownLatch firstStarted = new CountDownLatch(1)

        when:
        LaneResultHolder first = async(null, 5_000L, { firstStarted.countDown(); release.await(); 1 } as Callable<Object>)
        firstStarted.await(2, TimeUnit.SECONDS)
        LaneResult second = ScriptLane.run(null, 1_000L, { 2 } as Callable<Object>)
        release.countDown()
        first.thread.join()

        then:
        second.status == 'HELD'
        first.result.status == 'OK'
    }

    def "aRunCancelledBeforeItStartsLeaksNothing"() {
        given:
        System.setProperty('jexl_lane_grace_ms', '50')
        reset()
        AtomicBoolean ran = new AtomicBoolean(false)
        ScriptLane.beforeStart = { -> Thread.sleep(400) }

        when:
        LaneResult late = ScriptLane.run('A', 50L, { ran.set(true); 1 } as Callable<Object>)
        ScriptLane.beforeStart = null
        Thread.sleep(500)
        LaneResult next = ScriptLane.run('A', 1_000L, { 2 } as Callable<Object>)

        then:
        late.status == 'TIME'
        !late.stuck
        ScriptLane.stuckCount() == 0
        !ran.get()
        next.status == 'OK'
    }

    static class LaneResultHolder {
        Thread thread
        volatile LaneResult result
    }

    def "applicationCodeIgnoresUserBackPressure"() {
        given:
        System.setProperty('jexl_lane_stuck_cap', '1')
        System.setProperty('jexl_lane_grace_ms', '50')
        reset()
        AtomicBoolean spin = new AtomicBoolean(true)

        when:
        LaneResult stuck = ScriptLane.run('A', 50L, { -> while (spin.get()) { Thread.onSpinWait() }; 0 } as Callable<Object>)
        LaneResult userHeld = ScriptLane.run('B', 1_000L, { 1 } as Callable<Object>)
        LaneResult app = ScriptLane.run(null, 1_000L, { 2 } as Callable<Object>, false)
        spin.set(false)

        then:
        stuck.stuck
        userHeld.status == 'HELD'
        app.status == 'OK' && app.value == 2

        cleanup:
        spin.set(false)
        long until = System.currentTimeMillis() + 3_000L
        while (ScriptLane.stuckCount() > 0 && System.currentTimeMillis() < until) Thread.sleep(10)
    }
}
