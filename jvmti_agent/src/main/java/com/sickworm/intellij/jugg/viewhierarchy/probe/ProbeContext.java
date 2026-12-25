package com.sickworm.intellij.jugg.viewhierarchy.probe;

import android.app.Activity;
import android.app.Application;
import android.view.View;

import com.sickworm.intellij.jugg.viewhierarchy.DragonflyHierarchySource;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Slim runtime context injected into Jugg probe snippets for heap inspection and controlled state mutation.
 */
public final class ProbeContext {

    private static final String DEFAULT_VM_KEY_PREFIX =
        "androidx.lifecycle.ViewModelProvider.DefaultKey:";

    private static final Map<Class<?>, Class<?>> PRIMITIVE_TO_WRAPPER = createPrimitiveMap();

    private final Application app;
    private final DragonflyHierarchySource hierarchySource;
    private final boolean allowWrite;
    private final Object self;
    private final Map<String, Object> locals;
    private final String hitLocation;
    private volatile boolean mutated;

    public ProbeContext(
        Application app,
        DragonflyHierarchySource hierarchySource,
        boolean allowWrite
    ) {
        this(app, hierarchySource, allowWrite, null, null, null);
    }

    public ProbeContext(
        Application app,
        DragonflyHierarchySource hierarchySource,
        boolean allowWrite,
        Object self,
        Map<String, Object> locals,
        String hitLocation
    ) {
        this.app = app;
        this.hierarchySource = hierarchySource;
        this.allowWrite = allowWrite;
        this.self = self;
        this.locals = locals == null || locals.isEmpty()
            ? Collections.emptyMap()
            : Collections.unmodifiableMap(new LinkedHashMap<>(locals));
        this.hitLocation = hitLocation;
    }

    /** Current Application instance. */
    public Application getApp() {
        return app;
    }

    /** Target method receiver (`this`) for non-static breakpoint hits, or null in static/immediate mode. */
    public Object getSelf() {
        return self;
    }

    /** Unmodifiable map of captured in-scope local variables and parameters at a breakpoint hit. */
    public Map<String, Object> getLocals() {
        return locals;
    }

    /** Returns one captured local variable/parameter by name, or null when absent. */
    public Object local(String name) {
        return name == null ? null : locals.get(name);
    }

    /** Formatted breakpoint hit location including full JVM method signature, or null in immediate mode. */
    public String getHitLocation() {
        return hitLocation;
    }

    /** Top resumed Activity, falling back to the top active Activity when available. */
    public Activity getTopActivity() {
        return hierarchySource == null ? null : hierarchySource.getTopActivityBestEffort();
    }

    /**
     * Collects ViewModels bound to the top Activity and its active Fragments.
     * Shortens default ViewModelProvider keys to simple class names when unambiguous.
     */
    public Map<String, Object> viewModels() {
        Map<String, Object> collected = new LinkedHashMap<>();
        Activity activity = getTopActivity();
        if (activity == null) {
            return collected;
        }
        IdentityHashMap<Object, Boolean> visitedOwners = new IdentityHashMap<>();
        collectViewModelsFromOwner(activity, activity.getClass().getSimpleName(), collected, visitedOwners);
        for (Object fragment : collectActiveFragments(activity)) {
            collectViewModelsFromOwner(fragment, fragment.getClass().getSimpleName(), collected, visitedOwners);
        }
        return collected;
    }

    /** Root Views currently attached to windows, top window first. */
    public List<View> rootViews() {
        if (hierarchySource == null) {
            return Collections.emptyList();
        }
        return new ArrayList<>(hierarchySource.getFallbackRootViews());
    }

    /**
     * Reads a field (including private/inherited fields). Pass a Class<?> as target for static fields.
     */
    public Object field(Object target, String name) throws ReflectiveOperationException {
        if (target == null) {
            throw new IllegalArgumentException("field() target must not be null");
        }
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("field() name must not be empty");
        }
        boolean isStaticTarget = target instanceof Class<?>;
        Class<?> startClass = isStaticTarget ? (Class<?>) target : target.getClass();
        Field found = findField(startClass, name, isStaticTarget);
        if (found == null) {
            throw new NoSuchFieldException("Field '" + name + "' not found on " + startClass.getName());
        }
        found.setAccessible(true);
        return found.get(isStaticTarget || Modifier.isStatic(found.getModifiers()) ? null : target);
    }

    /**
     * Mutates a field when allowWrite is enabled. Pass a Class<?> as target for static fields.
     */
    public void setField(Object target, String name, Object value) throws ReflectiveOperationException {
        if (!allowWrite) {
            throw new IllegalStateException(
                "setField() is blocked because allowWrite is false. Re-run with --allow-write to mutate runtime state."
            );
        }
        if (target == null) {
            throw new IllegalArgumentException("setField() target must not be null");
        }
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("setField() name must not be empty");
        }
        boolean isStaticTarget = target instanceof Class<?>;
        Class<?> startClass = isStaticTarget ? (Class<?>) target : target.getClass();
        Field found = findField(startClass, name, isStaticTarget);
        if (found == null) {
            throw new NoSuchFieldException("Field '" + name + "' not found on " + startClass.getName());
        }
        found.setAccessible(true);
        found.set(isStaticTarget || Modifier.isStatic(found.getModifiers()) ? null : target, value);
        mutated = true;
    }

    /**
     * Invokes a method (including private/inherited methods). Pass a Class<?> as target for static methods.
     */
    public Object call(Object target, String name, Object... args) throws Throwable {
        if (target == null) {
            throw new IllegalArgumentException("call() target must not be null");
        }
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("call() name must not be empty");
        }
        Object[] actualArgs = args == null ? new Object[0] : args;
        boolean isStaticTarget = target instanceof Class<?>;
        Class<?> startClass = isStaticTarget ? (Class<?>) target : target.getClass();
        Method method = findMethod(startClass, name, actualArgs, isStaticTarget);
        if (method == null) {
            throw new NoSuchMethodException(
                "Method '" + name + "' with " + actualArgs.length + " compatible arg(s) not found on "
                    + startClass.getName()
            );
        }
        method.setAccessible(true);
        try {
            Object receiver = isStaticTarget || Modifier.isStatic(method.getModifiers()) ? null : target;
            return method.invoke(receiver, actualArgs);
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }

    boolean isMutated() {
        return mutated;
    }

    private static Field findField(Class<?> startClass, String name, boolean staticOnly) {
        Class<?> current = startClass;
        while (current != null) {
            try {
                Field candidate = current.getDeclaredField(name);
                if (!staticOnly || Modifier.isStatic(candidate.getModifiers())) {
                    return candidate;
                }
            } catch (NoSuchFieldException ignore) {
                // Walk superclass chain.
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private static Method findMethod(Class<?> startClass, String name, Object[] args, boolean staticOnly) {
        Class<?> current = startClass;
        while (current != null) {
            Method match = matchDeclaredMethod(current.getDeclaredMethods(), name, args, staticOnly);
            if (match != null) {
                return match;
            }
            for (Class<?> iface : current.getInterfaces()) {
                Method ifaceMatch = matchDeclaredMethod(iface.getMethods(), name, args, staticOnly);
                if (ifaceMatch != null) {
                    return ifaceMatch;
                }
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private static Method matchDeclaredMethod(Method[] methods, String name, Object[] args, boolean staticOnly) {
        for (Method candidate : methods) {
            if (!candidate.getName().equals(name)) {
                continue;
            }
            if (staticOnly && !Modifier.isStatic(candidate.getModifiers())) {
                continue;
            }
            Class<?>[] paramTypes = candidate.getParameterTypes();
            if (paramTypes.length != args.length) {
                continue;
            }
            if (areArgsCompatible(paramTypes, args)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean areArgsCompatible(Class<?>[] paramTypes, Object[] args) {
        for (int i = 0; i < paramTypes.length; i++) {
            Class<?> expected = paramTypes[i];
            Object arg = args[i];
            if (arg == null) {
                if (expected.isPrimitive()) {
                    return false;
                }
                continue;
            }
            if (expected.isInstance(arg)) {
                continue;
            }
            if (expected.isPrimitive()) {
                Class<?> wrapper = PRIMITIVE_TO_WRAPPER.get(expected);
                if (wrapper != null && wrapper.isInstance(arg)) {
                    continue;
                }
            }
            return false;
        }
        return true;
    }

    private static void collectViewModelsFromOwner(
        Object owner,
        String ownerLabel,
        Map<String, Object> out,
        IdentityHashMap<Object, Boolean> visitedOwners
    ) {
        if (owner == null || visitedOwners.containsKey(owner)) {
            return;
        }
        visitedOwners.put(owner, Boolean.TRUE);
        try {
            Method getStore = findNoArgMethod(owner.getClass(), "getViewModelStore");
            if (getStore == null) {
                return;
            }
            getStore.setAccessible(true);
            Object store = getStore.invoke(owner);
            if (store == null) {
                return;
            }
            Map<?, ?> rawMap = extractViewModelMap(store);
            if (rawMap == null || rawMap.isEmpty()) {
                return;
            }
            for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                Object vm = entry.getValue();
                if (vm == null) {
                    continue;
                }
                String rawKey = entry.getKey() == null ? vm.getClass().getSimpleName() : String.valueOf(entry.getKey());
                String displayKey = shortenViewModelKey(rawKey, vm);
                if (out.containsKey(displayKey)) {
                    displayKey = ownerLabel + ":" + displayKey;
                }
                int suffix = 2;
                String uniqueKey = displayKey;
                while (out.containsKey(uniqueKey)) {
                    uniqueKey = displayKey + "#" + suffix++;
                }
                out.put(uniqueKey, vm);
            }
        } catch (Throwable ignore) {
            // Best-effort collection across Activity/Fragment owners.
        }
    }

    private static Map<?, ?> extractViewModelMap(Object store) {
        Field mapField = findField(store.getClass(), "map", false);
        if (mapField == null) {
            mapField = findField(store.getClass(), "mMap", false);
        }
        if (mapField == null) {
            return null;
        }
        try {
            mapField.setAccessible(true);
            Object value = mapField.get(store);
            return value instanceof Map ? (Map<?, ?>) value : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static String shortenViewModelKey(String rawKey, Object vm) {
        if (rawKey.startsWith(DEFAULT_VM_KEY_PREFIX)) {
            String fullClass = rawKey.substring(DEFAULT_VM_KEY_PREFIX.length());
            int lastDot = fullClass.lastIndexOf('.');
            return lastDot >= 0 && lastDot + 1 < fullClass.length()
                ? fullClass.substring(lastDot + 1)
                : fullClass;
        }
        return rawKey.isEmpty() ? vm.getClass().getSimpleName() : rawKey;
    }

    private static List<Object> collectActiveFragments(Activity activity) {
        List<Object> fragments = new ArrayList<>();
        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        try {
            Method getSupportFm = findNoArgMethod(activity.getClass(), "getSupportFragmentManager");
            if (getSupportFm != null) {
                getSupportFm.setAccessible(true);
                Object fm = getSupportFm.invoke(activity);
                collectFragmentsRecursively(fm, fragments, visited);
            }
        } catch (Throwable ignore) {
            // Non-FragmentActivity or FragmentManager unavailable.
        }
        return fragments;
    }

    private static void collectFragmentsRecursively(
        Object fragmentManager,
        List<Object> out,
        IdentityHashMap<Object, Boolean> visited
    ) {
        if (fragmentManager == null) {
            return;
        }
        try {
            Method getFragments = findNoArgMethod(fragmentManager.getClass(), "getFragments");
            if (getFragments == null) {
                return;
            }
            getFragments.setAccessible(true);
            Object listObj = getFragments.invoke(fragmentManager);
            if (!(listObj instanceof List)) {
                return;
            }
            for (Object fragment : (List<?>) listObj) {
                if (fragment == null || visited.containsKey(fragment)) {
                    continue;
                }
                visited.put(fragment, Boolean.TRUE);
                out.add(fragment);
                try {
                    Method getChildFm = findNoArgMethod(fragment.getClass(), "getChildFragmentManager");
                    if (getChildFm != null) {
                        getChildFm.setAccessible(true);
                        Object childFm = getChildFm.invoke(fragment);
                        collectFragmentsRecursively(childFm, out, visited);
                    }
                } catch (Throwable ignore) {
                    // Detached fragment cannot expose childFragmentManager.
                }
            }
        } catch (Throwable ignore) {
            // Best-effort traversal.
        }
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

    private static Map<Class<?>, Class<?>> createPrimitiveMap() {
        Map<Class<?>, Class<?>> map = new HashMap<>();
        map.put(boolean.class, Boolean.class);
        map.put(byte.class, Byte.class);
        map.put(short.class, Short.class);
        map.put(char.class, Character.class);
        map.put(int.class, Integer.class);
        map.put(long.class, Long.class);
        map.put(float.class, Float.class);
        map.put(double.class, Double.class);
        return map;
    }
}
