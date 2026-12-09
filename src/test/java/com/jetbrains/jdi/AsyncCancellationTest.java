package com.jetbrains.jdi;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.jetbrains.jdi.JDWPTestConnection.TIMEOUT;
import static com.jetbrains.jdi.JDWPTestConnection.ints;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncCancellationTest {
    private final JDWPTestConnection connection = new JDWPTestConnection();
    private VirtualMachineImpl vm;

    @BeforeEach
    void attach() throws Exception {
        vm = connection.attach();
    }

    @AfterEach
    void disconnect() {
        connection.close();
    }

    @Test
    void cancellingSuspendStillMarksVmSuspended() throws Exception {
        var suspended = vm.suspendAsync();
        var request = connection.alreadyWritten(JDWP.VirtualMachine.COMMAND_SET, JDWP.VirtualMachine.Suspend.COMMAND);
        assertSuspendReplyAppliedAfterCancellation(suspended, request, new byte[0]);
    }

    @Test
    void cancellingStaticInvokeStillMarksVmSuspended() throws Exception {
        vm.notifySuspend();
        var type = vm.classType(1);
        var method = MethodImpl.createMethodImpl(vm, type, 2, "run", "()V", null, VMModifiers.STATIC);
        var invoked = type.invokeMethodAsync(vm.threadMirror(3), method, List.of(), 0);
        var request = connection.alreadyWritten(JDWP.ClassType.COMMAND_SET, JDWP.ClassType.InvokeMethod.COMMAND);
        assertSuspendReplyAppliedAfterCancellation(invoked, request, voidInvokeReply());
    }

    @Test
    void cancellingInstanceInvokeStillMarksVmSuspended() throws Exception {
        vm.notifySuspend();
        var type = vm.classType(1);
        var object = vm.objectMirror(4);
        object.setType(type);
        var method = MethodImpl.createMethodImpl(vm, type, 2, "run", "()V", null, 0);
        var invoked = object.invokeMethodAsync(vm.threadMirror(3), method, List.of(), 0);
        var request = connection.alreadyWritten(JDWP.ObjectReference.COMMAND_SET, JDWP.ObjectReference.InvokeMethod.COMMAND);
        assertSuspendReplyAppliedAfterCancellation(invoked, request, voidInvokeReply());
    }

    private static byte[] voidInvokeReply() {
        return ByteBuffer.allocate(2 + Long.BYTES).put((byte) JDWP.Tag.VOID).put((byte) JDWP.Tag.OBJECT).putLong(0).array();
    }

    private void assertSuspendReplyAppliedAfterCancellation(CompletableFuture<?> operation, Packet request, byte[] reply) throws Exception {
        assertTrue(operation.cancel(false));
        connection.reply(request, reply);
        roundTrip(); // The async executor has processed the preceding reply.
        synchronized (vm.state()) {
            assertTrue(vm.state().isSuspended());
        }
    }

    @Test
    void cancellingLatencyMeasurementLeavesOtherCallerWaitingForTheReply() throws Exception {
        var first = vm.measureLatency();
        var second = vm.measureLatency();
        assertTrue(first.cancel(false));
        assertFalse(second.isDone());
        roundTrip();
        second.get(TIMEOUT, TimeUnit.SECONDS);
    }

    private void roundTrip() throws Exception {
        var threads = JDWP.VirtualMachine.AllThreads.processAsync(vm);
        connection.reply(connection.alreadyWritten(JDWP.VirtualMachine.COMMAND_SET, JDWP.VirtualMachine.AllThreads.COMMAND), ints(0));
        threads.get(TIMEOUT, TimeUnit.SECONDS);
    }
}
