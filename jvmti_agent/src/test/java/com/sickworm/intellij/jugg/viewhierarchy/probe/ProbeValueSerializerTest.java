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
}
