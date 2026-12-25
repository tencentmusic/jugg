package com.sickworm.intellij.jugg.viewhierarchy.probe;

import com.sickworm.intellij.jugg.hotfix.LogUtils;

/**
 * App-ClassLoader JNI bridge for on-demand JVMTI breakpoint probes.
 * Lives under viewhierarchy.probe so buildAgentBundle excludes it from jugg-instruments.jar
 * and packages it strictly in jugg-runtime.jar.
 */
public final class JvmtiProbeBridge {

    private static final String TAG = "Jugg#JvmtiProbeBridge";

    public static final IProbeNativeBackend INSTANCE = new NativeBackend();

    private static volatile boolean sNativeReady;
    private static volatile IProbeEventListener sListener;
    private static final ThreadLocal<Integer> sInternalDepth = new ThreadLocal<>();
    private static final ThreadLocal<Integer> sNativeInternalDepth = new ThreadLocal<>();

    /**
     * Native JVMTI probe operations implemented by probe_manager.cc.
     */
    public interface IProbeNativeBackend {
        boolean isNativeReady();

        String[] installMethodProbe(
            String probeId,
            String classSignature,
            String methodName,
            String methodDesc,
            String[] varFilter,
            int maxHits
        );

        String[] installLineProbe(
            String probeId,
            String sourceFile,
            String packagePrefix,
            int lineNumber,
            String[] varFilter,
            int maxHits
        );

        /** Returns "OK" on success or "ERROR\t<detail>" if ClearBreakpoint/event reconcile failed. */
        String removeProbe(String probeId);

        /** Returns "OK" on success or "ERROR\t<detail>" if ClearBreakpoint/event reconcile failed. */
        String removeAllProbes();
    }

    /**
     * Listener receiving asynchronous JVMTI breakpoint hit, activation, and failure events.
     */
    public interface IProbeEventListener {
        void onBreakpointHit(
            String probeId,
            String className,
            String methodName,
            String methodDesc,
            String sourceFile,
            int lineNumber,
            Object selfObj,
            String[] varNames,
            Object[] varValues,
            int droppedLocalCount
        );

        void onProbeActivated(String probeId, String[] resolvedLocations);

        void onProbeFailed(String probeId, String errorMessage);
    }

    private JvmtiProbeBridge() {
    }

    public static void setListener(IProbeEventListener listener) {
        sListener = listener;
    }

    /** Marks the current thread as inside internal probe management/callback code to suppress re-entrant hits. */
    public static void enterInternalOperation() {
        // Enter native suppression BEFORE touching ThreadLocal so breakpoints on ThreadLocal.get/set
        // cannot consume native hit_count.
        boolean enteredNative = sNativeReady;
        if (enteredNative) {
            nativeEnterInternalOperation();
        }
        if (enteredNative) {
            Integer nativeDepth = sNativeInternalDepth.get();
            sNativeInternalDepth.set(nativeDepth == null ? 1 : nativeDepth + 1);
        }
        Integer depth = sInternalDepth.get();
        sInternalDepth.set(depth == null ? 1 : depth + 1);
    }

    /** Balances a prior {@link #enterInternalOperation()} call. */
    public static void exitInternalOperation() {
        Integer depth = sInternalDepth.get();
        if (depth == null || depth <= 1) {
            sInternalDepth.remove();
        } else {
            sInternalDepth.set(depth - 1);
        }
        boolean exitNative = false;
        Integer nativeDepth = sNativeInternalDepth.get();
        if (nativeDepth != null && nativeDepth > 0) {
            if (nativeDepth <= 1) {
                sNativeInternalDepth.remove();
            } else {
                sNativeInternalDepth.set(nativeDepth - 1);
            }
            exitNative = sNativeReady;
        }
        // Exit native suppression LAST so ThreadLocal cleanup stays suppressed.
        if (exitNative) {
            nativeExitInternalOperation();
        }
    }

    /** Returns true when the current thread is inside an internal probe operation. */
    public static boolean isInInternalOperation() {
        Integer depth = sInternalDepth.get();
        return depth != null && depth > 0;
    }

    /** Called by probe_manager.cc after RegisterNatives completes. */
    public static void markNativeReady() {
        sNativeReady = true;
    }

    /** Called by probe_manager.cc from JVMTI OnBreakpoint callback. */
    public static void onBreakpointHit(
        String probeId,
        String className,
        String methodName,
        String methodDesc,
        String sourceFile,
        int lineNumber,
        Object selfObj,
        String[] varNames,
        Object[] varValues,
        int droppedLocalCount
    ) {
        if (isInInternalOperation()) {
            return;
        }
        IProbeEventListener listener = sListener;
        if (listener == null) {
            return;
        }
        enterInternalOperation();
        try {
            listener.onBreakpointHit(
                probeId,
                className,
                methodName,
                methodDesc,
                sourceFile,
                lineNumber,
                selfObj,
                varNames,
                varValues,
                droppedLocalCount
            );
        } catch (Throwable t) {
            LogUtils.w(TAG, "onBreakpointHit listener failed: " + t);
        } finally {
            exitInternalOperation();
        }
    }

    /** Called by probe_manager.cc from JVMTI OnClassPrepare callback. */
    public static void onProbeActivated(String probeId, String[] resolvedLocations) {
        IProbeEventListener listener = sListener;
        if (listener == null) {
            return;
        }
        enterInternalOperation();
        try {
            listener.onProbeActivated(probeId, resolvedLocations);
        } catch (Throwable t) {
            LogUtils.w(TAG, "onProbeActivated listener failed: " + t);
        } finally {
            exitInternalOperation();
        }
    }

    /** Called by probe_manager.cc when deferred CLASS_PREPARE resolution or mounting fails. */
    public static void onProbeFailed(String probeId, String errorMessage) {
        IProbeEventListener listener = sListener;
        if (listener == null) {
            return;
        }
        enterInternalOperation();
        try {
            listener.onProbeFailed(probeId, errorMessage);
        } catch (Throwable t) {
            LogUtils.w(TAG, "onProbeFailed listener failed: " + t);
        } finally {
            exitInternalOperation();
        }
    }

    private static final class NativeBackend implements IProbeNativeBackend {
        NativeBackend() {
        }

        @Override
        public boolean isNativeReady() {
            return sNativeReady;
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
            return nativeInstallMethodProbe(probeId, classSignature, methodName, methodDesc, varFilter, maxHits);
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
            return nativeInstallLineProbe(probeId, sourceFile, packagePrefix, lineNumber, varFilter, maxHits);
        }

        @Override
        public String removeProbe(String probeId) {
            return nativeRemoveProbe(probeId);
        }

        @Override
        public String removeAllProbes() {
            return nativeRemoveAllProbes();
        }
    }

    private static native String[] nativeInstallMethodProbe(
        String probeId,
        String classSignature,
        String methodName,
        String methodDesc,
        String[] varFilter,
        int maxHits
    );

    private static native String[] nativeInstallLineProbe(
        String probeId,
        String sourceFile,
        String packagePrefix,
        int lineNumber,
        String[] varFilter,
        int maxHits
    );

    private static native String nativeRemoveProbe(String probeId);

    private static native String nativeRemoveAllProbes();

    private static native void nativeEnterInternalOperation();

    private static native void nativeExitInternalOperation();
}
