package com.jetbrains.jdi;

import com.sun.jdi.connect.spi.Connection;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

final class JDWPTestConnection extends Connection implements AutoCloseable {
    static final int TIMEOUT = 5;

    private final BlockingQueue<byte[]> incoming = new LinkedBlockingQueue<>();
    private final BlockingQueue<Packet> outgoing = new LinkedBlockingQueue<>();
    Consumer<Packet> onIDSizes = packet -> reply(packet, ints(8, 8, 8, 8, 8));
    Consumer<Packet> onCommand = outgoing::add;
    private volatile boolean open = true;
    private int internalRequests;

    VirtualMachineImpl attach() throws IOException {
        return (VirtualMachineImpl) new VirtualMachineManagerImpl().createVirtualMachine(this);
    }

    @Override
    public byte[] readPacket() throws IOException {
        try {
            return incoming.take();
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    @Override
    public void writePacket(byte[] data) throws IOException {
        Packet packet = Packet.fromByteArray(data);
        if (packet.cmdSet == JDWP.VirtualMachine.COMMAND_SET && packet.cmd == JDWP.VirtualMachine.IDSizes.COMMAND) {
            onIDSizes.accept(packet);
            return;
        }
        boolean eventRequest = packet.cmdSet == JDWP.EventRequest.COMMAND_SET;
        if (eventRequest && packet.cmd == JDWP.EventRequest.Set.COMMAND && internalRequests < 2) {
            // The VM manager registers the internal class prepare and unload requests at attach.
            reply(packet, ints(++internalRequests));
            return;
        }
        onCommand.accept(packet);
    }

    Packet request(int commandSet, int command) throws InterruptedException {
        return checkCommand(outgoing.poll(TIMEOUT, TimeUnit.SECONDS), commandSet, command);
    }

    Packet alreadyWritten(int commandSet, int command) {
        return checkCommand(outgoing.poll(), commandSet, command);
    }

    private static Packet checkCommand(Packet packet, int commandSet, int command) {
        assertNotNull(packet, "Missing JDWP command " + commandSet + "/" + command);
        assertEquals(commandSet, packet.cmdSet, "JDWP command set");
        assertEquals(command, packet.cmd, "JDWP command");
        return packet;
    }

    void reply(Packet packet, byte[] data) {
        reply(packet, 0, data);
    }

    void reply(Packet packet, int errorCode, byte[] data) {
        incoming.add(ByteBuffer.allocate(11 + data.length)
                .putInt(11 + data.length)
                .putInt(packet.id)
                .put((byte) Packet.Reply)
                .putShort((short) errorCode)
                .put(data)
                .array());
    }

    void threadStart(int requestId, long threadId) {
        threadEvent(JDWP.EventKind.THREAD_START, JDWP.SuspendPolicy.NONE, requestId, threadId);
    }

    void vmStart(long threadId) {
        threadEvent(JDWP.EventKind.VM_START, JDWP.SuspendPolicy.ALL, 0, threadId);
    }

    private void threadEvent(int kind, int suspendPolicy, int requestId, long threadId) {
        Packet event = new Packet();
        event.cmdSet = JDWP.Event.COMMAND_SET;
        event.cmd = JDWP.Event.Composite.COMMAND;
        event.data = ByteBuffer.allocate(1 + 4 + 1 + 4 + 8)
                .put((byte) suspendPolicy).putInt(1)
                .put((byte) kind).putInt(requestId).putLong(threadId)
                .array();
        incoming.add(event.toByteArray());
    }

    static byte[] voidInvokeReply() {
        return ByteBuffer.allocate(2 + Long.BYTES).put((byte) JDWP.Tag.VOID).put((byte) JDWP.Tag.OBJECT).putLong(0).array();
    }

    static byte[] ints(int... values) {
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES * values.length);
        for (int value : values) {
            buffer.putInt(value);
        }
        return buffer.array();
    }

    @Override
    public void close() {
        open = false;
        incoming.add(new byte[0]);
    }

    @Override
    public boolean isOpen() {
        return open;
    }
}
