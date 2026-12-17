package com.jetbrains.jdi;

import com.sun.jdi.VirtualMachine;
import com.sun.jdi.connect.spi.ClosedConnectionException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import static com.jetbrains.jdi.JDWPTestConnection.TIMEOUT;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class SocketAttachingConnectorTest {
    private final SocketAttachingConnector connector = new SocketAttachingConnector();
    private final SocketAttachingConnector.AttachCancellation cancellation = new SocketAttachingConnector.AttachCancellation();

    @Test
    void cancelBeforeAttach() throws Exception {
        cancellation.cancel();
        assertThrows(ClosedConnectionException.class, () -> attach(1));
    }

    @Test
    void cancelDuringHandshake() throws Exception {
        withPeer((socket, attach) -> {
            byte[] hello = "JDWP-Handshake".getBytes(US_ASCII);
            assertArrayEquals(hello, socket.getInputStream().readNBytes(hello.length));
            cancelAndCheck(attach);
        });
    }

    @Test
    void cancelDuringInitialization() throws Exception {
        withPeer((socket, attach) -> {
            var packet = Packet.fromByteArray(handshake(socket).readPacket());
            assertEquals(JDWP.VirtualMachine.COMMAND_SET, packet.cmdSet);
            assertEquals(JDWP.VirtualMachine.IDSizes.COMMAND, packet.cmd);
            cancelAndCheck(attach);
        });
    }

    @Test
    void cancelAfterAttachLeavesVmConnected() throws Exception {
        withPeer((socket, attach) -> {
            var peer = handshake(socket);
            try (var target = new JDWPTestConnection()) {
                target.onCommand = packet -> fail("Unexpected command during VM initialization");
                // Reply to IDSizes and the two internal event requests.
                for (int i = 0; i < 3; i++) {
                    target.writePacket(peer.readPacket());
                    peer.writePacket(target.readPacket());
                }
                var vm = attach.get(TIMEOUT, SECONDS);
                cancellation.cancel();
                var dispose = new FutureTask<Void>(vm::dispose, null);
                Thread.startVirtualThread(dispose);
                target.onCommand = packet -> {
                    assertEquals(JDWP.VirtualMachine.COMMAND_SET, packet.cmdSet);
                    assertEquals(JDWP.VirtualMachine.Dispose.COMMAND, packet.cmd);
                    target.reply(packet, new byte[0]);
                };
                target.writePacket(peer.readPacket());
                peer.writePacket(target.readPacket());
                dispose.get(TIMEOUT, SECONDS);
            }
        });
    }

    private static SocketConnection handshake(Socket socket) throws IOException {
        new SocketTransportService().handshake(socket, TIMEOUT * 1000);
        socket.setSoTimeout(TIMEOUT * 1000);
        return new SocketConnection(socket);
    }

    private void cancelAndCheck(FutureTask<VirtualMachine> attach) throws Exception {
        cancellation.cancel();
        var failure = assertThrows(ExecutionException.class, () -> attach.get(TIMEOUT, SECONDS));
        assertInstanceOf(IOException.class, failure.getCause());
    }

    private VirtualMachine attach(int port) throws Exception {
        var arguments = connector.defaultArguments();
        arguments.get("hostname").setValue(InetAddress.getLoopbackAddress().getHostAddress());
        arguments.get("port").setValue(Integer.toString(port));
        return connector.attach(arguments, cancellation);
    }

    private void withPeer(Peer action) throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(TIMEOUT * 1000);
            var attach = new FutureTask<>(() -> attach(server.getLocalPort()));
            Thread.startVirtualThread(attach);
            try (var socket = server.accept()) {
                socket.setSoTimeout(TIMEOUT * 1000);
                action.run(socket, attach);
            }
        }
    }

    private interface Peer {
        void run(Socket socket, FutureTask<VirtualMachine> attach) throws Exception;
    }
}
