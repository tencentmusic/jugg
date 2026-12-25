package com.sickworm.intellij.jugg.viewhierarchy.probe;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class BreakpointProbeManagerTest {

    private static final String VALID_DEX_BASE64 =
        Base64.getEncoder().encodeToString("dex\n035\0".getBytes(StandardCharsets.UTF_8));

    private static final class FakeNativeBackend implements JvmtiProbeBridge.IProbeNativeBackend {
        boolean ready = true;
        String[] nextMethodResult = new String[] {
            "ACTIVE",
            "com.example.PayVm#submit(ILjava/lang/String;)V (PayVm.kt:42)",
        };
        String[] nextLineResult = new String[] { "PENDING" };
        String nextRemoveResult = "OK";
        String nextRemoveAllResult = "OK";
        final List<String> removedIds = new ArrayList<>();
        int removeAllCalls = 0;

        String lastMethodProbeId;
        String lastClassSig;
        String lastMethodName;
        String lastMethodDesc;
        String[] lastVarFilter;
        int lastMaxHits;

        String lastLineProbeId;
        String lastSourceFile;
        String lastPackagePrefix;
        int lastLineNumber;

        @Override
        public boolean isNativeReady() {
            return ready;
        }

        @Override
        public String[] installMethodProbe(
            String probeId,
            String classSignature,
            String methodName,
            String methodDesc,
            String[] varFilter,
            int maxHits
        ) {
            this.lastMethodProbeId = probeId;
            this.lastClassSig = classSignature;
            this.lastMethodName = methodName;
            this.lastMethodDesc = methodDesc;
            this.lastVarFilter = varFilter;
            this.lastMaxHits = maxHits;
            return nextMethodResult;
        }

        @Override
        public String[] installLineProbe(
            String probeId,
            String sourceFile,
            String packagePrefix,
            int lineNumber,
            String[] varFilter,
            int maxHits
        ) {
            this.lastLineProbeId = probeId;
            this.lastSourceFile = sourceFile;
            this.lastPackagePrefix = packagePrefix;
            this.lastLineNumber = lineNumber;
            this.lastVarFilter = varFilter;
            this.lastMaxHits = maxHits;
            return nextLineResult;
        }

        @Override
        public String removeProbe(String probeId) {
            removedIds.add(probeId);
            return nextRemoveResult;
        }

        @Override
        public String removeAllProbes() {
            removeAllCalls++;
            return nextRemoveAllResult;
        }
    }

    @SuppressWarnings("unused")
    private static final class SampleReceiver {
        private int balance = 100;
    }

    @Test
    public void snapshotProbe_capturesSelfLocalsMissingVarsDroppedCountAndPollsIdempotently() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        Context ctx = Mockito.mock(Context.class);
        Mockito.when(ctx.getPackageName()).thenReturn("com.example.app");
        BreakpointProbeManager manager = new BreakpointProbeManager(ctx, null, backend, null);

        BreakpointProbeManager.ActionOutcome statusOut = manager.getStatus();
        Assert.assertTrue(statusOut.ok);
        Assert.assertEquals("com.example.app", statusOut.data.getString("packageName"));

        JSONObject installParams = new JSONObject()
            .put("at", "com.example.PayVm#submit")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/PayVm;")
            .put("methodName", "submit")
            .put("mode", "snapshot")
            .put("vars", new JSONArray().put("amount").put("missingVar"))
            .put("maxHits", 2)
            .put("maxDepth", 2);

        BreakpointProbeManager.ActionOutcome installed = manager.installProbe(installParams);
        Assert.assertTrue(installed.ok);
        String probeId = installed.data.getString("probeId");
        Assert.assertTrue("Expected process-scoped probeId, got: " + probeId,
            probeId.matches("^p_\\d+_[0-9a-fA-F]{6}_\\d+$"));
        Assert.assertEquals("active", installed.data.getString("status"));
        Assert.assertEquals(1, installed.data.getJSONArray("resolvedLocations").length());
        Assert.assertEquals("Lcom/example/PayVm;", backend.lastClassSig);
        Assert.assertEquals("submit", backend.lastMethodName);
        Assert.assertArrayEquals(new String[] { "amount", "missingVar" }, backend.lastVarFilter);
        Assert.assertEquals(2, backend.lastMaxHits);

        SampleReceiver receiver = new SampleReceiver();
        manager.onBreakpointHit(
            probeId,
            "com.example.PayVm",
            "submit",
            "(ILjava/lang/String;)V",
            "PayVm.kt",
            42,
            receiver,
            new String[] { "amount" },
            new Object[] { 500 },
            3
        );
        manager.onBreakpointHit(
            probeId,
            "com.example.PayVm",
            "submit",
            "(ILjava/lang/String;)V",
            "PayVm.kt",
            42,
            receiver,
            new String[] { "amount" },
            new Object[] { 900 },
            0
        );
        manager.onBreakpointHit(
            probeId,
            "com.example.PayVm",
            "submit",
            "(ILjava/lang/String;)V",
            "PayVm.kt",
            42,
            receiver,
            new String[] { "amount" },
            new Object[] { 1200 },
            0
        );

        BreakpointProbeManager.ActionOutcome poll1 = manager.pollProbe(probeId);
        Assert.assertTrue(poll1.ok);
        Assert.assertEquals("completed", poll1.data.getString("status"));
        Assert.assertEquals(2, poll1.data.getInt("hitCount"));
        JSONArray hits = poll1.data.getJSONArray("hits");
        Assert.assertEquals(2, hits.length());
        JSONObject firstHit = hits.getJSONObject(0);
        Assert.assertEquals(1, firstHit.getInt("hitIndex"));
        Assert.assertEquals("(ILjava/lang/String;)V", firstHit.getString("signature"));
        Assert.assertEquals("PayVm.kt", firstHit.getString("file"));
        Assert.assertEquals(42, firstHit.getInt("line"));
        Assert.assertEquals(100, firstHit.getJSONObject("self").getInt("balance"));
        Assert.assertEquals(500, firstHit.getJSONObject("locals").getInt("amount"));
        Assert.assertEquals(
            BreakpointProbeManager.NOT_FOUND_PLACEHOLDER,
            firstHit.getJSONObject("locals").getString("missingVar")
        );
        Assert.assertTrue(firstHit.getBoolean("truncated"));
        Assert.assertEquals(3, firstHit.getJSONObject("locals").getInt("_droppedLocals"));

        BreakpointProbeManager.ActionOutcome poll2 = manager.pollProbe(probeId);
        Assert.assertTrue(poll2.ok);
        Assert.assertEquals(2, poll2.data.getJSONArray("hits").length());

        BreakpointProbeManager.ActionOutcome cleared = manager.clearProbe(probeId);
        Assert.assertTrue(cleared.ok);
        Assert.assertEquals(1, cleared.data.getInt("cleared"));
        Assert.assertEquals(0, cleared.data.getInt("remainingProbes"));
        Assert.assertTrue(backend.removedIds.contains(probeId));
        Assert.assertFalse(manager.pollProbe(probeId).ok);
    }

    @Test
    public void clearProbe_reportsNativeClearFailureInsteadOfFakeSuccess() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        backend.nextRemoveResult = "ERROR\tJVMTI ClearBreakpoint failed with error 99";
        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, null);

        JSONObject installParams = new JSONObject()
            .put("at", "com.example.PayVm#submit")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/PayVm;")
            .put("methodName", "submit");
        String probeId = manager.installProbe(installParams).data.getString("probeId");

        BreakpointProbeManager.ActionOutcome cleared = manager.clearProbe(probeId);
        Assert.assertFalse(cleared.ok);
        Assert.assertTrue(cleared.errorMessage.contains("ClearBreakpoint failed"));
    }

    @Test
    public void snapshotProbe_deepCopiesMutableJsonAndAtomicNumbersAtHitTime() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, null);

        JSONObject installParams = new JSONObject()
            .put("at", "com.example.PayVm#submit")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/PayVm;")
            .put("methodName", "submit")
            .put("mode", "snapshot")
            .put("maxHits", 5)
            .put("maxDepth", 3);

        String probeId = manager.installProbe(installParams).data.getString("probeId");
        JSONObject mutableObj = new JSONObject().put("status", "before");
        JSONArray mutableArr = new JSONArray().put("v1");
        AtomicInteger mutableCount = new AtomicInteger(10);

        manager.onBreakpointHit(
            probeId,
            "com.example.PayVm",
            "submit",
            "()V",
            "PayVm.kt",
            10,
            null,
            new String[] { "obj", "arr", "count" },
            new Object[] { mutableObj, mutableArr, mutableCount },
            0
        );

        mutableObj.put("status", "after");
        mutableArr.put("v2");
        mutableCount.set(999);

        JSONObject polled = manager.pollProbe(probeId).data;
        JSONObject locals = polled.getJSONArray("hits").getJSONObject(0).getJSONObject("locals");
        Assert.assertEquals("before", locals.getJSONObject("obj").getString("status"));
        Assert.assertEquals(1, locals.getJSONArray("arr").length());
        Assert.assertEquals("v1", locals.getJSONArray("arr").getString(0));
        Assert.assertEquals(10, locals.getInt("count"));
    }

    @Test
    public void codeProbe_preloadsOnceCapturesThrowablesWithTruncationMetaAndIncrementallyActivates() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        int[] loadCount = new int[] { 0 };
        BreakpointProbeManager.IProbeEntryLoader loader = (ctx, dexBytes, className) -> {
            loadCount[0]++;
            return probeCtx -> {
                if ("boom".equals(probeCtx.local("action"))) {
                    throw new IllegalStateException("snippet failure");
                }
                probeCtx.setField(probeCtx.getSelf(), "balance", 777);
                return probeCtx.getHitLocation() + "|" + probeCtx.local("action");
            };
        };

        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, loader);

        JSONObject installParams = new JSONObject()
            .put("at", "com/example/PayVm.kt:42")
            .put("targetType", "line")
            .put("sourceFile", "PayVm.kt")
            .put("packagePrefix", "Lcom/example/")
            .put("lineNumber", 42)
            .put("mode", "code")
            .put("dexBase64", VALID_DEX_BASE64)
            .put("className", "com.sickworm.intellij.jugg.probe.generated.JuggProbe_1")
            .put("allowWrite", true)
            .put("maxHits", 5);

        BreakpointProbeManager.ActionOutcome installed = manager.installProbe(installParams);
        Assert.assertTrue(installed.ok);
        Assert.assertEquals(1, loadCount[0]);
        String probeId = installed.data.getString("probeId");
        Assert.assertEquals("pending", installed.data.getString("status"));

        manager.onProbeActivated(probeId, new String[] {
            "com.example.PayVm#run()V (PayVm.kt:42)",
        });
        manager.onProbeActivated(probeId, new String[] {
            "com.example.PayVm$run$1#invoke()V (PayVm.kt:42)",
        });

        BreakpointProbeManager.ActionOutcome listActive = manager.listProbes();
        Assert.assertTrue(listActive.ok);
        JSONObject listedProbe = listActive.data.getJSONArray("probes").getJSONObject(0);
        Assert.assertEquals("active", listedProbe.getString("status"));
        Assert.assertEquals(2, listedProbe.getJSONArray("resolvedLocations").length());

        SampleReceiver receiver = new SampleReceiver();
        manager.onBreakpointHit(
            probeId,
            "com.example.PayVm",
            "run",
            "()V",
            "PayVm.kt",
            42,
            receiver,
            new String[] { "action" },
            new Object[] { "ok" },
            2
        );
        // Mode 3 exception path with droppedLocalCount > 0 must still record truncation metadata.
        manager.onBreakpointHit(
            probeId,
            "com.example.PayVm",
            "run",
            "()V",
            "PayVm.kt",
            42,
            receiver,
            new String[] { "action" },
            new Object[] { "boom" },
            4
        );

        Assert.assertEquals(1, loadCount[0]);
        Assert.assertTrue(manager.isProcessMutated());

        BreakpointProbeManager.ActionOutcome polled = manager.pollProbe(probeId);
        Assert.assertTrue(polled.ok);
        Assert.assertTrue(polled.data.getBoolean("processMutated"));
        JSONArray hits = polled.data.getJSONArray("hits");
        Assert.assertEquals(2, hits.length());
        Assert.assertEquals(
            "com.example.PayVm#run()V (PayVm.kt:42)|ok",
            hits.getJSONObject(0).getString("result")
        );
        Assert.assertTrue(hits.getJSONObject(0).getBoolean("localsTruncated"));
        Assert.assertEquals(2, hits.getJSONObject(0).getInt("droppedLocals"));

        JSONObject exceptionHit = hits.getJSONObject(1);
        Assert.assertTrue(exceptionHit.getString("error").contains("snippet failure"));
        Assert.assertEquals("java.lang.IllegalStateException", exceptionHit.getString("errorType"));
        Assert.assertTrue(exceptionHit.has("stackTrace"));
        Assert.assertTrue(exceptionHit.getBoolean("truncated"));
        Assert.assertTrue(exceptionHit.getBoolean("localsTruncated"));
        Assert.assertEquals(4, exceptionHit.getInt("droppedLocals"));

        BreakpointProbeManager.ActionOutcome clearAll = manager.clearProbe("all");
        Assert.assertTrue(clearAll.ok);
        Assert.assertEquals(1, clearAll.data.getInt("cleared"));
        Assert.assertEquals(1, backend.removeAllCalls);
    }

    @Test
    public void deferredProbeFailure_transitionsPendingOrActiveProbeToTerminalFailed() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        backend.nextMethodResult = new String[] { "PENDING" };
        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, null);

        JSONObject params = new JSONObject()
            .put("at", "com.example.LazyClass#missingMethod")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/LazyClass;")
            .put("methodName", "missingMethod");
        String probeId = manager.installProbe(params).data.getString("probeId");
        Assert.assertEquals("pending", manager.pollProbe(probeId).data.getString("status"));

        manager.onProbeActivated(probeId, new String[] { "com.example.LazyClass#run()V" });
        Assert.assertEquals("active", manager.pollProbe(probeId).data.getString("status"));

        manager.onProbeFailed(probeId, "JVMTI SetBreakpoint failed on late-loaded lambda");

        JSONObject polled = manager.pollProbe(probeId).data;
        Assert.assertEquals("failed", polled.getString("status"));
        Assert.assertTrue(polled.getString("error").contains("SetBreakpoint failed"));
    }

    @Test
    public void memoryBudget_enforcesExactPerHitAndTotalCeilings() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, null);

        JSONObject install1 = new JSONObject()
            .put("at", "com.example.Big#hit")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/Big;")
            .put("methodName", "hit")
            .put("maxHits", 200)
            .put("maxDepth", 2);
        String probeId1 = manager.installProbe(install1).data.getString("probeId");

        StringBuilder chunk = new StringBuilder();
        for (int i = 0; i < 900; i++) {
            chunk.append('A');
        }
        String bigVal = chunk.toString();
        String[] hugeNames = new String[90];
        Object[] hugeVals = new Object[90];
        for (int i = 0; i < 90; i++) {
            hugeNames[i] = "v" + i;
            hugeVals[i] = bigVal;
        }
        manager.onBreakpointHit(probeId1, "com.example.Big", "hit", "()V", "Big.kt", 1, null, hugeNames, hugeVals, 0);

        JSONObject oversizedHit = manager.pollProbe(probeId1).data.getJSONArray("hits").getJSONObject(0);
        Assert.assertEquals(1, oversizedHit.getInt("hitIndex"));
        Assert.assertTrue(oversizedHit.getBoolean("truncated"));
        Assert.assertEquals("perHitByteBudgetExceeded", oversizedHit.getString("truncationReason"));
        Assert.assertTrue(oversizedHit.getInt("originalHitBytes") > BreakpointProbeManager.MAX_HIT_BYTES);
        int actualCompactBytes = oversizedHit.toString().getBytes(StandardCharsets.UTF_8).length;
        Assert.assertTrue(
            "Compact fallback hit must be <= MAX_HIT_BYTES, got: " + actualCompactBytes,
            actualCompactBytes <= BreakpointProbeManager.MAX_HIT_BYTES
        );

        // Emit ~50 KiB hits until 2 MiB total ceiling trips.
        String[] medNames = new String[55];
        Object[] medVals = new Object[55];
        for (int i = 0; i < 55; i++) {
            medNames[i] = "m" + i;
            medVals[i] = bigVal;
        }
        for (int i = 0; i < 60; i++) {
            manager.onBreakpointHit(probeId1, "com.example.Big", "hit", "()V", "Big.kt", 1, null, medNames, medVals, 0);
        }

        JSONObject polled = manager.pollProbe(probeId1).data;
        Assert.assertEquals("completed", polled.getString("status"));
        Assert.assertTrue(polled.getBoolean("memoryBudgetExceeded"));
        Assert.assertTrue(backend.removedIds.contains(probeId1));
        Assert.assertTrue(
            "Total retained bytes must never exceed 2 MiB, got: " + manager.getTotalBufferedBytes(),
            manager.getTotalBufferedBytes() <= BreakpointProbeManager.MAX_TOTAL_BUFFER_BYTES
        );
    }

    @Test
    public void concurrentPollAndReentrantHit_neverDeadlocksAndSuppressesInternalReentrancy() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, null);
        JvmtiProbeBridge.setListener(manager);
        try {
            JSONObject params = new JSONObject()
                .put("at", "java.util.ArrayList#<init>")
                .put("targetType", "method")
                .put("classSignature", "Ljava/util/ArrayList;")
                .put("methodName", "<init>")
                .put("maxHits", 200);
            String probeId = manager.installProbe(params).data.getString("probeId");

            // 1. Thread-local re-entrancy suppression ignores hits while inside internal operation.
            JvmtiProbeBridge.enterInternalOperation();
            try {
                JvmtiProbeBridge.onBreakpointHit(
                    probeId, "java.util.ArrayList", "<init>", "()V", "ArrayList.java", 1,
                    null, new String[0], new Object[0], 0
                );
            } finally {
                JvmtiProbeBridge.exitInternalOperation();
            }
            Assert.assertEquals(0, manager.pollProbe(probeId).data.getInt("hitCount"));

            // 2. Concurrent poll/list/re-entrant hit across threads must never deadlock.
            CountDownLatch start = new CountDownLatch(1);
            AtomicBoolean failed = new AtomicBoolean(false);
            Thread pollThread = new Thread(() -> {
                try {
                    start.await(2, TimeUnit.SECONDS);
                    for (int i = 0; i < 200; i++) {
                        manager.pollProbe(probeId);
                        manager.listProbes();
                        // Simulate re-entrant hit firing on the same thread.
                        JvmtiProbeBridge.onBreakpointHit(
                            probeId, "java.util.ArrayList", "<init>", "()V", "ArrayList.java", 1,
                            null, new String[] { "i" }, new Object[] { i }, 0
                        );
                    }
                } catch (Throwable t) {
                    failed.set(true);
                }
            });
            Thread hitThread = new Thread(() -> {
                try {
                    start.await(2, TimeUnit.SECONDS);
                    for (int i = 0; i < 200; i++) {
                        manager.onBreakpointHit(
                            probeId, "java.util.ArrayList", "<init>", "()V", "ArrayList.java", 1,
                            null, new String[] { "i" }, new Object[] { i }, 0
                        );
                    }
                } catch (Throwable t) {
                    failed.set(true);
                }
            });

            pollThread.start();
            hitThread.start();
            start.countDown();
            pollThread.join(5000);
            hitThread.join(5000);

            Class<?> mgmtFactory = Class.forName("java.lang.management.ManagementFactory");
            Class<?> threadMxBeanIface = Class.forName("java.lang.management.ThreadMXBean");
            Object threadMxBean = mgmtFactory.getMethod("getThreadMXBean").invoke(null);
            long[] deadlocked = (long[]) threadMxBeanIface.getMethod("findMonitorDeadlockedThreads").invoke(threadMxBean);
            Assert.assertNull("Monitor deadlock detected", deadlocked);
            Assert.assertFalse(pollThread.isAlive());
            Assert.assertFalse(hitThread.isAlive());
            Assert.assertFalse(failed.get());
        } finally {
            JvmtiProbeBridge.setListener(null);
        }
    }

    @Test
    public void installProbe_rejectsWhenNativeNotReadyOrNativeReturnsError() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        backend.ready = false;
        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, null);

        JSONObject params = new JSONObject()
            .put("at", "com.example.Foo#bar")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/Foo;")
            .put("methodName", "bar");
        BreakpointProbeManager.ActionOutcome notReady = manager.installProbe(params);
        Assert.assertFalse(notReady.ok);
        Assert.assertTrue(notReady.errorMessage.contains("not attached"));

        backend.ready = true;
        backend.nextMethodResult = new String[] { "ERROR", "Method 'bar' not found in loaded class com.example.Foo" };
        BreakpointProbeManager.ActionOutcome nativeErr = manager.installProbe(params);
        Assert.assertFalse(nativeErr.ok);
        Assert.assertTrue(nativeErr.errorMessage.contains("not found"));
        Assert.assertEquals(0, manager.listProbes().data.getJSONArray("probes").length());
    }

    @Test
    public void mode3OversizedExceptionHit_compactFallbackPreservesLocalsTruncated() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        StringBuilder hugeMsg = new StringBuilder();
        for (int i = 0; i < 70_000; i++) {
            hugeMsg.append('E');
        }
        String oversizedError = hugeMsg.toString();
        BreakpointProbeManager.IProbeEntryLoader loader = (ctx, dex, cls) -> probeCtx -> {
            throw new IllegalStateException(oversizedError);
        };
        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, loader);

        byte[] fakeDex = new byte[] { 'd', 'e', 'x', '\n', '0', '3', '5', 0 };
        JSONObject params = new JSONObject()
            .put("at", "com.example.Pay#run")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/Pay;")
            .put("methodName", "run")
            .put("mode", "code")
            .put("dexBase64", java.util.Base64.getEncoder().encodeToString(fakeDex))
            .put("className", "com.sickworm.intellij.jugg.probe.generated.JuggProbe_err");
        String probeId = manager.installProbe(params).data.getString("probeId");

        manager.onBreakpointHit(
            probeId, "com.example.Pay", "run", "()V", "Pay.kt", 12,
            null, new String[0], new Object[0], 7
        );

        JSONObject hit = manager.pollProbe(probeId).data.getJSONArray("hits").getJSONObject(0);
        Assert.assertTrue(hit.getBoolean("truncated"));
        Assert.assertEquals("perHitByteBudgetExceeded", hit.getString("truncationReason"));
        Assert.assertTrue(hit.getBoolean("localsTruncated"));
        Assert.assertEquals(7, hit.getInt("droppedLocals"));
        Assert.assertTrue(hit.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= BreakpointProbeManager.MAX_HIT_BYTES);
    }

    @Test
    public void mode3ReturningCtxLocals_serializesEntriesInsteadOfUnmodifiableIdentity() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        BreakpointProbeManager.IProbeEntryLoader loader = (ctx, dex, cls) -> probeCtx -> probeCtx.getLocals();
        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, loader);

        byte[] fakeDex = new byte[] { 'd', 'e', 'x', '\n', '0', '3', '5', 0 };
        JSONObject params = new JSONObject()
            .put("at", "com.example.Pay#run")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/Pay;")
            .put("methodName", "run")
            .put("mode", "code")
            .put("dexBase64", java.util.Base64.getEncoder().encodeToString(fakeDex))
            .put("className", "com.sickworm.intellij.jugg.probe.generated.JuggProbe_locals");
        String probeId = manager.installProbe(params).data.getString("probeId");

        manager.onBreakpointHit(
            probeId, "com.example.Pay", "run", "()V", "Pay.kt", 12,
            null, new String[] { "count", "label" }, new Object[] { 42, "ok" }, 0
        );

        JSONObject hit = manager.pollProbe(probeId).data.getJSONArray("hits").getJSONObject(0);
        JSONObject result = hit.getJSONObject("result");
        Assert.assertEquals(42, result.getInt("count"));
        Assert.assertEquals("ok", result.getString("label"));
    }

    @Test
    public void snapshotBudget_isSharedAcrossSelfAndLocalsAndUnexpectedInstallStatusCleansUpNative() throws Exception {
        FakeNativeBackend backend = new FakeNativeBackend();
        BreakpointProbeManager manager = new BreakpointProbeManager(null, null, backend, null);

        // Unexpected status, null result, and empty array all trigger best-effort native cleanup.
        backend.nextMethodResult = new String[] { "WEIRD_STATUS" };
        JSONObject badInstall = new JSONObject()
            .put("at", "com.example.Bad#run")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/Bad;")
            .put("methodName", "run");
        Assert.assertFalse(manager.installProbe(badInstall).ok);
        backend.nextMethodResult = null;
        Assert.assertFalse(manager.installProbe(badInstall).ok);
        backend.nextMethodResult = new String[0];
        Assert.assertFalse(manager.installProbe(badInstall).ok);
        Assert.assertEquals(3, backend.removedIds.size());
        Assert.assertTrue(manager.listProbes().data.has("pid"));

        // Shared node budget stops expansion across self + locals even when total hit stays well under 64 KiB.
        backend.nextMethodResult = new String[] { "ACTIVE", "com.example.Heavy#run()V" };
        JSONObject install = new JSONObject()
            .put("at", "com.example.Heavy#run")
            .put("targetType", "method")
            .put("classSignature", "Lcom/example/Heavy;")
            .put("methodName", "run")
            .put("maxDepth", 3);
        String probeId = manager.installProbe(install).data.getString("probeId");

        java.util.List<Object> heavySelf = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            java.util.List<Object> inner = new java.util.ArrayList<>();
            for (int j = 0; j < 20; j++) {
                inner.add(new Object());
            }
            heavySelf.add(inner);
        }
        String[] names = new String[20];
        Object[] values = new Object[20];
        for (int i = 0; i < 20; i++) {
            names[i] = "obj" + i;
            java.util.List<Object> list = new java.util.ArrayList<>();
            for (int j = 0; j < 10; j++) {
                list.add(new Object());
            }
            values[i] = list;
        }
        manager.onBreakpointHit(probeId, "com.example.Heavy", "run", "()V", "Heavy.kt", 1, heavySelf, names, values, 0);

        JSONObject hit = manager.pollProbe(probeId).data.getJSONArray("hits").getJSONObject(0);
        Assert.assertTrue(hit.getBoolean("truncated"));
        Assert.assertFalse("Shared budget should truncate before hitting 64 KiB fallback", hit.has("truncationReason"));
        Assert.assertTrue(hit.getJSONObject("locals").toString().contains("node budget exceeded"));
        Assert.assertTrue(manager.clearProbe("all").data.has("pid"));
    }
}
