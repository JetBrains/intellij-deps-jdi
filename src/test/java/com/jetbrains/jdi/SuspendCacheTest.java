package com.jetbrains.jdi;

import com.sun.jdi.IncompatibleThreadStateException;
import com.sun.jdi.InvalidStackFrameException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.jetbrains.jdi.JDWPTestConnection.TIMEOUT;
import static com.jetbrains.jdi.JDWPTestConnection.ints;
import static com.jetbrains.jdi.JDWPTestConnection.voidInvokeReply;
import static org.junit.jupiter.api.Assertions.*;

class SuspendCacheTest {
    private final JDWPTestConnection connection = new JDWPTestConnection();
    private VirtualMachineImpl vm;
    private ThreadReferenceImpl thread;

    @BeforeEach
    void attach() throws Exception {
        vm = connection.attach();
        thread = vm.threadMirror(42);
    }

    @AfterEach
    void disconnect() {
        connection.close();
    }

    @Test
    void lateAsyncSuspendDoesNotCacheThreadsAfterResume() throws Exception {
        var suspended = vm.suspendAsync();
        var suspendRequest = vmRequest(JDWP.VirtualMachine.Suspend.COMMAND);
        var resumed = vm.resumeAsync();
        var resumeRequest = vmRequest(JDWP.VirtualMachine.Resume.COMMAND);

        await(vm.targetVM().asyncExecutor.submit(() -> {
            connection.reply(suspendRequest, new byte[0]);
            connection.reply(resumeRequest, new byte[0]);
            // Keep this worker busy until the reader has processed both replies in wire order.
            return JDWP.VirtualMachine.IDSizes.process(vm);
        }));
        await(suspended);
        await(resumed);
        assertThreadListIsNotCached();
    }

    @Test
    void cancelledStaticInvokeDoesNotCacheThreadsAfterResume() throws Exception {
        vm.notifySuspend();
        var type = vm.classType(1);
        var method = MethodImpl.createMethodImpl(vm, type, 2, "run", "()V", null, VMModifiers.STATIC);
        var invoked = type.invokeMethodAsync(thread, method, List.of(), 0);
        var request = connection.alreadyWritten(JDWP.ClassType.COMMAND_SET, JDWP.ClassType.InvokeMethod.COMMAND);
        assertLateInvokeDoesNotCacheThreads(invoked, request);
    }

    @Test
    void cancelledInstanceInvokeDoesNotCacheThreadsAfterResume() throws Exception {
        vm.notifySuspend();
        var type = vm.classType(1);
        var object = vm.objectMirror(4);
        object.setType(type);
        var method = MethodImpl.createMethodImpl(vm, type, 2, "run", "()V", null, 0);
        var invoked = object.invokeMethodAsync(thread, method, List.of(), 0);
        var request = connection.alreadyWritten(JDWP.ObjectReference.COMMAND_SET, JDWP.ObjectReference.InvokeMethod.COMMAND);
        assertLateInvokeDoesNotCacheThreads(invoked, request);
    }

    private void assertLateInvokeDoesNotCacheThreads(CompletableFuture<?> invoked, Packet request) throws Exception {
        assertTrue(invoked.cancel(false));
        resume();
        connection.reply(request, voidInvokeReply());
        // Wait for the async worker to process the invoke reply before reading the thread list.
        await(JDWP.VirtualMachine.IDSizes.processAsync(vm));
        assertThreadListIsNotCached();
    }

    @Test
    void lateSynchronousSuspendDoesNotCacheThreadsAfterResume() throws Exception {
        var suspended = inBackground(() -> {
            vm.suspend();
            return null;
        });
        var suspendRequest = connection.request(JDWP.VirtualMachine.COMMAND_SET, JDWP.VirtualMachine.Suspend.COMMAND);
        resume();
        connection.reply(suspendRequest, new byte[0]);
        await(suspended);
        assertThreadListIsNotCached();
    }

    private void assertThreadListIsNotCached() throws Exception {
        var threads = vm.allThreadsAsync();
        connection.reply(vmRequest(JDWP.VirtualMachine.AllThreads.COMMAND), ints(0));
        assertTrue(await(threads).isEmpty());

        var updatedThreads = vm.allThreadsAsync();
        connection.reply(vmRequest(JDWP.VirtualMachine.AllThreads.COMMAND), oneThread());
        assertEquals(1, await(updatedThreads).size(), "A thread started after Resume must be visible");
    }

    @Test
    void allThreadsAsyncUsesCacheAfterSecondSuspend() throws Exception {
        suspend();
        var firstStop = vm.allThreadsAsync();
        connection.reply(vmRequest(JDWP.VirtualMachine.AllThreads.COMMAND), ints(0));
        assertTrue(await(firstStop).isEmpty());

        resume();
        suspend();
        assertAllThreadsCached();
    }

    @Test
    void fastResumeReplyAllowsCachingAtNextSuspend() throws Exception {
        suspend();
        var originalHandler = connection.onCommand;
        connection.onCommand = request -> {
            assertEquals(JDWP.VirtualMachine.COMMAND_SET, request.cmdSet);
            assertEquals(JDWP.VirtualMachine.Resume.COMMAND, request.cmd);
            connection.reply(request, new byte[0]);
            // The reader must process the Resume reply before writePacket returns.
            assertDoesNotThrow(() -> await(JDWP.VirtualMachine.IDSizes.processAsync(vm)));
        };
        await(vm.resumeAsync());
        connection.onCommand = originalHandler;
        suspend();
        assertAllThreadsCached();
    }

    @Test
    void unrelatedReplyDoesNotEnableThreadCacheWhileResumeIsPending() throws Exception {
        suspend();
        var resumed = vm.resumeAsync();
        var resumeRequest = vmRequest(JDWP.VirtualMachine.Resume.COMMAND);

        await(JDWP.VirtualMachine.IDSizes.processAsync(vm));
        vm.notifySuspend();
        assertThreadListIsNotCached();

        connection.reply(resumeRequest, new byte[0]);
        await(resumed);
    }

    private void assertAllThreadsCached() throws Exception {
        var threads = vm.allThreadsAsync();
        connection.reply(vmRequest(JDWP.VirtualMachine.AllThreads.COMMAND), oneThread());
        assertEquals(thread.uniqueID(), await(threads).getFirst().uniqueID());

        connection.onCommand = request -> fail("Cached allThreadsAsync() sent JDWP command " + request.cmdSet + "/" + request.cmd);
        assertEquals(thread.uniqueID(), await(vm.allThreadsAsync()).getFirst().uniqueID());
    }

    @Test
    void lateFrameCountDoesNotOverwriteNewStop() throws Exception {
        vm.notifySuspend();
        var oldCount = thread.frameCountAsync();
        var oldRequest = threadRequest(JDWP.ThreadReference.FrameCount.COMMAND);
        nextStop();

        var currentCount = thread.frameCountAsync();
        connection.reply(threadRequest(JDWP.ThreadReference.FrameCount.COMMAND), ints(2));
        assertEquals(2, await(currentCount));
        connection.reply(oldRequest, ints(11));
        assertEquals(11, await(oldCount));
        assertEquals(2, await(thread.frameCountAsync()));
    }

    @Test
    void frameCountDuringThreadResumeDoesNotPolluteNextStop() throws Exception {
        checkFrameCountDuringThreadResume(thread::frameCount);
    }

    @Test
    void asyncFrameCountDuringThreadResumeDoesNotPolluteNextStop() throws Exception {
        checkFrameCountDuringThreadResume(() -> await(thread.frameCountAsync()));
    }

    private void checkFrameCountDuringThreadResume(Callable<Integer> frameCount) throws Exception {
        vm.notifySuspend();
        var depth = new AtomicInteger(11);
        var count = new FutureTask<>(frameCount);
        connection.onCommand = packet -> {
            assertEquals(JDWP.ThreadReference.COMMAND_SET, packet.cmdSet);
            if (packet.cmd == JDWP.ThreadReference.FrameCount.COMMAND) {
                connection.reply(packet, ints(depth.get()));
                return;
            }
            assertEquals(JDWP.ThreadReference.Resume.COMMAND, packet.cmd);
            readDuringResumeWrite(count);
            depth.set(2); // The target resumes and immediately hits the next breakpoint.
            connection.reply(packet, new byte[0]);
        };

        thread.resume();
        vm.notifySuspend();
        await(count);
        assertEquals(2, await(thread.frameCountAsync()));
    }

    @Test
    void statusDuringThreadResumeDoesNotStaySuspended() throws Exception {
        checkStatusDuringThreadResume(thread::isSuspended);
    }

    @Test
    void asyncStatusDuringThreadResumeDoesNotStaySuspended() throws Exception {
        checkStatusDuringThreadResume(() -> await(thread.isSuspendedAsync()));
    }

    private void checkStatusDuringThreadResume(Callable<Boolean> isSuspended) throws Exception {
        var suspendStatus = new AtomicInteger(JDWP.SuspendStatus.SUSPEND_STATUS_SUSPENDED);
        var statusRequests = new AtomicInteger();
        var read = new FutureTask<>(isSuspended);
        connection.onCommand = packet -> {
            assertEquals(JDWP.ThreadReference.COMMAND_SET, packet.cmdSet);
            if (packet.cmd == JDWP.ThreadReference.Status.COMMAND) {
                statusRequests.incrementAndGet();
                connection.reply(packet, ints(JDWP.ThreadStatus.RUNNING, suspendStatus.get()));
                return;
            }
            assertEquals(JDWP.ThreadReference.Resume.COMMAND, packet.cmd);
            readDuringResumeWrite(read);
            suspendStatus.set(0);
            connection.reply(packet, new byte[0]);
        };

        assertTrue(isSuspended.call());
        assertTrue(isSuspended.call());
        assertEquals(1, statusRequests.get(), "Suspended status should be cached");
        await(thread.resumeAsync());
        await(read);
        assertFalse(isSuspended.call(), "Thread must be running after Resume");
    }

    @Test
    void lateStatusReplyDoesNotCacheSuspendedAfterResume() throws Exception {
        checkLateStatusReplyAfterResume(() -> inBackground(thread::isSuspended));
    }

    @Test
    void lateAsyncStatusReplyDoesNotCacheSuspendedAfterResume() throws Exception {
        checkLateStatusReplyAfterResume(thread::isSuspendedAsync);
    }

    private void checkLateStatusReplyAfterResume(Supplier<Future<Boolean>> isSuspended) throws Exception {
        var oldStatus = isSuspended.get();
        var oldRequest = connection.request(JDWP.ThreadReference.COMMAND_SET, JDWP.ThreadReference.Status.COMMAND);
        var resumed = thread.resumeAsync();
        var resumeRequest = threadRequest(JDWP.ThreadReference.Resume.COMMAND);

        connection.reply(oldRequest, ints(JDWP.ThreadStatus.RUNNING, JDWP.SuspendStatus.SUSPEND_STATUS_SUSPENDED));
        connection.reply(resumeRequest, new byte[0]);
        assertTrue(await(oldStatus));
        await(resumed);

        var currentStatus = isSuspended.get();
        var currentRequest = connection.request(JDWP.ThreadReference.COMMAND_SET, JDWP.ThreadReference.Status.COMMAND);
        connection.reply(currentRequest, ints(JDWP.ThreadStatus.RUNNING, 0));
        assertFalse(await(currentStatus));
    }

    // Start the read after the debugger reset the cache but before the target receives Resume.
    private static void readDuringResumeWrite(FutureTask<?> read) {
        var caller = Thread.ofPlatform().daemon().start(read);
        var threads = ManagementFactory.getThreadMXBean();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT);
        while (!read.isDone()) {
            var info = threads.getThreadInfo(caller.threadId());
            if (info != null && info.getLockOwnerId() == Thread.currentThread().threadId()) {
                return;
            }
            assertTrue(System.nanoTime() - deadline < 0, "Read neither completed nor waited for Resume");
            Thread.yield();
        }
    }

    @Test
    void lateFrameAsyncFailsAfterResume() throws Exception {
        vm.notifySuspend();
        var oldFrame = thread.frameAsync(0);
        var oldRequest = threadRequest(JDWP.ThreadReference.Frames.COMMAND);
        nextStop();

        var currentFrames = thread.framesAsync();
        connection.reply(threadRequest(JDWP.ThreadReference.Frames.COMMAND), oneFrame(20));
        var currentFrame = await(currentFrames).getFirst();
        connection.reply(oldRequest, oneFrame(10));
        assertResumed(oldFrame);
        assertEquals(20, await(thread.frameAsync(0)).location().codeIndex());
        resume();
        assertThrows(InvalidStackFrameException.class, currentFrame::location);
    }

    @Test
    void lateSynchronousFramesFailAfterResume() throws Exception {
        vm.notifySuspend();
        var frames = inBackground(() -> thread.frames(0, 1));
        var request = connection.request(JDWP.ThreadReference.COMMAND_SET, JDWP.ThreadReference.Frames.COMMAND);
        nextStop();

        connection.reply(request, oneFrame(10));
        assertResumed(frames);
    }

    @Test
    void cachedFrameIsAvailableWhileAllModulesWaitsForReply() throws Exception {
        vm.notifySuspend();
        var frame = thread.frameAsync(0);
        connection.reply(threadRequest(JDWP.ThreadReference.Frames.COMMAND), oneFrame(20));
        await(frame);

        connection.onCommand = request -> {
            assertEquals(JDWP.VirtualMachine.COMMAND_SET, request.cmdSet);
            assertEquals(JDWP.VirtualMachine.AllModules.COMMAND, request.cmd);
            assertTimeoutPreemptively(Duration.ofSeconds(TIMEOUT),
                    () -> assertEquals(20, thread.frameAsync(0).join().location().codeIndex()));
            connection.reply(request, ints(0));
        };
        assertTrue(vm.allModules().isEmpty());
    }

    @Test
    void lateNameDoesNotOverwriteNewStop() throws Exception {
        vm.notifySuspend();
        var oldName = thread.nameAsync();
        var oldRequest = threadRequest(JDWP.ThreadReference.Name.COMMAND);
        nextStop();

        var currentName = thread.nameAsync();
        connection.reply(threadRequest(JDWP.ThreadReference.Name.COMMAND), string("new"));
        assertEquals("new", await(currentName));
        connection.reply(oldRequest, string("old"));
        assertEquals("old", await(oldName));
        assertEquals("new", await(thread.nameAsync()));
    }

    @Test
    void lateAllThreadsDoesNotOverwriteNewStop() throws Exception {
        vm.notifySuspend();
        var oldThreads = vm.allThreadsAsync();
        var oldRequest = vmRequest(JDWP.VirtualMachine.AllThreads.COMMAND);
        nextStop();

        var currentThreads = vm.allThreadsAsync();
        connection.reply(vmRequest(JDWP.VirtualMachine.AllThreads.COMMAND), ints(0));
        assertTrue(await(currentThreads).isEmpty());
        connection.reply(oldRequest, oneThread());
        assertEquals(thread.uniqueID(), await(oldThreads).getFirst().uniqueID());
        assertEquals(0, await(vm.allThreadsAsync()).size());
    }

    @Test
    void requestsFromRunningVmDoNotPopulateSuspendedCache() throws Exception {
        var name = thread.nameAsync();
        var nameRequest = threadRequest(JDWP.ThreadReference.Name.COMMAND);
        var threads = vm.allThreadsAsync();
        var threadsRequest = vmRequest(JDWP.VirtualMachine.AllThreads.COMMAND);
        vm.notifySuspend();
        connection.reply(nameRequest, string("old"));
        connection.reply(threadsRequest, oneThread());
        assertEquals("old", await(name));
        assertEquals(thread.uniqueID(), await(threads).getFirst().uniqueID());

        var currentName = thread.nameAsync();
        var currentThreads = vm.allThreadsAsync();
        connection.reply(threadRequest(JDWP.ThreadReference.Name.COMMAND), string("new"));
        connection.reply(vmRequest(JDWP.VirtualMachine.AllThreads.COMMAND), ints(0));
        assertEquals("new", await(currentName));
        assertTrue(await(currentThreads).isEmpty());
    }

    private void nextStop() throws Exception {
        resume();
        vm.notifySuspend();
    }

    private void suspend() throws Exception {
        var suspended = vm.suspendAsync();
        connection.reply(vmRequest(JDWP.VirtualMachine.Suspend.COMMAND), new byte[0]);
        await(suspended);
    }

    private void resume() throws Exception {
        var resumed = vm.resumeAsync();
        connection.reply(vmRequest(JDWP.VirtualMachine.Resume.COMMAND), new byte[0]);
        await(resumed);
    }

    private Packet threadRequest(int command) {
        return connection.alreadyWritten(JDWP.ThreadReference.COMMAND_SET, command);
    }

    private Packet vmRequest(int command) {
        return connection.alreadyWritten(JDWP.VirtualMachine.COMMAND_SET, command);
    }

    private byte[] oneThread() {
        return ByteBuffer.allocate(12).putInt(1).putLong(thread.uniqueID()).array();
    }

    private static byte[] string(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(Integer.BYTES + bytes.length).putInt(bytes.length).put(bytes).array();
    }

    private static byte[] oneFrame(long codeIndex) {
        return ByteBuffer.allocate(37).putInt(1).putLong(1) // one frame, ID 1
                .put((byte) JDWP.TypeTag.CLASS).putLong(2).putLong(3).putLong(codeIndex).array();
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.get(TIMEOUT, TimeUnit.SECONDS);
    }

    private static <T> Future<T> inBackground(Callable<T> action) {
        var task = new FutureTask<>(action);
        Thread.ofPlatform().daemon().start(task);
        return task;
    }

    private static void assertResumed(Future<?> frames) {
        var failure = assertThrows(ExecutionException.class, () -> await(frames));
        assertInstanceOf(IncompatibleThreadStateException.class, failure.getCause());
    }
}
