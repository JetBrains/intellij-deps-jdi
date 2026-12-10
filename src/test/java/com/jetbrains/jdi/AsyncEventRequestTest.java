package com.jetbrains.jdi;

import com.sun.jdi.InternalException;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.InvalidRequestStateException;
import com.sun.jdi.request.StepRequest;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static com.jetbrains.jdi.JDWPTestConnection.TIMEOUT;
import static com.jetbrains.jdi.JDWPTestConnection.ints;
import static org.junit.jupiter.api.Assertions.*;

class AsyncEventRequestTest {
    private static final int REQUEST_ID = 42;

    @Test
    void requestAndLatencyCallbacksRunOnTargetExecutor() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = (EventRequestManagerImpl.ThreadVisibleEventRequestImpl) manager.createMethodEntryRequest();
            var thread = vm.threadMirror(51);
            var worker = vm.targetVM().asyncExecutor.submit(Thread::currentThread).get(TIMEOUT, TimeUnit.SECONDS);

            var latency = completionThread(vm.measureLatency());
            var enabled = completionThread(manager.setEnabledAsync(request, true));
            connection.reply(expectSet(connection), ints(REQUEST_ID));
            assertSame(worker, enabled.get(TIMEOUT, TimeUnit.SECONDS));
            assertSame(worker, latency.get(TIMEOUT, TimeUnit.SECONDS));

            var added = completionThread(request.addThreadFilterAsync(thread));
            connection.reply(expectClear(connection, JDWP.EventKind.METHOD_ENTRY, REQUEST_ID), new byte[0]);
            connection.reply(expectSet(connection), ints(REQUEST_ID + 1));
            assertSame(worker, added.get(TIMEOUT, TimeUnit.SECONDS));

            var removed = completionThread(request.removeThreadFilterAsync(thread));
            connection.reply(expectClear(connection, JDWP.EventKind.METHOD_ENTRY, REQUEST_ID + 1), new byte[0]);
            connection.reply(expectSet(connection), ints(REQUEST_ID + 2));
            assertSame(worker, removed.get(TIMEOUT, TimeUnit.SECONDS));

            var disabled = completionThread(manager.setEnabledAsync(request, false));
            connection.reply(expectClear(connection, JDWP.EventKind.METHOD_ENTRY, REQUEST_ID + 2), new byte[0]);
            assertSame(worker, disabled.get(TIMEOUT, TimeUnit.SECONDS));
        }
    }

    private static CompletableFuture<Thread> completionThread(CompletableFuture<?> future) {
        return future.thenApply(ignored -> Thread.currentThread());
    }

    @Test
    void cancellingDisableStillAppliesClearReply() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createMethodEntryRequest();
            var enabled = manager.setEnabledAsync(request, true);
            connection.reply(expectSet(connection), ints(REQUEST_ID));
            enabled.get(TIMEOUT, TimeUnit.SECONDS);

            var disabled = manager.setEnabledAsync(request, false);
            var clear = expectClear(connection, JDWP.EventKind.METHOD_ENTRY);
            assertTrue(disabled.cancel(false));
            connection.reply(clear, new byte[0]);
            expectNoMoreCommands(connection, vm);
            assertFalse(request.isEnabled());
        }
    }

    @Test
    void firstEventIsDeliveredBeforeSetWriteReturns() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createThreadStartRequest();
            connection.onCommand = set -> {
                assertEquals(JDWP.EventRequest.COMMAND_SET, set.cmdSet);
                assertEquals(JDWP.EventRequest.Set.COMMAND, set.cmd);
                connection.reply(set, ints(REQUEST_ID));
                connection.threadStart(REQUEST_ID, 51);
                var events = assertDoesNotThrow(() -> vm.eventQueue().remove(TimeUnit.SECONDS.toMillis(TIMEOUT)));
                assertNotNull(events, "First ThreadStart event was lost");
                assertSame(request, events.iterator().next().request());
            };
            var enabled = vm.targetVM().asyncExecutor.submit(() -> {
                var result = manager.setEnabledAsync(request, true);
                assertFalse(result.isDone(), "Public completion must run after this executor task");
                return result;
            }).get(TIMEOUT, TimeUnit.SECONDS);
            enabled.get(TIMEOUT, TimeUnit.SECONDS);
            assertSame(request, manager.request(JDWP.EventKind.THREAD_START, REQUEST_ID));
        }
    }

    @Test
    void clearDisablesRequestBeforeTheNextEvent() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createThreadStartRequest();
            var enabled = manager.setEnabledAsync(request, true);
            connection.reply(expectSet(connection), ints(REQUEST_ID));
            enabled.get(TIMEOUT, TimeUnit.SECONDS);

            connection.onCommand = clear -> {
                connection.reply(clear, new byte[0]);
                connection.threadStart(0, 51); // Unsolicited event following the Clear reply.
                assertNotNull(assertDoesNotThrow(() -> vm.eventQueue().remove(TimeUnit.SECONDS.toMillis(TIMEOUT))));
                assertFalse(request.isEnabled());
            };
            manager.setEnabledAsync(request, false).get(TIMEOUT, TimeUnit.SECONDS);
        }
    }

    @Test
    void replyHandlerSelectsReaderThread() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var handled = JDWP.VirtualMachine.AllThreads.processAsync(vm,
                    reply -> assertInstanceOf(TargetVM.ReaderThread.class, Thread.currentThread()));
            connection.reply(connection.request(JDWP.VirtualMachine.COMMAND_SET, JDWP.VirtualMachine.AllThreads.COMMAND), ints(0));
            handled.get(TIMEOUT, TimeUnit.SECONDS);

            var clear = completionThread(JDWP.EventRequest.Clear.processAsync(vm, (byte) JDWP.EventKind.THREAD_START, REQUEST_ID));
            connection.reply(expectClear(connection, JDWP.EventKind.THREAD_START), new byte[0]);
            var worker = vm.targetVM().asyncExecutor.submit(Thread::currentThread).get(TIMEOUT, TimeUnit.SECONDS);
            assertSame(worker, clear.get(TIMEOUT, TimeUnit.SECONDS));
        }
    }

    @Test
    void repeatedEnableSharesSetAndDeleteSendsClearUntilOneSucceeds() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createMethodEntryRequest();
            var enabled = manager.setEnabledAsync(request, true);
            var repeatedEnable = manager.setEnabledAsync(request, true);
            var set = expectSet(connection);
            assertFalse(repeatedEnable.isDone());

            var firstReply = assertTimeoutPreemptively(Duration.ofSeconds(TIMEOUT), () -> manager.deleteEventRequestAsync(request));
            assertFalse(manager.methodEntryRequests().contains(request));
            assertTrue(enabled.cancel(false));
            connection.reply(set, ints(REQUEST_ID));
            repeatedEnable.get(TIMEOUT, TimeUnit.SECONDS);

            var firstClear = connection.request(JDWP.EventRequest.COMMAND_SET, JDWP.EventRequest.Clear.COMMAND);
            assertClear(firstClear, JDWP.EventKind.METHOD_ENTRY, REQUEST_ID);
            var secondReply = manager.deleteEventRequestAsync(request);
            var secondClear = expectClear(connection, JDWP.EventKind.METHOD_ENTRY);
            assertFalse(firstReply.isDone());
            assertFalse(secondReply.isDone());
            assertNull(manager.request(JDWP.EventKind.METHOD_ENTRY, REQUEST_ID));

            connection.reply(secondClear, new byte[0]);
            secondReply.get(TIMEOUT, TimeUnit.SECONDS);
            assertFalse(request.isEnabled());
            assertEquals(Future.State.SUCCESS, manager.deleteEventRequestAsync(request).state());
            connection.reply(firstClear, JDWP.Error.INTERNAL, new byte[0]);
            assertInstanceOf(InternalException.class,
                    assertThrows(ExecutionException.class, () -> firstReply.get(TIMEOUT, TimeUnit.SECONDS)).getCause());
            assertEquals(Future.State.SUCCESS, manager.deleteEventRequestAsync(request).state());
            assertThrows(InvalidRequestStateException.class, request::enable);
            expectNoMoreCommands(connection, vm);
        }
    }

    @Test
    void pauseCanSuspendBeforeMethodEntrySetReplies() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createMethodEntryRequest();
            request.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
            var enabled = manager.setEnabledAsync(request, true);
            var set = expectSet(connection);

            // IDEA's timeout expires before Set returns a request ID.
            var deleted = assertTimeoutPreemptively(Duration.ofSeconds(TIMEOUT), () -> manager.deleteEventRequestAsync(request));
            assertFalse(manager.methodEntryRequests().contains(request));
            assertTrue(enabled.cancel(false));
            assertTrue(deleted.cancel(false));
            var repeatedDelete = manager.deleteEventRequestAsync(request);
            var suspended = vm.suspendAsync();
            connection.reply(connection.alreadyWritten(JDWP.VirtualMachine.COMMAND_SET, JDWP.VirtualMachine.Suspend.COMMAND), new byte[0]);
            suspended.get(TIMEOUT, TimeUnit.SECONDS);

            connection.reply(set, ints(REQUEST_ID));
            var clear = connection.request(JDWP.EventRequest.COMMAND_SET, JDWP.EventRequest.Clear.COMMAND);
            assertClear(clear, JDWP.EventKind.METHOD_ENTRY, REQUEST_ID);
            assertNull(manager.request(JDWP.EventKind.METHOD_ENTRY, REQUEST_ID));
            assertFalse(repeatedDelete.isDone());
            connection.reply(clear, new byte[0]);
            repeatedDelete.get(TIMEOUT, TimeUnit.SECONDS);
            assertFalse(request.isEnabled());
            expectNoMoreCommands(connection, vm);
        }
    }

    @Test
    void cancellingEnableAndDeleteStillClearsMethodEntryWithoutRetry() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createMethodEntryRequest();
            var enabled = manager.setEnabledAsync(request, true);
            var set = expectSet(connection);
            var deleted = assertTimeoutPreemptively(Duration.ofSeconds(TIMEOUT), () -> manager.deleteEventRequestAsync(request));

            assertTrue(enabled.cancel(false));
            assertTrue(deleted.cancel(false));
            connection.reply(set, ints(REQUEST_ID));
            var clear = connection.request(JDWP.EventRequest.COMMAND_SET, JDWP.EventRequest.Clear.COMMAND);
            assertClear(clear, JDWP.EventKind.METHOD_ENTRY, REQUEST_ID);
            connection.reply(clear, new byte[0]);
            expectNoMoreCommands(connection, vm);
            assertFalse(request.isEnabled());
        }
    }

    @Test
    void failedMethodEntrySetCompletesPendingDeleteWithoutClear() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createMethodEntryRequest();
            var enabled = manager.setEnabledAsync(request, true);
            var set = expectSet(connection);
            var deleted = assertTimeoutPreemptively(Duration.ofSeconds(TIMEOUT), () -> manager.deleteEventRequestAsync(request));

            connection.reply(set, JDWP.Error.INTERNAL, new byte[0]);
            assertThrows(ExecutionException.class, () -> enabled.get(TIMEOUT, TimeUnit.SECONDS));
            deleted.get(TIMEOUT, TimeUnit.SECONDS);
            expectNoMoreCommands(connection, vm);
        }
    }

    @Test
    void synchronousEnableObservesThePendingSetFailure() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createMethodEntryRequest();
            var enabled = manager.setEnabledAsync(request, true);
            var set = expectSet(connection);
            var repeated = startBlockedCall(() -> assertThrows(InternalException.class, request::enable));

            connection.reply(set, JDWP.Error.INTERNAL, new byte[0]);
            repeated.get(TIMEOUT, TimeUnit.SECONDS);
            assertThrows(ExecutionException.class, () -> enabled.get(TIMEOUT, TimeUnit.SECONDS));
            assertFalse(request.isEnabled());
            expectNoMoreCommands(connection, vm);
        }
    }

    @Test
    void deleteOnAsyncExecutorWaitsForSetAndAllowsReplacementBeforeClearReply() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var thread = vm.threadMirror(51);
            var old = manager.createStepRequest(thread, StepRequest.STEP_LINE, StepRequest.STEP_INTO);
            manager.setEnabledAsync(old, true);
            var oldSet = expectSet(connection);

            var replacing = vm.targetVM().asyncExecutor.submit(() -> {
                var deleted = manager.deleteEventRequestAsync(old);
                var next = manager.createStepRequest(thread, StepRequest.STEP_LINE, StepRequest.STEP_OVER);
                var enabled = manager.setEnabledAsync(next, true);
                assertFalse(deleted.isDone());
                return CompletableFuture.allOf(deleted, enabled, vm.resumeAsync());
            });
            // The only executor worker is inside delete before the reader receives the Set reply.
            assertTimeoutPreemptively(Duration.ofSeconds(TIMEOUT), () -> {
                while (manager.stepRequests().contains(old)) Thread.sleep(1);
            });
            connection.reply(oldSet, ints(REQUEST_ID));
            var replacement = replacing.get(TIMEOUT, TimeUnit.SECONDS);
            var clear = expectClear(connection, JDWP.EventKind.SINGLE_STEP);
            var set = expectSet(connection);
            var resume = connection.request(JDWP.VirtualMachine.COMMAND_SET, JDWP.VirtualMachine.Resume.COMMAND);
            connection.reply(clear, new byte[0]);
            connection.reply(set, ints(REQUEST_ID + 1));
            connection.reply(resume, new byte[0]);
            replacement.get(TIMEOUT, TimeUnit.SECONDS);
        }
    }

    @Test
    void precreatedStepCanBeEnabledAfterDisableWithoutWaitingForClearReply() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var thread = vm.threadMirror(51);
            var old = manager.createStepRequest(thread, StepRequest.STEP_LINE, StepRequest.STEP_INTO);
            var next = manager.createStepRequest(thread, StepRequest.STEP_LINE, StepRequest.STEP_OVER);
            var enabled = manager.setEnabledAsync(old, true);
            connection.reply(expectSet(connection), ints(REQUEST_ID));
            enabled.get(TIMEOUT, TimeUnit.SECONDS);

            var replacement = assertTimeoutPreemptively(Duration.ofSeconds(TIMEOUT), () -> {
                var disabling = manager.setEnabledAsync(old, false);
                var enabling = manager.setEnabledAsync(next, true);
                assertFalse(disabling.isDone());
                return CompletableFuture.allOf(disabling, enabling);
            });
            var clear = expectClear(connection, JDWP.EventKind.SINGLE_STEP);
            var set = expectSet(connection);
            connection.reply(clear, new byte[0]);
            connection.reply(set, ints(REQUEST_ID + 1));
            replacement.get(TIMEOUT, TimeUnit.SECONDS);
        }
    }

    @Test
    void failedStepSetCanBeDeletedFromItsCompletionHandler() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var step = manager.createStepRequest(vm.threadMirror(51), StepRequest.STEP_LINE, StepRequest.STEP_INTO);
            var worker = vm.targetVM().asyncExecutor.submit(Thread::currentThread).get(TIMEOUT, TimeUnit.SECONDS);
            var cleanup = manager.setEnabledAsync(step, true).handle((ignored, failure) -> {
                assertSame(worker, Thread.currentThread());
                assertInstanceOf(IllegalThreadStateException.class, AsyncUtils.unwrap(failure));
                return manager.deleteEventRequestAsync(step);
            }).thenCompose(deleted -> deleted);

            assertTrue(manager.stepRequests().contains(step));
            connection.reply(expectSet(connection), JDWP.Error.INVALID_THREAD, new byte[0]);
            cleanup.get(TIMEOUT, TimeUnit.SECONDS);
            assertFalse(manager.stepRequests().contains(step));
            expectNoMoreCommands(connection, vm);
        }
    }

    @Test
    void pendingDeleteSkipsClearWhenSetFails() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var step = manager.createStepRequest(vm.threadMirror(51), StepRequest.STEP_LINE, StepRequest.STEP_INTO);
            manager.setEnabledAsync(step, true);
            var set = expectSet(connection);
            var deleting = startBlockedCall(() -> manager.deleteEventRequestAsync(step));

            connection.reply(set, JDWP.Error.INVALID_THREAD, new byte[0]);
            deleting.get(TIMEOUT, TimeUnit.SECONDS).get(TIMEOUT, TimeUnit.SECONDS);
            assertFalse(manager.stepRequests().contains(step));
            expectNoMoreCommands(connection, vm);
        }
    }

    @Test
    void deleteCanRetryFailedClearWithoutReenablingTheRequest() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createMethodEntryRequest();
            var enabled = manager.setEnabledAsync(request, true);
            connection.reply(expectSet(connection), ints(REQUEST_ID));
            enabled.get(TIMEOUT, TimeUnit.SECONDS);

            var first = manager.deleteEventRequestAsync(request);
            connection.reply(expectClear(connection, JDWP.EventKind.METHOD_ENTRY), JDWP.Error.INTERNAL, new byte[0]);
            assertInstanceOf(InternalException.class,
                    assertThrows(ExecutionException.class, () -> first.get(TIMEOUT, TimeUnit.SECONDS)).getCause());
            assertNull(manager.request(JDWP.EventKind.METHOD_ENTRY, REQUEST_ID));
            assertFalse(manager.methodEntryRequests().contains(request));
            assertThrows(InvalidRequestStateException.class, request::enable);

            var syncRetry = startBlockedCall(() -> assertThrows(InternalException.class, () -> manager.deleteEventRequest(request)));
            connection.reply(expectClear(connection, JDWP.EventKind.METHOD_ENTRY), JDWP.Error.INTERNAL, new byte[0]);
            syncRetry.get(TIMEOUT, TimeUnit.SECONDS);

            var retry = manager.deleteEventRequestAsync(request);
            var clear = expectClear(connection, JDWP.EventKind.METHOD_ENTRY);
            connection.reply(clear, new byte[0]);
            retry.get(TIMEOUT, TimeUnit.SECONDS);
            assertFalse(request.isEnabled());
            assertEquals(Future.State.SUCCESS, manager.deleteEventRequestAsync(request).state());
            expectNoMoreCommands(connection, vm);
        }
    }

    @Test
    void readerCannotDeleteWhileSetNeedsItsReply() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            var vm = connection.attach();
            var manager = vm.eventRequestManagerImpl();
            var request = manager.createMethodEntryRequest();
            manager.setEnabledAsync(request, true);
            var set = expectSet(connection);
            // Set callbacks run on the JDWP reader. Deliver this reply before the pending Set.
            var checkReader = JDWP.EventRequest.Set.processAsync(vm, (byte) JDWP.EventKind.METHOD_ENTRY,
                    (byte) JDWP.SuspendPolicy.NONE, new JDWP.EventRequest.Set.Modifier[0],
                    reply -> assertThrows(IllegalStateException.class, () -> manager.deleteEventRequestAsync(request)));
            connection.reply(expectSet(connection), ints(REQUEST_ID + 1));
            checkReader.get(TIMEOUT, TimeUnit.SECONDS);
            assertTrue(manager.methodEntryRequests().contains(request));
            var deleting = startBlockedCall(() -> {
                manager.deleteEventRequest(request);
                return null;
            });
            connection.reply(set, ints(REQUEST_ID));
            var clear = connection.request(JDWP.EventRequest.COMMAND_SET, JDWP.EventRequest.Clear.COMMAND);
            assertFalse(deleting.isDone());
            connection.reply(clear, new byte[0]);
            deleting.get(TIMEOUT, TimeUnit.SECONDS);
        }
    }

    private static <T> FutureTask<T> startBlockedCall(Callable<T> action) throws InterruptedException {
        var call = new FutureTask<>(action);
        var caller = Thread.ofPlatform().daemon().start(call);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT);
        // Each action's only blocking call waits for the withheld JDWP reply.
        while (caller.getState() != Thread.State.WAITING) {
            assertFalse(call.isDone(), "JDI call returned before the reply");
            assertTrue(System.nanoTime() - deadline < 0, "JDI call did not reach the wait for the reply");
            Thread.sleep(1);
        }
        return call;
    }

    private static Packet expectSet(JDWPTestConnection connection) throws InterruptedException {
        return connection.request(JDWP.EventRequest.COMMAND_SET, JDWP.EventRequest.Set.COMMAND);
    }

    private static Packet expectClear(JDWPTestConnection connection, int eventKind) {
        return expectClear(connection, eventKind, REQUEST_ID);
    }

    private static Packet expectClear(JDWPTestConnection connection, int eventKind, int requestId) {
        var clear = connection.alreadyWritten(JDWP.EventRequest.COMMAND_SET, JDWP.EventRequest.Clear.COMMAND);
        assertClear(clear, eventKind, requestId);
        return clear;
    }

    private static void assertClear(Packet clear, int eventKind, int requestId) {
        var data = ByteBuffer.wrap(clear.data);
        assertEquals(eventKind, data.get());
        assertEquals(requestId, data.getInt());
    }

    private static void expectNoMoreCommands(JDWPTestConnection connection, VirtualMachineImpl vm) throws Exception {
        var threads = vm.allThreadsAsync();
        connection.reply(connection.request(JDWP.VirtualMachine.COMMAND_SET, JDWP.VirtualMachine.AllThreads.COMMAND), ints(0));
        threads.get(TIMEOUT, TimeUnit.SECONDS);
    }
}
