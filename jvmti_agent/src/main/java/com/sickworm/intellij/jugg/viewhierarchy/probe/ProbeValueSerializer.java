package com.sickworm.intellij.jugg.viewhierarchy.probe;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.Reference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Map;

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

    public static int clampDepth(int requestedDepth) {
        return Math.max(MIN_DEPTH, Math.min(MAX_DEPTH, requestedDepth));
    }

    public static SerializationResult serialize(Object value, int requestedDepth) {
        int maxDepth = clampDepth(requestedDepth);
        State state = new State(maxDepth);
        String typeName = value == null ? "null" : value.getClass().getName();
        Object jsonValue = serializeNode(value, 0, state);
        return new SerializationResult(jsonValue, typeName, state.truncated);
    }

    private static Object serializeNode(Object value, int depth, State state) {
        if (value == null) {
            return JSONObject.NULL;
        }
        if (value instanceof JSONObject || value instanceof JSONArray) {
            return value;
        }
        if (value instanceof Boolean) {
            return value;
        }
        if (value instanceof Number) {
            return safeNumber((Number) value);
        }
        if (value instanceof Character) {
            return String.valueOf(value);
        }
        if (value instanceof CharSequence) {
            return truncateString(value.toString(), state);
        }
        if (value instanceof Enum<?>) {
            return ((Enum<?>) value).name();
        }
        if (value instanceof Class<?>) {
            return ((Class<?>) value).getName();
        }

        if (!state.consumeNode()) {
            return "<truncated: node budget exceeded (" + value.getClass().getSimpleName() + ")>";
        }

        if (value instanceof byte[]) {
            return "<byte[" + ((byte[]) value).length + "]>";
        }
        if (isSummaryOnlyType(value)) {
            return summarizeHeavyObject(value);
        }

        if (state.activeStack.containsKey(value)) {
            return "<circular ref: " + identityTag(value) + ">";
        }
        state.activeStack.put(value, Boolean.TRUE);
        try {
            Object unwrapped = trySerializeWrapper(value, depth, state);
            if (unwrapped != null) {
                return unwrapped;
            }
            if (value instanceof Map<?, ?>) {
                return serializeMap((Map<?, ?>) value, depth, state);
            }
            if (value instanceof Collection<?>) {
                return serializeCollection((Collection<?>) value, depth, state);
            }
            if (value.getClass().isArray()) {
                return serializeArray(value, depth, state);
            }
            if (isSafeToStringType(value)) {
                return truncateString(String.valueOf(value), state);
            }
            if (depth >= state.maxDepth) {
                state.truncated = true;
                return "<" + identityTag(value) + " (maxDepth=" + state.maxDepth + ")>";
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

    private static JSONObject serializeMap(Map<?, ?> map, int depth, State state) {
        JSONObject out = new JSONObject();
        int count = 0;
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (count >= MAX_COLLECTION_ITEMS) {
                state.truncated = true;
                try {
                    out.put("_truncated", "Map size=" + map.size() + ", showing first " + MAX_COLLECTION_ITEMS);
                } catch (JSONException ignore) {
                }
                break;
            }
            String key = entry.getKey() == null ? "null" : truncateString(String.valueOf(entry.getKey()), state);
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
            if (count >= MAX_COLLECTION_ITEMS) {
                state.truncated = true;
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
            Object item = Array.get(array, i);
            out.put(depth >= state.maxDepth
                ? summarizeAtDepthLimit(item, state)
                : serializeNode(item, depth + 1, state));
        }
        if (len > MAX_COLLECTION_ITEMS) {
            state.truncated = true;
            out.put("<truncated: array length=" + len + ">");
        }
        return out;
    }

    private static JSONObject serializeObjectFields(Object target, int depth, State state) {
        JSONObject out = new JSONObject();
        try {
            out.put("_type", target.getClass().getName());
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
                if (fieldCount >= MAX_OBJECT_FIELDS) {
                    state.truncated = true;
                    try {
                        out.put("_truncated", "fields capped at " + MAX_OBJECT_FIELDS);
                    } catch (JSONException ignore) {
                    }
                    return out;
                }
                String key = out.has(field.getName())
                    ? current.getSimpleName() + "." + field.getName()
                    : field.getName();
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
            return JSONObject.NULL;
        }
        if (value instanceof Boolean || value instanceof Number || value instanceof Enum<?>
            || value instanceof Character || value instanceof Class<?>) {
            return serializeNode(value, state.maxDepth, state);
        }
        if (value instanceof CharSequence) {
            return truncateString(value.toString(), state);
        }
        state.truncated = true;
        if (value instanceof Collection<?>) {
            return "<" + value.getClass().getSimpleName() + " size=" + ((Collection<?>) value).size() + ">";
        }
        if (value instanceof Map<?, ?>) {
            return "<" + value.getClass().getSimpleName() + " size=" + ((Map<?, ?>) value).size() + ">";
        }
        if (value.getClass().isArray()) {
            return "<" + value.getClass().getComponentType().getSimpleName() + "[" + Array.getLength(value) + "]>";
        }
        return "<" + identityTag(value) + ">";
    }

    private static Object safeNumber(Number number) {
        if (number instanceof Double) {
            double d = (Double) number;
            return (Double.isNaN(d) || Double.isInfinite(d)) ? String.valueOf(d) : number;
        }
        if (number instanceof Float) {
            float f = (Float) number;
            return (Float.isNaN(f) || Float.isInfinite(f)) ? String.valueOf(f) : number;
        }
        return number;
    }

    private static String truncateString(String value, State state) {
        if (value.length() <= MAX_STRING_LENGTH) {
            return value;
        }
        state.truncated = true;
        return value.substring(0, MAX_STRING_LENGTH) + "...<truncated len=" + value.length() + ">";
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
        final IdentityHashMap<Object, Boolean> activeStack = new IdentityHashMap<>();
        int nodeCount;
        boolean truncated;

        State(int maxDepth) {
            this.maxDepth = maxDepth;
        }

        boolean consumeNode() {
            nodeCount++;
            if (nodeCount <= MAX_SERIALIZED_NODES) {
                return true;
            }
            truncated = true;
            return false;
        }
    }
}
