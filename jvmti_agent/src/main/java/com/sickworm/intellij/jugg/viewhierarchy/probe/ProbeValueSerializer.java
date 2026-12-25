package com.sickworm.intellij.jugg.viewhierarchy.probe;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.Reference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded, cycle-safe serializer that converts arbitrary runtime probe return values into JSON.
 */
public final class ProbeValueSerializer {

    public static final int DEFAULT_MAX_DEPTH = 2;
    public static final int MIN_DEPTH = 1;
    public static final int MAX_DEPTH = 5;

    static final int MAX_COLLECTION_ITEMS = 20;
    static final int MAX_OBJECT_FIELDS = 50;
    static final int MAX_STRING_LENGTH = 1000;
    static final int MAX_SERIALIZED_NODES = 500;
    static final int MAX_SNAPSHOT_CHARS = 96 * 1024;
    private static final int MAX_BIG_NUMBER_BITS = 1024;

    private static final String[] SUMMARY_ONLY_PREFIXES = new String[] {
        "android.content.Context",
        "android.view.View",
        "android.view.Window",
        "android.graphics.Bitmap",
        "android.graphics.drawable.Drawable",
        "android.graphics.Canvas",
        "android.os.Looper",
        "android.os.Handler",
        "android.os.Binder",
        "android.os.IBinder",
        "kotlinx.coroutines.CoroutineScope",
        "kotlinx.coroutines.Job",
        "kotlin.coroutines.CoroutineContext",
    };

    private ProbeValueSerializer() {
    }

    public static final class SerializationResult {
        public final Object jsonValue;
        public final String typeName;
        public final boolean truncated;

        public SerializationResult(Object jsonValue, String typeName, boolean truncated) {
            this.jsonValue = jsonValue;
            this.typeName = typeName;
            this.truncated = truncated;
        }
    }

    /**
     * Shared node and character budget across all values serialized for one breakpoint hit snapshot.
     */
    public static final class SnapshotBudget {
        int nodeCount;
        int charCount;
        boolean truncated;

        public SnapshotBudget() {
        }

        public boolean isTruncated() {
            return truncated;
        }

        boolean isCharBudgetExhausted() {
            return charCount >= MAX_SNAPSHOT_CHARS;
        }

        void chargeOverhead(int chars) {
            if (chars <= 0) {
                return;
            }
            int next = charCount + chars;
            if (next >= MAX_SNAPSHOT_CHARS) {
                charCount = MAX_SNAPSHOT_CHARS;
                truncated = true;
            } else {
                charCount = next;
            }
        }
    }

    public static int clampDepth(int requestedDepth) {
        return Math.max(MIN_DEPTH, Math.min(MAX_DEPTH, requestedDepth));
    }

    /**
     * Serializes immediate exec_dex return values, preserving raw JSONObject/JSONArray payloads.
     */
    public static SerializationResult serialize(Object value, int requestedDepth) {
        return serializeInternal(value, requestedDepth, false, null);
    }

    /**
     * Deep-copies and bounds values for retained breakpoint hit snapshots so later in-app
     * mutations to JSONObject/JSONArray/mutable Numbers never alter polled results.
     */
    public static SerializationResult serializeSnapshot(Object value, int requestedDepth) {
        return serializeSnapshot(value, requestedDepth, new SnapshotBudget());
    }

    /**
     * Deep-copies and bounds values using a shared per-hit budget across self and all locals.
     */
    public static SerializationResult serializeSnapshot(
        Object value,
        int requestedDepth,
        SnapshotBudget sharedBudget
    ) {
        SnapshotBudget effective = sharedBudget == null ? new SnapshotBudget() : sharedBudget;
        return serializeInternal(value, requestedDepth, true, effective);
    }

    private static SerializationResult serializeInternal(
        Object value,
        int requestedDepth,
        boolean deepCopyJsonContainers,
        SnapshotBudget sharedBudget
    ) {
        int maxDepth = clampDepth(requestedDepth);
        State state = new State(maxDepth, deepCopyJsonContainers, sharedBudget);
        String typeName = value == null ? "null" : value.getClass().getName();
        Object jsonValue = serializeNode(value, 0, state);
        return new SerializationResult(jsonValue, typeName, state.truncated);
    }

    private static Object serializeNode(Object value, int depth, State state) {
        if (value == null) {
            state.chargeScalar(4);
            return JSONObject.NULL;
        }
        if (!state.deepCopyJsonContainers && (value instanceof JSONObject || value instanceof JSONArray)) {
            return value;
        }
        if (state.isCharBudgetExhausted()) {
            state.markTruncated();
            return "<truncated: snapshot budget exceeded>";
        }
        if (value instanceof Boolean) {
            state.chargeScalar(5);
            return value;
        }
        if (value instanceof Number) {
            Object safe = safeNumber((Number) value, state.deepCopyJsonContainers);
            if (state.budget != null) {
                int cost = (safe instanceof String || safe instanceof BigInteger || safe instanceof BigDecimal)
                    ? safe.toString().length()
                    : 16;
                state.chargeScalar(cost);
            }
            return safe;
        }
        if (value instanceof Character) {
            state.chargeScalar(2);
            return String.valueOf(value);
        }
        if (value instanceof String) {
            return truncateString((String) value, state);
        }
        if (value instanceof CharSequence) {
            // In breakpoint snapshot mode, never invoke synchronized/arbitrary CharSequence.toString()
            // (e.g. StringBuffer acquires object monitors and can deadlock business threads).
            if (state.deepCopyJsonContainers) {
                String summary = "<" + identityTag(value) + ">";
                state.chargeScalar(summary.length());
                return summary;
            }
            return truncateString(value.toString(), state);
        }
        if (value instanceof Enum<?>) {
            String name = ((Enum<?>) value).name();
            state.chargeScalar(name.length());
            return name;
        }
        if (value instanceof Class<?>) {
            String name = ((Class<?>) value).getName();
            state.chargeScalar(name.length());
            return name;
        }

        if (!state.consumeNode()) {
            return "<truncated: node budget exceeded (" + value.getClass().getSimpleName() + ")>";
        }

        if (value instanceof byte[]) {
            String summary = "<byte[" + ((byte[]) value).length + "]>";
            state.chargeScalar(summary.length());
            return summary;
        }
        if (isSummaryOnlyType(value)) {
            String summary = summarizeHeavyObject(value);
            state.chargeScalar(summary.length());
            return summary;
        }

        if (state.activeStack.containsKey(value)) {
            String summary = "<circular ref: " + identityTag(value) + ">";
            state.chargeScalar(summary.length());
            return summary;
        }
        state.activeStack.put(value, Boolean.TRUE);
        try {
            if (value instanceof JSONObject) {
                if (state.deepCopyJsonContainers && value.getClass() != JSONObject.class) {
                    String summary = "<" + identityTag(value) + ">";
                    state.chargeScalar(summary.length());
                    return summary;
                }
                return serializeJsonObject((JSONObject) value, depth, state);
            }
            if (value instanceof JSONArray) {
                if (state.deepCopyJsonContainers && value.getClass() != JSONArray.class) {
                    String summary = "<" + identityTag(value) + ">";
                    state.chargeScalar(summary.length());
                    return summary;
                }
                return serializeJsonArray((JSONArray) value, depth, state);
            }
            Object unwrapped = trySerializeWrapper(value, depth, state);
            if (unwrapped != null) {
                return unwrapped;
            }
            if (value instanceof Map<?, ?>) {
                if (state.deepCopyJsonContainers && !isLockFreeMap(value)) {
                    String summary = "<" + identityTag(value) + ">";
                    state.chargeScalar(summary.length());
                    return summary;
                }
                return serializeMap((Map<?, ?>) value, depth, state);
            }
            if (value instanceof Collection<?>) {
                if (state.deepCopyJsonContainers && !isLockFreeCollection(value)) {
                    String summary = "<" + identityTag(value) + ">";
                    state.chargeScalar(summary.length());
                    return summary;
                }
                return serializeCollection((Collection<?>) value, depth, state);
            }
            if (value.getClass().isArray()) {
                return serializeArray(value, depth, state);
            }
            if (isSafeToStringType(value)) {
                return truncateString(String.valueOf(value), state);
            }
            if (depth >= state.maxDepth) {
                state.markTruncated();
                String summary = "<" + identityTag(value) + " (maxDepth=" + state.maxDepth + ")>";
                state.chargeScalar(summary.length());
                return summary;
            }
            return serializeObjectFields(value, depth, state);
        } finally {
            state.activeStack.remove(value);
        }
    }

    private static Object trySerializeWrapper(Object value, int depth, State state) {
        if (value instanceof Reference<?>) {
            Object target = ((Reference<?>) value).get();
            return wrapSpecial(value.getClass().getSimpleName(), target, depth, state);
        }
        // In snapshot mode, skip reflective getter invocations on Lazy/StateFlow/LiveData because
        // implementations such as SynchronizedLazyImpl acquire monitors or run user code.
        if (state.deepCopyJsonContainers) {
            return null;
        }
        Class<?> lazyInterface = findInterface(value.getClass(), "kotlin.Lazy");
        if (lazyInterface != null) {
            try {
                Method isInitialized = lazyInterface.getMethod("isInitialized");
                isInitialized.setAccessible(true);
                Object initialized = isInitialized.invoke(value);
                if (!Boolean.TRUE.equals(initialized)) {
                    return "<Lazy: uninitialized>";
                }
                Method getValue = lazyInterface.getMethod("getValue");
                getValue.setAccessible(true);
                return wrapSpecial("Lazy", getValue.invoke(value), depth, state);
            } catch (Throwable ignore) {
                return "<Lazy: unreadable>";
            }
        }
        Class<?> stateFlowInterface = findInterface(value.getClass(), "kotlinx.coroutines.flow.StateFlow");
        if (stateFlowInterface != null) {
            try {
                Method getValue = stateFlowInterface.getMethod("getValue");
                getValue.setAccessible(true);
                return wrapSpecial("StateFlow", getValue.invoke(value), depth, state);
            } catch (Throwable ignore) {
                return "<StateFlow: unreadable>";
            }
        }
        if (extendsClass(value.getClass(), "androidx.lifecycle.LiveData")) {
            try {
                Method getValue = findNoArgMethod(value.getClass(), "getValue");
                if (getValue != null) {
                    getValue.setAccessible(true);
                    return wrapSpecial("LiveData", getValue.invoke(value), depth, state);
                }
            } catch (Throwable ignore) {
                return "<LiveData: unreadable>";
            }
        }
        return null;
    }

    private static JSONObject wrapSpecial(String wrapperName, Object inner, int depth, State state) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("_wrapper", wrapperName);
            obj.put("value", serializeNode(inner, depth, state));
        } catch (JSONException ignore) {
            // Unreachable for valid JSON keys.
        }
        return obj;
    }

    private static JSONObject serializeJsonObject(JSONObject src, int depth, State state) {
        JSONObject out = new JSONObject();
        Iterator<String> keys = src.keys();
        int count = 0;
        while (keys.hasNext()) {
            if (state.isCharBudgetExhausted()) {
                state.markTruncated();
                try {
                    out.put("_truncated", "snapshot budget exceeded");
                } catch (JSONException ignore) {
                }
                break;
            }
            if (count >= MAX_COLLECTION_ITEMS) {
                state.markTruncated();
                try {
                    out.put("_truncated", "JSONObject size=" + src.length() + ", showing first " + MAX_COLLECTION_ITEMS);
                } catch (JSONException ignore) {
                }
                break;
            }
            String rawKey = keys.next();
            String key = rawKey == null ? "null" : truncateString(rawKey, state);
            Object rawVal = src.opt(rawKey);
            Object normalized = rawVal == JSONObject.NULL ? null : rawVal;
            Object serialized = depth >= state.maxDepth
                ? summarizeAtDepthLimit(normalized, state)
                : serializeNode(normalized, depth + 1, state);
            try {
                out.put(key, serialized);
            } catch (JSONException ignore) {
            }
            count++;
        }
        return out;
    }

    private static JSONArray serializeJsonArray(JSONArray src, int depth, State state) {
        int len = src.length();
        JSONArray out = new JSONArray();
        int limit = Math.min(len, MAX_COLLECTION_ITEMS);
        for (int i = 0; i < limit; i++) {
            if (state.isCharBudgetExhausted()) {
                state.markTruncated();
                out.put("<truncated: snapshot budget exceeded>");
                return out;
            }
            Object rawItem = src.opt(i);
            Object normalized = rawItem == JSONObject.NULL ? null : rawItem;
            out.put(depth >= state.maxDepth
                ? summarizeAtDepthLimit(normalized, state)
                : serializeNode(normalized, depth + 1, state));
        }
        if (len > MAX_COLLECTION_ITEMS) {
            state.markTruncated();
            out.put("<truncated: JSONArray length=" + len + ">");
        }
        return out;
    }

    private static JSONObject serializeMap(Map<?, ?> map, int depth, State state) {
        JSONObject out = new JSONObject();
        int count = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (state.isCharBudgetExhausted()) {
                state.markTruncated();
                try {
                    out.put("_truncated", "snapshot budget exceeded");
                } catch (JSONException ignore) {
                }
                break;
            }
            if (count >= MAX_COLLECTION_ITEMS) {
                state.markTruncated();
                try {
                    out.put("_truncated", "Map size=" + map.size() + ", showing first " + MAX_COLLECTION_ITEMS);
                } catch (JSONException ignore) {
                }
                break;
            }
            String key = safeMapKey(entry.getKey(), state);
            Object serialized = depth >= state.maxDepth
                ? summarizeAtDepthLimit(entry.getValue(), state)
                : serializeNode(entry.getValue(), depth + 1, state);
            try {
                out.put(key, serialized);
            } catch (JSONException ignore) {
            }
            count++;
        }
        return out;
    }

    private static JSONArray serializeCollection(Collection<?> collection, int depth, State state) {
        JSONArray out = new JSONArray();
        int count = 0;
        for (Object item : collection) {
            if (state.isCharBudgetExhausted()) {
                state.markTruncated();
                out.put("<truncated: snapshot budget exceeded>");
                break;
            }
            if (count >= MAX_COLLECTION_ITEMS) {
                state.markTruncated();
                out.put("<truncated: Collection size=" + collection.size() + ">");
                break;
            }
            out.put(depth >= state.maxDepth
                ? summarizeAtDepthLimit(item, state)
                : serializeNode(item, depth + 1, state));
            count++;
        }
        return out;
    }

    private static JSONArray serializeArray(Object array, int depth, State state) {
        int len = Array.getLength(array);
        JSONArray out = new JSONArray();
        int limit = Math.min(len, MAX_COLLECTION_ITEMS);
        for (int i = 0; i < limit; i++) {
            if (state.isCharBudgetExhausted()) {
                state.markTruncated();
                out.put("<truncated: snapshot budget exceeded>");
                return out;
            }
            Object item = Array.get(array, i);
            out.put(depth >= state.maxDepth
                ? summarizeAtDepthLimit(item, state)
                : serializeNode(item, depth + 1, state));
        }
        if (len > MAX_COLLECTION_ITEMS) {
            state.markTruncated();
            out.put("<truncated: array length=" + len + ">");
        }
        return out;
    }

    private static JSONObject serializeObjectFields(Object target, int depth, State state) {
        JSONObject out = new JSONObject();
        try {
            out.put("_type", target.getClass().getName());
            state.chargeScalar(target.getClass().getName().length() + 8);
        } catch (JSONException ignore) {
        }
        int fieldCount = 0;
        Class<?> current = target.getClass();
        while (current != null && current != Object.class) {
            Field[] fields = current.getDeclaredFields();
            for (Field field : fields) {
                int modifiers = field.getModifiers();
                if (Modifier.isStatic(modifiers) || field.isSynthetic()) {
                    continue;
                }
                if (state.isCharBudgetExhausted()) {
                    state.markTruncated();
                    try {
                        out.put("_truncated", "snapshot budget exceeded");
                    } catch (JSONException ignore) {
                    }
                    return out;
                }
                if (fieldCount >= MAX_OBJECT_FIELDS) {
                    state.markTruncated();
                    try {
                        out.put("_truncated", "fields capped at " + MAX_OBJECT_FIELDS);
                    } catch (JSONException ignore) {
                    }
                    return out;
                }
                String key = out.has(field.getName())
                    ? current.getSimpleName() + "." + field.getName()
                    : field.getName();
                state.chargeScalar(key.length() + 4);
                try {
                    field.setAccessible(true);
                    Object val = field.get(target);
                    out.put(key, serializeNode(val, depth + 1, state));
                } catch (Throwable t) {
                    try {
                        out.put(key, "<unreadable: " + t.getClass().getSimpleName() + ">");
                    } catch (JSONException ignore) {
                    }
                }
                fieldCount++;
            }
            current = current.getSuperclass();
        }
        return out;
    }

    private static Object summarizeAtDepthLimit(Object value, State state) {
        if (value == null) {
            state.chargeScalar(4);
            return JSONObject.NULL;
        }
        if (state.isCharBudgetExhausted()) {
            state.markTruncated();
            return "<truncated: snapshot budget exceeded>";
        }
        if (value instanceof Boolean || value instanceof Number || value instanceof Enum<?>
            || value instanceof Character || value instanceof Class<?>) {
            return serializeNode(value, state.maxDepth, state);
        }
        if (value instanceof String) {
            return truncateString((String) value, state);
        }
        if (value instanceof CharSequence) {
            if (state.deepCopyJsonContainers) {
                String summary = "<" + identityTag(value) + ">";
                state.chargeScalar(summary.length());
                return summary;
            }
            return truncateString(value.toString(), state);
        }
        state.markTruncated();
        String summary;
        if (value instanceof JSONObject) {
            if (state.deepCopyJsonContainers && value.getClass() != JSONObject.class) {
                summary = "<" + identityTag(value) + ">";
            } else {
                summary = "<JSONObject size=" + ((JSONObject) value).length() + ">";
            }
        } else if (value instanceof JSONArray) {
            if (state.deepCopyJsonContainers && value.getClass() != JSONArray.class) {
                summary = "<" + identityTag(value) + ">";
            } else {
                summary = "<JSONArray size=" + ((JSONArray) value).length() + ">";
            }
        } else if (value instanceof Collection<?>) {
            if (state.deepCopyJsonContainers && !isLockFreeCollection(value)) {
                summary = "<" + identityTag(value) + ">";
            } else {
                summary = "<" + value.getClass().getSimpleName() + " size=" + ((Collection<?>) value).size() + ">";
            }
        } else if (value instanceof Map<?, ?>) {
            if (state.deepCopyJsonContainers && !isLockFreeMap(value)) {
                summary = "<" + identityTag(value) + ">";
            } else {
                summary = "<" + value.getClass().getSimpleName() + " size=" + ((Map<?, ?>) value).size() + ">";
            }
        } else if (value.getClass().isArray()) {
            summary = "<" + value.getClass().getComponentType().getSimpleName() + "[" + Array.getLength(value) + "]>";
        } else {
            summary = "<" + identityTag(value) + ">";
        }
        state.chargeScalar(summary.length());
        return summary;
    }

    private static String safeMapKey(Object rawKey, State state) {
        if (rawKey == null) {
            state.chargeScalar(6);
            return "null";
        }
        if (rawKey instanceof String) {
            return truncateString((String) rawKey, state);
        }
        if (!state.deepCopyJsonContainers) {
            return truncateString(String.valueOf(rawKey), state);
        }
        // In snapshot mode, never invoke arbitrary key.toString() (e.g. StringBuffer or custom Number).
        String key;
        if (rawKey instanceof Boolean || rawKey instanceof Character) {
            key = String.valueOf(rawKey);
        } else if (rawKey instanceof Enum<?>) {
            key = ((Enum<?>) rawKey).name();
        } else if (rawKey instanceof Class<?>) {
            key = ((Class<?>) rawKey).getName();
        } else {
            Class<?> cls = rawKey.getClass();
            if (cls == Integer.class || cls == Long.class || cls == Short.class || cls == Byte.class
                || cls == Float.class || cls == Double.class) {
                key = rawKey.toString();
            } else if (cls == BigInteger.class || cls == BigDecimal.class) {
                key = String.valueOf(safeNumber((Number) rawKey, true));
            } else if (cls == AtomicInteger.class) {
                key = Integer.toString(((AtomicInteger) rawKey).get());
            } else if (cls == AtomicLong.class) {
                key = Long.toString(((AtomicLong) rawKey).get());
            } else {
                key = "<" + identityTag(rawKey) + ">";
            }
        }
        state.chargeScalar(key.length() + 4);
        return key;
    }

    private static Object safeNumber(Number number, boolean snapshotMode) {
        Class<?> cls = number.getClass();
        if (cls == Double.class) {
            double d = (Double) number;
            return (Double.isNaN(d) || Double.isInfinite(d)) ? String.valueOf(d) : number;
        }
        if (cls == Float.class) {
            float f = (Float) number;
            return (Float.isNaN(f) || Float.isInfinite(f)) ? String.valueOf(f) : number;
        }
        // Preserve exact Phase 1 immediate exec_dex behavior: return non-Float/Double Numbers as-is
        // without invoking custom subclass doubleValue()/longValue() methods.
        if (!snapshotMode) {
            return number;
        }
        if (cls == Integer.class || cls == Long.class || cls == Short.class || cls == Byte.class) {
            return number;
        }
        if (cls == BigInteger.class) {
            int bits = ((BigInteger) number).bitLength();
            return bits > MAX_BIG_NUMBER_BITS ? "<BigInteger bits=" + bits + ">" : number;
        }
        if (cls == BigDecimal.class) {
            BigDecimal bd = (BigDecimal) number;
            int bits = bd.unscaledValue().bitLength();
            if (bits > MAX_BIG_NUMBER_BITS || Math.abs((long) bd.scale()) > MAX_BIG_NUMBER_BITS) {
                return "<BigDecimal bits=" + bits + " scale=" + bd.scale() + ">";
            }
            return number;
        }
        // Volatile read on exact-class JDK atomics is lock-free and immutable once boxed.
        if (cls == AtomicInteger.class) {
            return Integer.valueOf(((AtomicInteger) number).get());
        }
        if (cls == AtomicLong.class) {
            return Long.valueOf(((AtomicLong) number).get());
        }
        // In breakpoint snapshot mode, never invoke arbitrary subclass methods (may lock or run user code).
        return "<" + identityTag(number) + ">";
    }

    private static boolean isLockFreeCollection(Object value) {
        String name = value.getClass().getName();
        return name.equals("java.util.ArrayList")
            || name.equals("java.util.LinkedList")
            || name.equals("java.util.ArrayDeque")
            || name.equals("java.util.HashSet")
            || name.equals("java.util.LinkedHashSet")
            || name.equals("java.util.TreeSet")
            || name.equals("java.util.Arrays$ArrayList")
            || name.equals("java.util.Collections$EmptyList")
            || name.equals("java.util.Collections$EmptySet")
            || name.equals("java.util.Collections$SingletonList")
            || name.equals("java.util.Collections$SingletonSet")
            || name.equals("kotlin.collections.EmptyList")
            || name.equals("kotlin.collections.EmptySet")
            || name.equals("kotlin.collections.ArrayDeque");
    }

    private static boolean isLockFreeMap(Object value) {
        String name = value.getClass().getName();
        return name.equals("java.util.HashMap")
            || name.equals("java.util.LinkedHashMap")
            || name.equals("java.util.TreeMap")
            || name.equals("java.util.IdentityHashMap")
            || name.equals("java.util.Collections$EmptyMap")
            || name.equals("java.util.Collections$SingletonMap")
            || name.equals("kotlin.collections.EmptyMap");
    }

    private static String truncateString(String value, State state) {
        String result = value;
        if (result.length() > MAX_STRING_LENGTH) {
            state.markTruncated();
            result = result.substring(0, MAX_STRING_LENGTH) + "...<truncated len=" + value.length() + ">";
        }
        if (state.budget != null) {
            int remaining = MAX_SNAPSHOT_CHARS - state.budget.charCount;
            if (remaining <= 0) {
                state.markTruncated();
                return "<truncated: snapshot budget exceeded>";
            }
            if (result.length() > remaining) {
                state.markTruncated();
                state.budget.charCount = MAX_SNAPSHOT_CHARS;
                return result.substring(0, remaining) + "...<truncated: snapshot budget exceeded>";
            }
            state.budget.charCount += result.length();
        }
        return result;
    }

    private static boolean isSummaryOnlyType(Object value) {
        if (value instanceof ClassLoader || value instanceof Thread) {
            return true;
        }
        Class<?> cls = value.getClass();
        for (String name : SUMMARY_ONLY_PREFIXES) {
            if (extendsClass(cls, name) || implementsInterface(cls, name)) {
                return true;
            }
        }
        return false;
    }

    private static String summarizeHeavyObject(Object value) {
        if (value instanceof Thread) {
            Thread t = (Thread) value;
            return "<Thread name=" + t.getName() + " state=" + t.getState() + ">";
        }
        return "<" + identityTag(value) + ">";
    }

    private static boolean isSafeToStringType(Object value) {
        String name = value.getClass().getName();
        return name.equals("java.io.File")
            || name.equals("java.util.UUID")
            || name.equals("java.util.Date")
            || name.equals("java.math.BigDecimal")
            || name.equals("java.math.BigInteger")
            || name.equals("java.net.URI")
            || name.equals("java.net.URL")
            || name.equals("android.net.Uri")
            || name.startsWith("android.net.Uri$")
            || name.equals("android.graphics.Rect")
            || name.equals("android.graphics.Point");
    }

    private static boolean extendsClass(Class<?> cls, String targetName) {
        Class<?> current = cls;
        while (current != null) {
            if (current.getName().equals(targetName)) {
                return true;
            }
            current = current.getSuperclass();
        }
        return false;
    }

    private static boolean implementsInterface(Class<?> cls, String targetInterfaceName) {
        return findInterface(cls, targetInterfaceName) != null;
    }

    private static Class<?> findInterface(Class<?> cls, String targetInterfaceName) {
        Class<?> current = cls;
        while (current != null) {
            for (Class<?> iface : current.getInterfaces()) {
                if (iface.getName().equals(targetInterfaceName)) {
                    return iface;
                }
                Class<?> nested = findInterface(iface, targetInterfaceName);
                if (nested != null) {
                    return nested;
                }
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private static Method findNoArgMethod(Class<?> startClass, String name) {
        Class<?> current = startClass;
        while (current != null) {
            try {
                return current.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignore) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static String identityTag(Object value) {
        return value.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(value));
    }

    private static final class State {
        final int maxDepth;
        final boolean deepCopyJsonContainers;
        final SnapshotBudget budget;
        final IdentityHashMap<Object, Boolean> activeStack = new IdentityHashMap<>();
        int nodeCount;
        boolean truncated;

        State(int maxDepth, boolean deepCopyJsonContainers, SnapshotBudget budget) {
            this.maxDepth = maxDepth;
            this.deepCopyJsonContainers = deepCopyJsonContainers;
            this.budget = budget;
        }

        void markTruncated() {
            truncated = true;
            if (budget != null) {
                budget.truncated = true;
            }
        }

        boolean isCharBudgetExhausted() {
            return budget != null && budget.charCount >= MAX_SNAPSHOT_CHARS;
        }

        void chargeScalar(int chars) {
            if (budget == null || chars <= 0) {
                return;
            }
            int next = budget.charCount + chars;
            if (next >= MAX_SNAPSHOT_CHARS) {
                budget.charCount = MAX_SNAPSHOT_CHARS;
                markTruncated();
            } else {
                budget.charCount = next;
            }
        }

        boolean consumeNode() {
            if (budget != null) {
                budget.nodeCount++;
                if (budget.nodeCount <= MAX_SERIALIZED_NODES) {
                    return true;
                }
                markTruncated();
                return false;
            }
            nodeCount++;
            if (nodeCount <= MAX_SERIALIZED_NODES) {
                return true;
            }
            truncated = true;
            return false;
        }
    }
}
