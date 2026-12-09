package com.jetbrains.jdi;

import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.InternalException;
import com.sun.jdi.Location;
import com.sun.jdi.ObjectCollectedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static com.jetbrains.jdi.JDWPTestConnection.TIMEOUT;
import static com.jetbrains.jdi.JDWPTestConnection.ints;
import static org.junit.jupiter.api.Assertions.*;

class LineLocationsTest {
    private enum Table { LINE_42, EMPTY, INTERNAL, INVALID_OBJECT }

    private final JDWPTestConnection connection = new JDWPTestConnection();

    @AfterEach
    void disconnect() {
        connection.close();
    }

    @Test
    void jdwpErrorIsNotHiddenBySuccessfulMethod() throws Exception {
        var type = typeWithTables(Table.LINE_42, Table.INTERNAL);
        assertAll(
                () -> assertInternalError(type.locationsOfLineAsync(42)),
                () -> assertInternalError(type.allLineLocationsAsync()));
    }

    @Test
    void invalidObjectIsNotTreatedAsAbsentLineInformation() throws Exception {
        var type = typeWithTables(Table.EMPTY, Table.INVALID_OBJECT);
        assertAll(
                () -> assertInstanceOf(ObjectCollectedException.class, failureCause(type.locationsOfLineAsync(42))),
                () -> assertInstanceOf(ObjectCollectedException.class, failureCause(type.allLineLocationsAsync())));
    }

    @Test
    void missingTableDoesNotHideLocationsFromAnotherMethod() throws Exception {
        var type = typeWithTables(Table.EMPTY, Table.LINE_42);
        assertEquals(List.of(42), lineNumbers(type.locationsOfLineAsync(42)));
        assertEquals(List.of(42), lineNumbers(type.allLineLocationsAsync()));
        assertEquals(List.of(), lineNumbers(type.locationsOfLineAsync(43)));
        assertAbsent(type.allLineLocationsAsync("Java", "Other.java"));
    }

    @Test
    void allTablesMissing() throws Exception {
        var type = typeWithTables(Table.EMPTY, Table.EMPTY);
        assertAbsent(type.locationsOfLineAsync(42));
        assertAbsent(type.allLineLocationsAsync());
    }

    @Test
    void noMethods() throws Exception {
        var type = typeWithTables();
        assertEquals(List.of(), lineNumbers(type.locationsOfLineAsync(42)));
        assertEquals(List.of(), lineNumbers(type.allLineLocationsAsync()));
    }

    private static void assertInternalError(CompletableFuture<List<Location>> result) {
        assertEquals(JDWP.Error.INTERNAL, assertInstanceOf(InternalException.class, failureCause(result)).errorCode());
    }

    private static void assertAbsent(CompletableFuture<List<Location>> result) {
        assertInstanceOf(AbsentInformationException.class, failureCause(result));
    }

    private static Throwable failureCause(CompletableFuture<List<Location>> result) {
        return assertThrows(ExecutionException.class, () -> result.get(TIMEOUT, TimeUnit.SECONDS)).getCause();
    }

    private static List<Integer> lineNumbers(CompletableFuture<List<Location>> result) throws Exception {
        return result.get(TIMEOUT, TimeUnit.SECONDS).stream().map(Location::lineNumber).toList();
    }

    private ReferenceTypeImpl typeWithTables(Table... tables) throws IOException {
        var vm = connection.attach();
        connection.onCommand = request -> {
            if (request.cmdSet == JDWP.VirtualMachine.COMMAND_SET) {
                if (request.cmd == JDWP.VirtualMachine.Version.COMMAND) {
                    connection.reply(request, ints(0, 17, 0, 0, 0)); // JDWP 17.0 with empty version strings
                } else {
                    assertEquals(JDWP.VirtualMachine.CapabilitiesNew.COMMAND, request.cmd);
                    connection.reply(request, new byte[32]);
                }
            } else if (request.cmdSet == JDWP.ReferenceType.COMMAND_SET) {
                if (request.cmd == JDWP.ReferenceType.SourceFile.COMMAND) {
                    connection.reply(request, string("Example.java"));
                } else {
                    assertEquals(JDWP.ReferenceType.MethodsWithGeneric.COMMAND, request.cmd);
                    connection.reply(request, methods(tables.length));
                }
            } else {
                assertEquals(JDWP.Method.COMMAND_SET, request.cmdSet);
                assertEquals(JDWP.Method.LineTable.COMMAND, request.cmd);
                int methodId = Math.toIntExact(ByteBuffer.wrap(request.data).getLong(Long.BYTES));
                switch (tables[methodId - 1]) {
                    case INTERNAL -> connection.reply(request, JDWP.Error.INTERNAL, new byte[0]);
                    case INVALID_OBJECT -> connection.reply(request, JDWP.Error.INVALID_OBJECT, new byte[0]);
                    case EMPTY -> connection.reply(request, ByteBuffer.allocate(20).putLong(0).putLong(4).putInt(0).array());
                    case LINE_42 -> connection.reply(request, ByteBuffer.allocate(32).putLong(0).putLong(4).putInt(1)
                            .putLong(0).putInt(42).array());
                }
            }
        };
        return vm.classType(1);
    }

    private static byte[] methods(int count) {
        var reply = new ByteArrayOutputStream();
        reply.writeBytes(ints(count));
        for (int id = 1; id <= count; id++) {
            reply.writeBytes(ByteBuffer.allocate(Long.BYTES).putLong(id).array());
            reply.writeBytes(string("m" + id));
            reply.writeBytes(string("()V"));
            reply.writeBytes(string(""));
            reply.writeBytes(ints(VMModifiers.PUBLIC));
        }
        return reply.toByteArray();
    }

    private static byte[] string(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(Integer.BYTES + bytes.length).putInt(bytes.length).put(bytes).array();
    }
}
