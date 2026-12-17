package com.jetbrains.jdi;

import com.sun.jdi.InternalException;
import com.sun.jdi.VMDisconnectedException;
import com.sun.jdi.event.VMStartEvent;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static com.jetbrains.jdi.JDWPTestConnection.TIMEOUT;
import static org.junit.jupiter.api.Assertions.*;

class VirtualMachineInitializationTest {
    private final AtomicReference<Throwable> uncaught = new AtomicReference<>();
    private final ThreadGroup threads = new ThreadGroup("JDI initialization test") {
        @Override
        public void uncaughtException(Thread thread, Throwable failure) {
            uncaught.compareAndSet(null, failure);
        }
    };
    private final VirtualMachineManagerImpl manager = new VirtualMachineManagerImpl() {
        @Override
        ThreadGroup mainGroupForJDI() {
            return threads;
        }
    };

    @Test
    void disconnectAfterEarlyVMStart() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            connection.onIDSizes = packet -> {
                // The reader queues VMStart before it sees EOF, with ID sizes still unknown.
                connection.vmStart(1);
                connection.close();
            };
            var failure = assertThrows(IOException.class, () -> manager.createVirtualMachine(connection));
            assertInstanceOf(VMDisconnectedException.class, failure.getCause());
            assertThreadsStopped();
        }
    }

    @Test
    void idSizesErrorClosesConnection() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            connection.onIDSizes = packet -> connection.reply(packet, JDWP.Error.INTERNAL, new byte[0]);
            var failure = assertThrows(InternalException.class, () -> manager.createVirtualMachine(connection));
            assertEquals(JDWP.Error.INTERNAL, failure.errorCode());
            assertFalse(connection.isOpen());
            assertThreadsStopped();
        }
    }

    @Test
    void earlyVMStartIsDeliveredAfterInitialization() throws Exception {
        try (var connection = new JDWPTestConnection()) {
            connection.vmStart(42);
            var vm = manager.createVirtualMachine(connection);
            var events = vm.eventQueue().remove(Duration.ofSeconds(TIMEOUT).toMillis());
            assertNotNull(events);
            var start = assertInstanceOf(VMStartEvent.class, events.iterator().next());
            assertEquals(42, start.thread().uniqueID());
        }
        assertThreadsStopped();
    }

    private void assertThreadsStopped() throws InterruptedException {
        Thread[] active = new Thread[threads.activeCount() + 1];
        int count = threads.enumerate(active);
        for (int i = 0; i < count; i++) {
            assertTrue(active[i].join(Duration.ofSeconds(TIMEOUT)), active[i].getName());
        }
        assertNull(uncaught.get());
    }
}
