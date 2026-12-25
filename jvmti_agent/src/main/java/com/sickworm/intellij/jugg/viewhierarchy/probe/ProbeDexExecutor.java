package com.sickworm.intellij.jugg.viewhierarchy.probe;

import android.app.Application;
import android.content.Context;
import android.os.Build;

import com.sickworm.intellij.jugg.viewhierarchy.DragonflyHierarchySource;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Base64;

import dalvik.system.InMemoryDexClassLoader;

/**
 * Loads one single-DEX probe into an ephemeral InMemoryDexClassLoader and executes it safely.
 */
public final class ProbeDexExecutor {

    public static final int MAX_DEX_BYTES = 1024 * 1024;
    private static final int MAX_STACK_TRACE_CHARS = 4000;

    private ProbeDexExecutor() {
    }

    public static final class ExecutionResult {
        public final boolean ok;
        public final Object jsonValue;
        public final String resultType;
        public final boolean truncated;
        public final long execMs;
        public final boolean mutated;
        public final String errorMessage;
        public final String errorType;
        public final String stackTrace;

        private ExecutionResult(
            boolean ok,
            Object jsonValue,
            String resultType,
            boolean truncated,
            long execMs,
            boolean mutated,
            String errorMessage,
            String errorType,
            String stackTrace
        ) {
            this.ok = ok;
            this.jsonValue = jsonValue;
            this.resultType = resultType;
            this.truncated = truncated;
            this.execMs = execMs;
            this.mutated = mutated;
            this.errorMessage = errorMessage;
            this.errorType = errorType;
            this.stackTrace = stackTrace;
        }

        static ExecutionResult success(
            ProbeValueSerializer.SerializationResult serialized,
            long execMs,
            boolean mutated
        ) {
            return new ExecutionResult(
                true,
                serialized.jsonValue,
                serialized.typeName,
                serialized.truncated,
                execMs,
                mutated,
                null,
                null,
                null
            );
        }

        static ExecutionResult failure(Throwable throwable, long execMs, boolean mutated) {
            String message = throwable.getMessage();
            String safeMessage = message == null || message.isEmpty()
                ? throwable.getClass().getSimpleName()
                : throwable.getClass().getSimpleName() + ": " + message;
            return new ExecutionResult(
                false,
                null,
                null,
                false,
                execMs,
                mutated,
                safeMessage,
                throwable.getClass().getName(),
                formatStackTrace(throwable)
            );
        }
    }

    /** Decodes Base64 payload on API 26+ (or JVM tests) so ViewHierarchyServer avoids API 26 verifier references. */
    public static byte[] decodeBase64(String dexBase64) {
        return Base64.getMimeDecoder().decode(dexBase64);
    }

    public static ExecutionResult executeDex(
        Context appContext,
        DragonflyHierarchySource hierarchySource,
        byte[] dexBytes,
        String className,
        boolean allowWrite,
        int maxDepth
    ) {
        if (dexBytes == null || dexBytes.length < 4) {
            return ExecutionResult.failure(new IllegalArgumentException("Empty or invalid DEX payload."), 0L, false);
        }
        if (dexBytes.length > MAX_DEX_BYTES) {
            return ExecutionResult.failure(
                new IllegalArgumentException("DEX payload exceeds limit (" + MAX_DEX_BYTES + " bytes)."),
                0L,
                false
            );
        }
        if (dexBytes[0] != 'd' || dexBytes[1] != 'e' || dexBytes[2] != 'x' || dexBytes[3] != '\n') {
            return ExecutionResult.failure(new IllegalArgumentException("Invalid DEX magic header."), 0L, false);
        }
        if (className == null || className.trim().isEmpty()) {
            return ExecutionResult.failure(new IllegalArgumentException("Probe className is required."), 0L, false);
        }
        if (Build.VERSION.SDK_INT > 0 && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return ExecutionResult.failure(
                new UnsupportedOperationException("exec_dex requires Android 8.0+ (API 26) for InMemoryDexClassLoader."),
                0L,
                false
            );
        }

        ClassLoader parentLoader = appContext.getClassLoader();
        long startNanos = System.nanoTime();
        try {
            InMemoryDexClassLoader loader = new InMemoryDexClassLoader(ByteBuffer.wrap(dexBytes), parentLoader);
            Class<?> probeClass = loader.loadClass(className);
            if (!JuggProbeEntry.class.isAssignableFrom(probeClass)) {
                return ExecutionResult.failure(
                    new IllegalArgumentException("Probe class does not implement JuggProbeEntry: " + className),
                    elapsedMs(startNanos),
                    false
                );
            }
            Constructor<?> ctor = probeClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            JuggProbeEntry entry = (JuggProbeEntry) ctor.newInstance();
            ProbeContext ctx = new ProbeContext(resolveApplication(appContext), hierarchySource, allowWrite);
            return executeEntry(entry, ctx, maxDepth);
        } catch (Throwable t) {
            return ExecutionResult.failure(t, elapsedMs(startNanos), false);
        }
    }

    static ExecutionResult executeEntry(JuggProbeEntry entry, ProbeContext ctx, int maxDepth) {
        long startNanos = System.nanoTime();
        try {
            Object rawResult = entry.run(ctx);
            ProbeValueSerializer.SerializationResult serialized =
                ProbeValueSerializer.serialize(rawResult, maxDepth);
            return ExecutionResult.success(serialized, elapsedMs(startNanos), ctx.isMutated());
        } catch (Throwable t) {
            return ExecutionResult.failure(t, elapsedMs(startNanos), ctx.isMutated());
        }
    }

    private static Application resolveApplication(Context context) {
        if (context instanceof Application) {
            return (Application) context;
        }
        Context appContext = context == null ? null : context.getApplicationContext();
        if (appContext instanceof Application) {
            return (Application) appContext;
        }
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThreadClass.getDeclaredMethod("currentApplication");
            currentApplication.setAccessible(true);
            Object app = currentApplication.invoke(null);
            return app instanceof Application ? (Application) app : null;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static String formatStackTrace(Throwable throwable) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        throwable.printStackTrace(pw);
        pw.flush();
        String full = sw.toString();
        if (full.length() <= MAX_STACK_TRACE_CHARS) {
            return full;
        }
        return full.substring(0, MAX_STACK_TRACE_CHARS) + "\n...<truncated>";
    }
}
