package com.sickworm.intellij.jugg.viewhierarchy.probe;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assert;
import org.junit.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class ProbeValueSerializerTest {

    @SuppressWarnings("unused")
    private static final class CycleNode {
        final String name;
        CycleNode next;

        CycleNode(String name) {
            this.name = name;
        }
    }

    @SuppressWarnings("unused")
    private static final class NestedPayload {
        final String label;
        final NestedPayload child;

        NestedPayload(String label, NestedPayload child) {
            this.label = label;
            this.child = child;
        }
    }

    @Test
    public void serialize_breaksCircularReferencesWithoutStackOverflow() throws Exception {
        CycleNode a = new CycleNode("a");
        CycleNode b = new CycleNode("b");
        a.next = b;
        b.next = a;

        ProbeValueSerializer.SerializationResult result = ProbeValueSerializer.serialize(a, 5);
        JSONObject root = (JSONObject) result.jsonValue;
        Assert.assertEquals("a", root.getString("name"));
        JSONObject second = root.getJSONObject("next");
        Assert.assertEquals("b", second.getString("name"));
        Assert.assertTrue(second.getString("next").startsWith("<circular ref:"));
    }

    @Test
    public void serialize_enforcesDepthCollectionAndStringBounds() throws Exception {
        NestedPayload deep = new NestedPayload("l0", new NestedPayload("l1", new NestedPayload("l2", null)));
        ProbeValueSerializer.SerializationResult shallow = ProbeValueSerializer.serialize(deep, 1);
        JSONObject root = (JSONObject) shallow.jsonValue;
        Assert.assertEquals("l0", root.getString("label"));
        Assert.assertTrue(root.getString("child").contains("maxDepth=1"));
        Assert.assertTrue(shallow.truncated);

        List<Integer> bigList = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            bigList.add(i);
        }
        ProbeValueSerializer.SerializationResult listResult = ProbeValueSerializer.serialize(bigList, 2);
        JSONArray array = (JSONArray) listResult.jsonValue;
        Assert.assertEquals(ProbeValueSerializer.MAX_COLLECTION_ITEMS + 1, array.length());
        Assert.assertTrue(array.getString(ProbeValueSerializer.MAX_COLLECTION_ITEMS).contains("Collection size=30"));
        Assert.assertTrue(listResult.truncated);

        StringBuilder longStr = new StringBuilder();
        for (int i = 0; i < ProbeValueSerializer.MAX_STRING_LENGTH + 50; i++) {
            longStr.append('x');
        }
        ProbeValueSerializer.SerializationResult strResult = ProbeValueSerializer.serialize(longStr.toString(), 2);
        Assert.assertTrue(strResult.jsonValue.toString().contains("<truncated len="));
        Assert.assertTrue(strResult.truncated);
    }

    @Test
    public void serialize_unwrapsWeakReferenceAndSummarizesHeavyTypes() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ref", new WeakReference<>("hello"));
        payload.put("bytes", new byte[128]);
        payload.put("nan", Double.NaN);
        payload.put("thread", Thread.currentThread());

        ProbeValueSerializer.SerializationResult result = ProbeValueSerializer.serialize(payload, 3);
        JSONObject json = (JSONObject) result.jsonValue;
        Assert.assertEquals("WeakReference", json.getJSONObject("ref").getString("_wrapper"));
        Assert.assertEquals("hello", json.getJSONObject("ref").getString("value"));
        Assert.assertEquals("<byte[128]>", json.getString("bytes"));
        Assert.assertEquals("NaN", json.getString("nan"));
        Assert.assertTrue(json.getString("thread").startsWith("<Thread name="));
    }

    private static final class PrivateLazyImpl<T> implements kotlin.Lazy<T> {
        private final boolean initialized;
        private final T value;
        boolean getValueCalled;

        PrivateLazyImpl(boolean initialized, T value) {
            this.initialized = initialized;
            this.value = value;
        }

        @Override
        public T getValue() {
            getValueCalled = true;
            return value;
        }

        @Override
        public boolean isInitialized() {
            return initialized;
        }
    }

    private static final class PrivateStateFlowImpl<T> implements kotlinx.coroutines.flow.StateFlow<T> {
        private final T value;

        PrivateStateFlowImpl(T value) {
            this.value = value;
        }

        @Override
        public T getValue() {
            return value;
        }
    }

    private static final class PrivateLiveDataImpl<T> extends androidx.lifecycle.LiveData<T> {
        private final T value;

        PrivateLiveDataImpl(T value) {
            this.value = value;
        }

        @Override
        public T getValue() {
            return value;
        }
    }

    @Test
    public void serialize_unwrapsPrivateLazyStateFlowAndLiveDataWithoutEvaluatingUninitializedLazy() throws Exception {
        PrivateLazyImpl<String> uninitializedLazy = new PrivateLazyImpl<>(false, "side-effect");
        PrivateLazyImpl<String> initializedLazy = new PrivateLazyImpl<>(true, "ready");
        PrivateStateFlowImpl<Integer> stateFlow = new PrivateStateFlowImpl<>(42);
        PrivateLiveDataImpl<String> liveData = new PrivateLiveDataImpl<>("active");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("uninitLazy", uninitializedLazy);
        payload.put("initLazy", initializedLazy);
        payload.put("flow", stateFlow);
        payload.put("live", liveData);

        ProbeValueSerializer.SerializationResult result = ProbeValueSerializer.serialize(payload, 3);
        JSONObject json = (JSONObject) result.jsonValue;

        Assert.assertEquals("<Lazy: uninitialized>", json.getString("uninitLazy"));
        Assert.assertFalse("Uninitialized Lazy.getValue() must not be invoked", uninitializedLazy.getValueCalled);
        Assert.assertEquals("Lazy", json.getJSONObject("initLazy").getString("_wrapper"));
        Assert.assertEquals("ready", json.getJSONObject("initLazy").getString("value"));
        Assert.assertEquals("StateFlow", json.getJSONObject("flow").getString("_wrapper"));
        Assert.assertEquals(42, json.getJSONObject("flow").getInt("value"));
        Assert.assertEquals("LiveData", json.getJSONObject("live").getString("_wrapper"));
        Assert.assertEquals("active", json.getJSONObject("live").getString("value"));
    }

    @Test
    public void clampDepth_clampsIntoValidRange() {
        Assert.assertEquals(ProbeValueSerializer.MIN_DEPTH, ProbeValueSerializer.clampDepth(0));
        Assert.assertEquals(ProbeValueSerializer.MIN_DEPTH, ProbeValueSerializer.clampDepth(-3));
        Assert.assertEquals(3, ProbeValueSerializer.clampDepth(3));
        Assert.assertEquals(ProbeValueSerializer.MAX_DEPTH, ProbeValueSerializer.clampDepth(99));
    }

    private static final class MutableBigDecimal extends java.math.BigDecimal {
        private String current;

        MutableBigDecimal(String initial) {
            super(initial);
            this.current = initial;
        }

        void setCurrent(String next) {
            this.current = next;
        }

        @Override
        public String toString() {
            return current;
        }
    }

    @Test
    public void serialize_preservesPhase1RawJsonArraysWhileSerializeSnapshotDeepCopiesAndBounds() throws Exception {
        // Phase 1 exec_dex compatibility: serialize() keeps a 25-item JSONArray intact.
        JSONArray raw25 = new JSONArray();
        for (int i = 0; i < 25; i++) {
            raw25.put(i);
        }
        ProbeValueSerializer.SerializationResult immediateRes = ProbeValueSerializer.serialize(raw25, 2);
        Assert.assertSame(raw25, immediateRes.jsonValue);
        Assert.assertEquals(25, ((JSONArray) immediateRes.jsonValue).length());
        Assert.assertFalse(immediateRes.truncated);

        // Snapshot mode: serializeSnapshot() deep-copies, bounds, and snapshots mutable Numbers & BigDecimal subclasses.
        JSONObject liveObj = new JSONObject().put("k", "initial");
        JSONArray liveArr = new JSONArray().put("a");
        java.util.concurrent.atomic.AtomicInteger liveInt = new java.util.concurrent.atomic.AtomicInteger(7);
        java.util.concurrent.atomic.AtomicLong liveLong = new java.util.concurrent.atomic.AtomicLong(9007199254740993L);
        MutableBigDecimal liveBd = new MutableBigDecimal("12.34");

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("obj", liveObj);
        input.put("arr", liveArr);
        input.put("bigArr", raw25);
        input.put("ai", liveInt);
        input.put("al", liveLong);
        input.put("bd", liveBd);

        ProbeValueSerializer.SerializationResult res = ProbeValueSerializer.serializeSnapshot(input, 3);
        JSONObject out = (JSONObject) res.jsonValue;

        liveObj.put("k", "mutated");
        liveArr.put("b");
        liveInt.set(42);
        liveLong.set(1L);
        liveBd.setCurrent("99.99");

        Assert.assertNotSame(liveObj, out.getJSONObject("obj"));
        Assert.assertNotSame(liveArr, out.getJSONArray("arr"));
        Assert.assertEquals("initial", out.getJSONObject("obj").getString("k"));
        Assert.assertEquals(1, out.getJSONArray("arr").length());
        Assert.assertEquals(ProbeValueSerializer.MAX_COLLECTION_ITEMS + 1, out.getJSONArray("bigArr").length());
        Assert.assertTrue(res.truncated);
        Assert.assertEquals(7, out.getInt("ai"));
        Assert.assertEquals(9007199254740993L, out.getLong("al"));
        // Snapshot mode summarizes custom Number subclasses without invoking arbitrary user methods.
        Assert.assertTrue(String.valueOf(out.get("bd")).contains("MutableBigDecimal@"));

        // Phase 1 immediate serialize() preserves HEAD behavior: returns custom Number directly without calling doubleValue().
        Number throwingNumber = new Number() {
            @Override
            public int intValue() {
                throw new UnsupportedOperationException("must not be called");
            }

            @Override
            public long longValue() {
                throw new UnsupportedOperationException("must not be called");
            }

            @Override
            public float floatValue() {
                throw new UnsupportedOperationException("must not be called");
            }

            @Override
            public double doubleValue() {
                throw new UnsupportedOperationException("must not be called");
            }
        };
        ProbeValueSerializer.SerializationResult immediateNumRes = ProbeValueSerializer.serialize(throwingNumber, 2);
        Assert.assertSame(throwingNumber, immediateNumRes.jsonValue);
        Assert.assertTrue(String.valueOf(ProbeValueSerializer.serializeSnapshot(throwingNumber, 2).jsonValue).contains("@"));
    }

    @Test
    public void serializeSnapshot_neverAcquiresBusinessMonitorOnStringBufferOrSynchronizedContainers() throws Exception {
        final StringBuffer bufA = new StringBuffer("alpha");
        final StringBuffer bufB = new StringBuffer("beta");
        final Map<Object, Object> mapWithLockedKeyA = new LinkedHashMap<>();
        mapWithLockedKeyA.put(bufB, "v");
        final Map<Object, Object> mapWithLockedKeyB = new LinkedHashMap<>();
        mapWithLockedKeyB.put(bufA, "v");
        final java.util.concurrent.CountDownLatch lockedBoth = new java.util.concurrent.CountDownLatch(2);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<Object> outA = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<Object> outB = new java.util.concurrent.atomic.AtomicReference<>();

        Thread t1 = new Thread(() -> {
            synchronized (bufA) {
                lockedBoth.countDown();
                try {
                    Assert.assertTrue(lockedBoth.await(3, java.util.concurrent.TimeUnit.SECONDS));
                    outA.set(ProbeValueSerializer.serializeSnapshot(mapWithLockedKeyA, 2).jsonValue);
                    release.await(3, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        });
        Thread t2 = new Thread(() -> {
            synchronized (bufB) {
                lockedBoth.countDown();
                try {
                    Assert.assertTrue(lockedBoth.await(3, java.util.concurrent.TimeUnit.SECONDS));
                    outB.set(ProbeValueSerializer.serializeSnapshot(mapWithLockedKeyB, 2).jsonValue);
                    release.countDown();
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        });
        t1.start();
        t2.start();
        t1.join(3000);
        t2.join(3000);
        Assert.assertFalse("Thread 1 deadlocked on StringBuffer map-key snapshot", t1.isAlive());
        Assert.assertFalse("Thread 2 deadlocked on StringBuffer map-key snapshot", t2.isAlive());
        Assert.assertNull(failure.get());
        Assert.assertTrue(String.valueOf(outA.get()).contains("java.lang.StringBuffer@"));
        Assert.assertTrue(String.valueOf(outB.get()).contains("java.lang.StringBuffer@"));

        // Synchronized and Unmodifiable (which may wrap synchronized) collections/maps are summarized without locking.
        Object syncList = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        Object syncMap = java.util.Collections.synchronizedMap(new java.util.HashMap<>());
        Object unmodSyncList = java.util.Collections.unmodifiableList((java.util.List<?>) syncList);
        Object unmodSyncMap = java.util.Collections.unmodifiableMap((java.util.Map<?, ?>) syncMap);
        Assert.assertTrue(String.valueOf(ProbeValueSerializer.serializeSnapshot(syncList, 2).jsonValue).contains("Synchronized"));
        Assert.assertTrue(String.valueOf(ProbeValueSerializer.serializeSnapshot(syncMap, 2).jsonValue).contains("Synchronized"));
        Assert.assertTrue(String.valueOf(ProbeValueSerializer.serializeSnapshot(unmodSyncList, 2).jsonValue).contains("Unmodifiable"));
        Assert.assertTrue(String.valueOf(ProbeValueSerializer.serializeSnapshot(unmodSyncMap, 2).jsonValue).contains("Unmodifiable"));
    }

    @Test
    public void serializeSnapshot_sharedBudgetStopsExpansionAcrossCallsForNodesAndChars() throws Exception {
        // Shared char budget stops string expansion across repeated calls.
        ProbeValueSerializer.SnapshotBudget charBudget = new ProbeValueSerializer.SnapshotBudget();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 950; i++) {
            sb.append('x');
        }
        String chunk = sb.toString();
        ProbeValueSerializer.SerializationResult last = null;
        for (int i = 0; i < 120; i++) {
            last = ProbeValueSerializer.serializeSnapshot(chunk, 2, charBudget);
        }
        Assert.assertTrue(charBudget.isTruncated());
        Assert.assertTrue(last.truncated);
        Assert.assertTrue(String.valueOf(last.jsonValue).contains("snapshot budget exceeded"));

        // Shared node budget stops complex object expansion across repeated calls.
        ProbeValueSerializer.SnapshotBudget nodeBudget = new ProbeValueSerializer.SnapshotBudget();
        java.util.List<Object> nested = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) {
            java.util.Map<String, Object> m = new LinkedHashMap<>();
            m.put("a", new Object());
            nested.add(m);
        }
        ProbeValueSerializer.SerializationResult lastNode = null;
        for (int i = 0; i < 30; i++) {
            lastNode = ProbeValueSerializer.serializeSnapshot(nested, 3, nodeBudget);
        }
        Assert.assertTrue(nodeBudget.isTruncated());
        Assert.assertTrue(lastNode.truncated);
        Assert.assertTrue(String.valueOf(lastNode.jsonValue).contains("node budget exceeded"));

        // Depth-limit summaries and non-String map keys must also charge the shared char budget.
        ProbeValueSerializer.SnapshotBudget depthBudget = new ProbeValueSerializer.SnapshotBudget();
        java.util.List<Object> level0 = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            java.util.Map<Object, Object> level1 = new LinkedHashMap<>();
            for (int j = 0; j < 20; j++) {
                java.util.List<Object> level2 = new java.util.ArrayList<>();
                for (int k = 0; k < 20; k++) {
                    level2.add(new Object());
                }
                level1.put(new Object(), level2);
            }
            level0.add(level1);
        }
        ProbeValueSerializer.SerializationResult depthRes = ProbeValueSerializer.serializeSnapshot(level0, 2, depthBudget);
        Assert.assertTrue(depthBudget.isTruncated());
        Assert.assertTrue(depthRes.truncated);
        String serializedDepth = String.valueOf(depthRes.jsonValue);
        Assert.assertTrue(
            "Depth-limit summaries should stop early under char/node budget, got len=" + serializedDepth.length(),
            serializedDepth.length() <= ProbeValueSerializer.MAX_SNAPSHOT_CHARS + 16 * 1024
        );

        // Huge BigInteger / BigDecimal are summarized without full decimal expansion in snapshot mode.
        java.math.BigInteger hugeInt = java.math.BigInteger.ONE.shiftLeft(4096);
        java.math.BigDecimal hugeDec = new java.math.BigDecimal(hugeInt, 2000);
        Assert.assertTrue(String.valueOf(ProbeValueSerializer.serializeSnapshot(hugeInt, 2).jsonValue).startsWith("<BigInteger bits="));
        Assert.assertTrue(String.valueOf(ProbeValueSerializer.serializeSnapshot(hugeDec, 2).jsonValue).startsWith("<BigDecimal bits="));
    }
}
