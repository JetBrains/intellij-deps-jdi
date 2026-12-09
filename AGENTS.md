# Working on jb-jdi

jb-jdi is a fork of OpenJDK's JDI client built for the IntelliJ IDEA Java debugger. It runs in the debugger process and communicates with the target JVM's agent over JDWP. Keep changes to shared OpenJDK code small so that future fixes remain easy to cherry-pick.

## How IDEA uses the fork

- **Debugger manager thread.** IDEA normally issues JDI calls from the session's debugger manager thread and can send another command while an earlier async request is in flight. Check the call path before relying on single-threaded access. For example, during expression evaluation, `invokeMethodAndFork()` issues the JDI call on the original debugger worker while another worker can process commands. The JDWP reader thread receives replies and events. Most async replies are processed on the per-VM, single-threaded `TargetVM.asyncExecutor`.
- **Overlapping round trips.** The fork adds methods such as `frameCountAsync()` to its JDI implementation classes. They return a `CompletableFuture` so IDEA can send independent JDWP requests before waiting for their results. This reduces the time spent waiting on a remote connection. For example, `DebugProcessEvents.preloadEventInfo()` requests the frame count, thread name, thread status, and top frame together, then waits once with a timeout.
- **Returning to the manager thread.** IDEA's `DebuggerUtilsAsync` selects the fork method when async JDI is enabled and the implementation supports it, with a synchronous JDI fallback. Its `reschedule()` helper delivers the result on the debugger manager thread, preserving the command's priority and suspend context when present. A continuation attached directly to a jb-jdi future can run on the thread that completes it, or inline if the future is already complete.
- **Data from a suspended thread.** A reply can arrive after IDEA has resumed the target thread. Keep suspension-specific data tied to the suspension in which it was requested. For example, `ThreadReferenceImpl.frameCountAsync()` captures the current cache before sending the request so a late reply cannot overwrite the frame count for the next stop.

## Scope of an upstream port

- Record the fork and upstream revisions being compared, along with the JDK issue ID and upstream commit hash for each fix. Compare the patch with the current fork. The fork may already implement part of the fix or provide equivalent behavior through different code.
- Check the affected JDI implementation, resources, JDWP specification, generator, and tests. If a commit changes both the client and the target VM's agent, determine whether the client fix relies on the new agent behavior. Explain any omissions.
- Before broadening a fix, trace the triggering sequence from an IDEA call site to the failure a user would observe. State whether you reproduced it in IDEA, reproduced the packet sequence with a controlled JDWP connection, or inferred it from the source. Choose the smallest change that covers the confirmed workflow.
- Preserve the structure of the upstream patch while accounting for the package rename from `com.sun.tools.jdi` to `com.jetbrains.jdi` and the fork's existing extensions. Keep adaptations for IDEA and the async API local. Leave unrelated refactoring and formatting out of the port.

## Target JVM compatibility

- Treat the JDK used to build jb-jdi and the minimum supported target JVM version as independent. For a new command or feature, check how the target VM reports support. Use the corresponding capability flag or a verified protocol version, and preserve a working fallback for older VMs.
- When updating `jdwp.spec`, check which replies older agents can still send and which exceptions JDI callers will see. For example, JDK-8283224 marks `THREAD_NOT_ALIVE` as `Not used` in OpenJDK's JDWP specification. Older agents can still return that error. When porting this fix, preserve the mapping to `IncompatibleThreadStateException` in `forceEarlyReturn()`.

## Porting fixes to async methods

- When a fix changes a synchronous method, check its async counterpart in the fork. Compare validation, results, error mapping, and state updates. Inspect the IntelliJ IDEA call sites, especially those that send the next command without waiting for the returned future.
- For dependent commands, distinguish sending the packet, processing the reply, and completing the caller's future. Check both the ordinary path and the delayed-reply path. If an async method can block before returning its future, identify what the caller is waiting for and which IDEA command that delays. For example, replacing a step request requires the ID from a pending `Set` reply before sending `Clear`. Once `Clear` has been sent, the debugger can send the next `Set` and `Resume` without waiting for the `Clear` reply.
- Register the reply handler before sending so it is already in place when the reply arrives. Pass `onReply` when the next event depends on a state update. This makes both decoding and the callback run on the JDWP reader thread, so both must be short and nonblocking. `EventRequest.Set` uses it to publish the request ID and enable the request. `EventRequest.Clear` uses it to mark the request disabled. Async commands without a callback decode replies on `TargetVM.asyncExecutor`.
- Keep reply processing that must run after caller cancellation in an internal future. Return a separate dependent future, as `EventRequestManagerImpl.resultForCaller()` does. Cancelling the internal future before its handler starts can skip `onReply`.
- When dispatching completion of a public reply future, use `vm.targetVM().asyncExecutor` so caller callbacks run off the reader thread. Before waiting on an internal future, identify the thread that completes it. A task that blocks the VM's single async worker waiting for another task queued to that worker will deadlock.
- Keep command-specific behavior at the call site. For example, the generator exposes the same optional `onReply` hook for all async commands, and callers supply it where needed. When changing behavior shared by generated commands, also check hand-written paths such as `Resume` and `InvokeMethod`.

## Verifying a port

- Make protocol changes in `jdwpgen/jdwp.spec` and generator changes in `jdwpgen/src`. Run `./gradlew generateJDWP` and inspect the diff for the generated `src/main/java/com/jetbrains/jdi/JDWP.java`.
- Run `./gradlew test jar` and the applicable upstream jtreg tests. Verify that a regression test reproduces the original failure before the fix and passes with the fix. For an ordering race, use `JDWPTestConnection` to delay a specific reply and assert the packet order.
- For changes to the protocol or command ordering, run the debugger against real older target JVMs and verify that it loaded the JDI implementation from the freshly built fork JAR. Exercise the affected IDEA workflow. For example, test Pause and step replacement on older HotSpot and OpenJ9 targets for `Set/Clear` changes. Report the versions and scenarios tested, along with any gaps in coverage.
