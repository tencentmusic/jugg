package com.sickworm.intellij.jugg.viewhierarchy.probe;

import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.os.Process;

import com.sickworm.intellij.jugg.hotfix.LogUtils;
import com.sickworm.intellij.jugg.viewhierarchy.DragonflyHierarchySource;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import dalvik.system.InMemoryDexClassLoader;

/**
 * Manages on-demand JVMTI breakpoint probes, preloaded Mode 3 probe entries,
 * bounded hit capture serialization, and non-blocking poll/list/clear lifecycle.
 *
 * Lock safety: uses a lock-free ConcurrentHashMap + AtomicLong buffer budget so
 * there is NEVER a nested lock hierarchy (at most one per-probe `record.lock` is held).
 */
public final class BreakpointProbeManager implements JvmtiProbeBridge.IProbeEventListener {

    private static final String TAG = "Jugg#BreakpointProbeManager";

    public static final int DEFAULT_MAX_HITS = 20;
    public static final int MIN_MAX_HITS = 1;
    public static final int MAX_MAX_HITS = 200;
    public static final int MAX_REGISTERED_PROBES = 32;
    public static final int MAX_HIT_BYTES = 64 * 1024;
    public static final int MAX_TOTAL_BUFFER_BYTES = 2 * 1024 * 1024;
    public static final String NOT_FOUND_PLACEHOLDER = "<not found at location>";
    private static final int MAX_STACK_TRACE_CHARS = 4000;

    private final Context appContext;
    private final DragonflyHierarchySource hierarchySource;
    private final JvmtiProbeBridge.IProbeNativeBackend backend;
    private final IProbeEntryLoader entryLoader;
    private final String instanceToken;
    private final ConcurrentHashMap<String, ProbeRecord> probes = new ConcurrentHashMap<>();
    private final AtomicInteger idSequence = new AtomicInteger(1);
    private final AtomicLong totalBufferedBytes = new AtomicLong(0L);
    private volatile boolean processMutated;

    /**
     * Loads a compiled Mode 3 JuggProbeEntry once at probe install time.
     */
    public interface IProbeEntryLoader {
        JuggProbeEntry load(Context appContext, byte[] dexBytes, String className) throws Exception;
    }

    /**
     * Structured outcome returned to ViewHierarchyServer for probe_* actions.
     */
    public static final class ActionOutcome {
        public final boolean ok;
        public final String errorMessage;
        public final JSONObject data;

        private ActionOutcome(boolean ok, String errorMessage, JSONObject data) {
            this.ok = ok;
            this.errorMessage = errorMessage;
            this.data = data;
        }

        static ActionOutcome success(JSONObject data) {
            return new ActionOutcome(true, null, data);
        }

        static ActionOutcome failure(String errorMessage, JSONObject data) {
            return new ActionOutcome(false, errorMessage, data);
        }
    }

    private static final class InMemoryProbeEntryLoader implements IProbeEntryLoader {
        InMemoryProbeEntryLoader() {
        }

        @Override
        public JuggProbeEntry load(Context appContext, byte[] dexBytes, String className) throws Exception {
            if (Build.VERSION.SDK_INT > 0 && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                throw new UnsupportedOperationException(
                    "Breakpoint custom code probes require Android 8.0+ (API 26) for InMemoryDexClassLoader."
                );
            }
            ClassLoader parentLoader = appContext != null
                ? appContext.getClassLoader()
                : BreakpointProbeManager.class.getClassLoader();
            InMemoryDexClassLoader loader = new InMemoryDexClassLoader(ByteBuffer.wrap(dexBytes), parentLoader);
            Class<?> probeClass = loader.loadClass(className);
            if (!JuggProbeEntry.class.isAssignableFrom(probeClass)) {
                throw new IllegalArgumentException("Probe class does not implement JuggProbeEntry: " + className);
            }
            Constructor<?> ctor = probeClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            return (JuggProbeEntry) ctor.newInstance();
        }
    }

    private static final class ProbeRecord {
        final String probeId;
        final int sequence;
        final String at;
        final String mode;
        final List<String> requestedVars;
        final int maxHits;
        final int maxDepth;
        final boolean allowWrite;
        final long createdAtMs;
        final Object lock = new Object();
        final List<String> resolvedLocations = new ArrayList<>();
        final List<JSONObject> hits = new ArrayList<>();
        String status;
        String error;
        long lastHitAtMs;
        long bufferedBytes;
        boolean memoryBudgetExceeded;
        boolean removed;
        volatile JuggProbeEntry compiledEntry;

        ProbeRecord(
            String probeId,
            int sequence,
            String at,
            String mode,
            List<String> requestedVars,
            int maxHits,
            int maxDepth,
            boolean allowWrite,
            long createdAtMs,
            JuggProbeEntry compiledEntry
        ) {
            this.probeId = probeId;
            this.sequence = sequence;
            this.at = at;
            this.mode = mode;
            this.requestedVars = requestedVars;
            this.maxHits = maxHits;
            this.maxDepth = maxDepth;
            this.allowWrite = allowWrite;
            this.createdAtMs = createdAtMs;
            this.status = "pending";
            this.compiledEntry = compiledEntry;
        }
    }

    private static final class RecordSnapshot {
        final String status;
        final String error;
        final int hitCount;
        final long lastHitAtMs;
        final boolean memoryBudgetExceeded;
        final List<String> resolvedLocations;
        final List<JSONObject> hits;

        RecordSnapshot(
            String status,
            String error,
            int hitCount,
            long lastHitAtMs,
            boolean memoryBudgetExceeded,
            List<String> resolvedLocations,
            List<JSONObject> hits
        ) {
            this.status = status;
            this.error = error;
            this.hitCount = hitCount;
            this.lastHitAtMs = lastHitAtMs;
            this.memoryBudgetExceeded = memoryBudgetExceeded;
            this.resolvedLocations = resolvedLocations;
            this.hits = hits;
        }
    }

    private static final class SequenceComparator implements Comparator<ProbeRecord> {
        SequenceComparator() {
        }

        @Override
        public int compare(ProbeRecord a, ProbeRecord b) {
            return Integer.compare(a.sequence, b.sequence);
        }
    }

    private static final Comparator<ProbeRecord> SEQUENCE_ORDER = new SequenceComparator();

    public BreakpointProbeManager(Context appContext, DragonflyHierarchySource hierarchySource) {
        this(appContext, hierarchySource, JvmtiProbeBridge.INSTANCE, new InMemoryProbeEntryLoader());
    }

    BreakpointProbeManager(
        Context appContext,
        DragonflyHierarchySource hierarchySource,
        JvmtiProbeBridge.IProbeNativeBackend backend,
        IProbeEntryLoader entryLoader
    ) {
        this.appContext = appContext;
        this.hierarchySource = hierarchySource;
        this.backend = backend;
        this.entryLoader = entryLoader;
        this.instanceToken = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
    }

    /** Registers this manager as the active JVMTI probe event listener for the running server. */
    public void attachBridge() {
        JvmtiProbeBridge.setListener(this);
    }

    public boolean isProcessMutated() {
        return processMutated;
    }

    public void markProcessMutated() {
        processMutated = true;
    }

    public ActionOutcome getStatus() {
        JvmtiProbeBridge.enterInternalOperation();
        try {
            int activeCount = 0;
            int pendingCount = 0;
            List<ProbeRecord> snapshot = new ArrayList<>(probes.values());
            for (ProbeRecord record : snapshot) {
                String st;
                synchronized (record.lock) {
                    st = record.status;
                }
                if ("active".equals(st)) {
                    activeCount++;
                } else if ("pending".equals(st)) {
                    pendingCount++;
                }
            }
            JSONObject data = new JSONObject();
            data.put("jvmtiReady", backend.isNativeReady());
            data.put("abi", resolveProcessAbi());
            data.put("pid", resolvePid());
            String pkg = resolvePackageName();
            if (pkg != null && !pkg.isEmpty()) {
                data.put("packageName", pkg);
            }
            data.put("activeProbes", activeCount);
            data.put("pendingProbes", pendingCount);
            data.put("totalProbes", snapshot.size());
            data.put("processMutated", processMutated);
            return ActionOutcome.success(data);
        } catch (JSONException e) {
            return ActionOutcome.failure("probe_status failed: " + e.getMessage(), null);
        } finally {
            JvmtiProbeBridge.exitInternalOperation();
        }
    }

    public ActionOutcome installProbe(JSONObject params) {
        JvmtiProbeBridge.enterInternalOperation();
        try {
            return installProbeInternal(params);
        } finally {
            JvmtiProbeBridge.exitInternalOperation();
        }
    }

    private ActionOutcome installProbeInternal(JSONObject params) {
        if (!backend.isNativeReady()) {
            return ActionOutcome.failure("JVMTI probe agent is not attached.", null);
        }
        if (probes.size() >= MAX_REGISTERED_PROBES) {
            return ActionOutcome.failure(
                "Maximum registered breakpoint probes reached (" + MAX_REGISTERED_PROBES
                    + "). Clear existing probes with --clear before installing new ones.",
                null
            );
        }

        String at = optTrimmedString(params, "at");
        String targetType = optTrimmedString(params, "targetType");
        String mode = optTrimmedString(params, "mode");
        if (mode == null) {
            mode = "snapshot";
        }
        if (!"snapshot".equals(mode) && !"code".equals(mode)) {
            return ActionOutcome.failure("probe_install invalid mode: " + mode, null);
        }
        if (!"method".equals(targetType) && !"line".equals(targetType)) {
            return ActionOutcome.failure("probe_install requires targetType 'method' or 'line'.", null);
        }

        int maxHits = clampMaxHits(optInt(params, "maxHits", DEFAULT_MAX_HITS));
        int maxDepth = ProbeValueSerializer.clampDepth(
            optInt(params, "maxDepth", ProbeValueSerializer.DEFAULT_MAX_DEPTH)
        );
        boolean allowWrite = optBoolean(params, "allowWrite", false);

        List<String> requestedVars = Collections.emptyList();
        JuggProbeEntry compiledEntry = null;
        if ("snapshot".equals(mode)) {
            requestedVars = parseStringList(params.optJSONArray("vars"));
        } else {
            String dexBase64 = optTrimmedString(params, "dexBase64");
            String className = optTrimmedString(params, "className");
            if (dexBase64 == null || className == null) {
                return ActionOutcome.failure("probe_install mode 'code' requires dexBase64 and className.", null);
            }
            byte[] dexBytes;
            try {
                dexBytes = ProbeDexExecutor.decodeBase64(dexBase64);
            } catch (IllegalArgumentException e) {
                return ActionOutcome.failure("probe_install invalid base64 payload: " + e.getMessage(), null);
            }
            if (dexBytes.length < 4 || dexBytes[0] != 'd' || dexBytes[1] != 'e'
                || dexBytes[2] != 'x' || dexBytes[3] != '\n') {
                return ActionOutcome.failure("probe_install invalid DEX magic header.", null);
            }
            if (dexBytes.length > ProbeDexExecutor.MAX_DEX_BYTES) {
                return ActionOutcome.failure(
                    "probe_install DEX payload exceeds limit (" + ProbeDexExecutor.MAX_DEX_BYTES + " bytes).",
                    null
                );
            }
            try {
                compiledEntry = entryLoader.load(appContext, dexBytes, className);
            } catch (Throwable t) {
                return ActionOutcome.failure("probe_install failed to load probe entry: " + t.getMessage(), null);
            }
        }

        String classSignature = null;
        String methodName = null;
        String methodDesc = null;
        String sourceFile = null;
        String packagePrefix = null;
        int lineNumber = -1;

        if ("method".equals(targetType)) {
            classSignature = optTrimmedString(params, "classSignature");
            methodName = optTrimmedString(params, "methodName");
            methodDesc = optTrimmedString(params, "methodDesc");
            if (classSignature == null || methodName == null) {
                return ActionOutcome.failure("probe_install method target requires classSignature and methodName.", null);
            }
        } else {
            sourceFile = optTrimmedString(params, "sourceFile");
            packagePrefix = optTrimmedString(params, "packagePrefix");
            lineNumber = optInt(params, "lineNumber", -1);
            if (sourceFile == null || lineNumber < 1) {
                return ActionOutcome.failure("probe_install line target requires sourceFile and lineNumber >= 1.", null);
            }
        }

        int seq = idSequence.getAndIncrement();
        String probeId = "p_" + resolvePid() + "_" + instanceToken + "_" + seq;
        String displayAt = at != null ? at : ("method".equals(targetType)
            ? classSignature + "#" + methodName
            : sourceFile + ":" + lineNumber);

        ProbeRecord record = new ProbeRecord(
            probeId,
            seq,
            displayAt,
            mode,
            requestedVars,
            maxHits,
            maxDepth,
            allowWrite,
            System.currentTimeMillis(),
            compiledEntry
        );
        probes.put(probeId, record);

        String[] varFilterArray = requestedVars.isEmpty()
            ? null
            : requestedVars.toArray(new String[0]);

        String[] nativeResult;
        try {
            if ("method".equals(targetType)) {
                nativeResult = backend.installMethodProbe(
                    probeId, classSignature, methodName, methodDesc, varFilterArray, maxHits
                );
            } else {
                nativeResult = backend.installLineProbe(
                    probeId, sourceFile, packagePrefix, lineNumber, varFilterArray, maxHits
                );
            }
        } catch (Throwable t) {
            cleanupNativeProbeQuietly(probeId);
            removeRecordQuietly(probeId);
            return ActionOutcome.failure("probe_install native call failed: " + t.getMessage(), null);
        }

        if (nativeResult == null || nativeResult.length == 0) {
            cleanupNativeProbeQuietly(probeId);
            removeRecordQuietly(probeId);
            return ActionOutcome.failure("probe_install native backend returned empty result.", null);
        }
        String nativeStatus = nativeResult[0];
        if ("ERROR".equals(nativeStatus)) {
            removeRecordQuietly(probeId);
            String errMsg = nativeResult.length > 1 ? nativeResult[1] : "Failed to install breakpoint probe.";
            return ActionOutcome.failure(errMsg, null);
        }

        boolean unexpectedStatus = false;
        synchronized (record.lock) {
            if ("ACTIVE".equals(nativeStatus)) {
                for (int i = 1; i < nativeResult.length; i++) {
                    String loc = nativeResult[i];
                    if (loc != null && !record.resolvedLocations.contains(loc)) {
                        record.resolvedLocations.add(loc);
                    }
                }
                if (!"completed".equals(record.status) && !"failed".equals(record.status)) {
                    record.status = "active";
                }
            } else if ("PENDING".equals(nativeStatus)) {
                if (record.resolvedLocations.isEmpty()
                    && !"completed".equals(record.status)
                    && !"failed".equals(record.status)) {
                    record.status = "pending";
                }
            } else {
                unexpectedStatus = true;
            }
        }
        if (unexpectedStatus) {
            cleanupNativeProbeQuietly(probeId);
            removeRecordQuietly(probeId);
            return ActionOutcome.failure("probe_install unexpected native status: " + nativeStatus, null);
        }

        try {
            return ActionOutcome.success(buildSummaryJson(record, snapshotRecord(record, false), true));
        } catch (JSONException e) {
            return ActionOutcome.failure("probe_install response failed: " + e.getMessage(), null);
        }
    }

    public ActionOutcome pollProbe(String probeId) {
        JvmtiProbeBridge.enterInternalOperation();
        try {
            if (probeId == null || probeId.trim().isEmpty()) {
                return ActionOutcome.failure("probe_poll requires 'probeId'.", null);
            }
            ProbeRecord record = probes.get(probeId.trim());
            if (record == null) {
                return ActionOutcome.failure("Unknown probeId: " + probeId, null);
            }
            RecordSnapshot snap = snapshotRecord(record, true);
            JSONObject data = buildSummaryJson(record, snap, true);
            JSONArray hitsArray = new JSONArray();
            for (JSONObject hit : snap.hits) {
                hitsArray.put(hit);
            }
            data.put("hits", hitsArray);
            return ActionOutcome.success(data);
        } catch (JSONException e) {
            return ActionOutcome.failure("probe_poll failed: " + e.getMessage(), null);
        } finally {
            JvmtiProbeBridge.exitInternalOperation();
        }
    }

    public ActionOutcome listProbes() {
        JvmtiProbeBridge.enterInternalOperation();
        try {
            List<ProbeRecord> snapshot = new ArrayList<>(probes.values());
            Collections.sort(snapshot, SEQUENCE_ORDER);
            JSONArray array = new JSONArray();
            for (ProbeRecord record : snapshot) {
                array.put(buildSummaryJson(record, snapshotRecord(record, false), false));
            }
            JSONObject data = new JSONObject();
            data.put("jvmtiReady", backend.isNativeReady());
            data.put("pid", resolvePid());
            data.put("probes", array);
            data.put("processMutated", processMutated);
            return ActionOutcome.success(data);
        } catch (JSONException e) {
            return ActionOutcome.failure("probe_list failed: " + e.getMessage(), null);
        } finally {
            JvmtiProbeBridge.exitInternalOperation();
        }
    }

    public ActionOutcome clearProbe(String probeId) {
        JvmtiProbeBridge.enterInternalOperation();
        try {
            String normalized = probeId == null ? "" : probeId.trim();
            if (normalized.isEmpty() || "all".equals(normalized)) {
                int count = 0;
                List<String> keys = new ArrayList<>(probes.keySet());
                for (String key : keys) {
                    ProbeRecord removed = probes.remove(key);
                    if (removed != null) {
                        count++;
                        releaseRecordResources(removed);
                    }
                }
                if (backend.isNativeReady()) {
                    String nativeRes = backend.removeAllProbes();
                    if (nativeRes != null && nativeRes.startsWith("ERROR")) {
                        return ActionOutcome.failure("Failed to clear native breakpoints: " + extractErrorDetail(nativeRes), null);
                    }
                }
                JSONObject data = new JSONObject();
                data.put("probeId", "all");
                data.put("pid", resolvePid());
                data.put("cleared", count);
                data.put("remainingProbes", probes.size());
                return ActionOutcome.success(data);
            }

            ProbeRecord removed = probes.remove(normalized);
            if (removed == null) {
                return ActionOutcome.failure("Unknown probeId: " + normalized, null);
            }
            releaseRecordResources(removed);
            if (backend.isNativeReady()) {
                String nativeRes = backend.removeProbe(normalized);
                if (nativeRes != null && nativeRes.startsWith("ERROR")) {
                    return ActionOutcome.failure("Failed to clear native breakpoint: " + extractErrorDetail(nativeRes), null);
                }
            }
            JSONObject data = new JSONObject();
            data.put("probeId", normalized);
            data.put("pid", resolvePid());
            data.put("cleared", 1);
            data.put("remainingProbes", probes.size());
            return ActionOutcome.success(data);
        } catch (JSONException e) {
            return ActionOutcome.failure("probe_clear failed: " + e.getMessage(), null);
        } finally {
            JvmtiProbeBridge.exitInternalOperation();
        }
    }

    @Override
    public void onProbeActivated(String probeId, String[] resolvedLocations) {
        JvmtiProbeBridge.enterInternalOperation();
        try {
            ProbeRecord record = probeId == null ? null : probes.get(probeId);
            if (record == null) {
                return;
            }
            synchronized (record.lock) {
                if (record.removed || "completed".equals(record.status) || "failed".equals(record.status)) {
                    return;
                }
                if (resolvedLocations != null) {
                    for (String loc : resolvedLocations) {
                        if (loc != null && !record.resolvedLocations.contains(loc)) {
                            record.resolvedLocations.add(loc);
                        }
                    }
                }
                if ("pending".equals(record.status)) {
                    record.status = "active";
                }
            }
        } finally {
            JvmtiProbeBridge.exitInternalOperation();
        }
    }

    @Override
    public void onProbeFailed(String probeId, String errorMessage) {
        JvmtiProbeBridge.enterInternalOperation();
        try {
            ProbeRecord record = probeId == null ? null : probes.get(probeId);
            if (record == null) {
                return;
            }
            synchronized (record.lock) {
                if (!record.removed && !"completed".equals(record.status)) {
                    record.status = "failed";
                    record.error = errorMessage != null && !errorMessage.isEmpty()
                        ? errorMessage
                        : "Deferred breakpoint probe activation failed.";
                    record.compiledEntry = null;
                }
            }
        } finally {
            JvmtiProbeBridge.exitInternalOperation();
        }
    }

    @Override
    public void onBreakpointHit(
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
        JvmtiProbeBridge.enterInternalOperation();
        try {
            ProbeRecord record = probeId == null ? null : probes.get(probeId);
            if (record == null) {
                return;
            }
            long timestampMs = System.currentTimeMillis();
            String safeClass = className == null ? "" : className;
            String safeMethod = methodName == null ? "" : methodName;
            String safeDesc = methodDesc == null ? "" : methodDesc;
            String safeFile = sourceFile == null ? "" : sourceFile;
            String hitLocation = formatHitLocation(safeClass, safeMethod, safeDesc, safeFile, lineNumber);

            Map<String, Object> localsMap = buildLocalsMap(varNames, varValues);
            JSONObject hit = new JSONObject();
            try {
                hit.put("timestampMs", timestampMs);
                hit.put("thread", Thread.currentThread().getName());
                hit.put("className", safeClass);
                hit.put("method", safeMethod);
                hit.put("signature", safeDesc);
                hit.put("file", safeFile);
                hit.put("line", lineNumber);
                hit.put("hitLocation", hitLocation);

                if ("snapshot".equals(record.mode)) {
                    populateSnapshotHit(hit, record, selfObj, localsMap, droppedLocalCount);
                } else {
                    populateCodeHit(hit, record, selfObj, localsMap, hitLocation, droppedLocalCount);
                }
            } catch (Throwable t) {
                LogUtils.w(TAG, "Failed to record breakpoint hit for " + probeId + ": " + t);
                try {
                    hit.put("error", "Hit recording failed: " + t.getMessage());
                } catch (JSONException ignore) {
                }
            }

            boolean exceededTotalBudget = false;
            synchronized (record.lock) {
                if (record.removed || "completed".equals(record.status) || "failed".equals(record.status)
                    || record.hits.size() >= record.maxHits) {
                    return;
                }
                int nextHitIndex = record.hits.size() + 1;
                try {
                    hit.put("hitIndex", nextHitIndex);
                } catch (JSONException ignore) {
                }
                JSONObject boundedHit = enforcePerHitByteBudget(hit, nextHitIndex);
                int finalBytes = utf8Length(boundedHit);

                if (!tryReserveBufferBytes(finalBytes)) {
                    record.memoryBudgetExceeded = true;
                    record.status = "completed";
                    record.compiledEntry = null;
                    exceededTotalBudget = true;
                } else {
                    record.hits.add(boundedHit);
                    record.bufferedBytes += finalBytes;
                    record.lastHitAtMs = timestampMs;
                    if (record.hits.size() >= record.maxHits) {
                        record.status = "completed";
                        record.compiledEntry = null;
                    }
                }
            }

            if (exceededTotalBudget && backend.isNativeReady()) {
                backend.removeProbe(probeId);
            }
        } finally {
            JvmtiProbeBridge.exitInternalOperation();
        }
    }

    /** Returns current total retained bytes across all registered probes. */
    long getTotalBufferedBytes() {
        return totalBufferedBytes.get();
    }

    private boolean tryReserveBufferBytes(long bytes) {
        while (true) {
            long current = totalBufferedBytes.get();
            if (current + bytes > MAX_TOTAL_BUFFER_BYTES) {
                return false;
            }
            if (totalBufferedBytes.compareAndSet(current, current + bytes)) {
                return true;
            }
        }
    }

    private void releaseBufferBytes(long bytes) {
        if (bytes <= 0L) {
            return;
        }
        while (true) {
            long current = totalBufferedBytes.get();
            long next = Math.max(0L, current - bytes);
            if (totalBufferedBytes.compareAndSet(current, next)) {
                return;
            }
        }
    }

    private void releaseRecordResources(ProbeRecord record) {
        long freed;
        synchronized (record.lock) {
            record.removed = true;
            freed = record.bufferedBytes;
            record.bufferedBytes = 0L;
            record.compiledEntry = null;
        }
        releaseBufferBytes(freed);
    }

    private JSONObject enforcePerHitByteBudget(JSONObject hit, int hitIndex) {
        int rawBytes = utf8Length(hit);
        if (rawBytes <= MAX_HIT_BYTES) {
            return hit;
        }
        JSONObject compact = new JSONObject();
        try {
            compact.put("hitIndex", hitIndex);
            compact.put("timestampMs", hit.optLong("timestampMs", 0L));
            compact.put("thread", capString(hit.optString("thread", ""), 256));
            compact.put("className", capString(hit.optString("className", ""), 512));
            compact.put("method", capString(hit.optString("method", ""), 256));
            compact.put("signature", capString(hit.optString("signature", ""), 512));
            compact.put("file", capString(hit.optString("file", ""), 256));
            compact.put("line", hit.optInt("line", -1));
            compact.put("hitLocation", capString(hit.optString("hitLocation", ""), 1024));
            compact.put("truncated", true);
            compact.put("truncationReason", "perHitByteBudgetExceeded");
            compact.put("originalHitBytes", rawBytes);
            compact.put("maxHitBytes", MAX_HIT_BYTES);
            if (hit.has("error")) {
                compact.put("error", capString(hit.optString("error", ""), 512));
            }
            if (hit.has("errorType")) {
                compact.put("errorType", capString(hit.optString("errorType", ""), 256));
            }
            if (hit.optBoolean("localsTruncated", false)) {
                compact.put("localsTruncated", true);
                compact.put("droppedLocals", hit.optInt("droppedLocals", 0));
            }
        } catch (JSONException ignore) {
        }
        if (utf8Length(compact) <= MAX_HIT_BYTES) {
            return compact;
        }
        JSONObject minimal = new JSONObject();
        try {
            minimal.put("hitIndex", hitIndex);
            minimal.put("truncated", true);
            minimal.put("truncationReason", "perHitByteBudgetExceeded");
            minimal.put("originalHitBytes", rawBytes);
            minimal.put("maxHitBytes", MAX_HIT_BYTES);
            if (hit.optBoolean("localsTruncated", false)) {
                minimal.put("localsTruncated", true);
                minimal.put("droppedLocals", hit.optInt("droppedLocals", 0));
            }
        } catch (JSONException ignore) {
        }
        return minimal;
    }

    private static String capString(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) {
            return value == null ? "" : value;
        }
        return value.substring(0, maxChars) + "...";
    }

    private void populateSnapshotHit(
        JSONObject hit,
        ProbeRecord record,
        Object selfObj,
        Map<String, Object> localsMap,
        int droppedLocalCount
    ) throws JSONException {
        ProbeValueSerializer.SnapshotBudget budget = new ProbeValueSerializer.SnapshotBudget();
        ProbeValueSerializer.SerializationResult selfRes =
            ProbeValueSerializer.serializeSnapshot(selfObj, record.maxDepth, budget);
        hit.put("self", selfRes.jsonValue == null ? JSONObject.NULL : selfRes.jsonValue);
        if (selfObj != null) {
            hit.put("selfType", selfRes.typeName);
        }
        boolean anyTruncated = selfRes.truncated || budget.isTruncated() || droppedLocalCount > 0;
        JSONObject localsJson = new JSONObject();
        if (!record.requestedVars.isEmpty()) {
            for (String varName : record.requestedVars) {
                if (budget.isCharBudgetExhausted()) {
                    anyTruncated = true;
                    localsJson.put("_truncated", "snapshot budget exceeded");
                    break;
                }
                budget.chargeOverhead(varName.length() + 4);
                if (localsMap.containsKey(varName)) {
                    ProbeValueSerializer.SerializationResult varRes =
                        ProbeValueSerializer.serializeSnapshot(localsMap.get(varName), record.maxDepth, budget);
                    localsJson.put(varName, varRes.jsonValue == null ? JSONObject.NULL : varRes.jsonValue);
                    anyTruncated = anyTruncated || varRes.truncated || budget.isTruncated();
                } else if ("this".equals(varName)) {
                    localsJson.put(varName, selfRes.jsonValue == null ? JSONObject.NULL : selfRes.jsonValue);
                } else {
                    budget.chargeOverhead(NOT_FOUND_PLACEHOLDER.length());
                    localsJson.put(varName, NOT_FOUND_PLACEHOLDER);
                }
            }
        } else {
            for (Map.Entry<String, Object> entry : localsMap.entrySet()) {
                if (budget.isCharBudgetExhausted()) {
                    anyTruncated = true;
                    localsJson.put("_truncated", "snapshot budget exceeded");
                    break;
                }
                String key = entry.getKey();
                budget.chargeOverhead(key.length() + 4);
                ProbeValueSerializer.SerializationResult varRes =
                    ProbeValueSerializer.serializeSnapshot(entry.getValue(), record.maxDepth, budget);
                localsJson.put(key, varRes.jsonValue == null ? JSONObject.NULL : varRes.jsonValue);
                anyTruncated = anyTruncated || varRes.truncated || budget.isTruncated();
            }
        }
        if (droppedLocalCount > 0) {
            localsJson.put("_droppedLocals", droppedLocalCount);
        }
        hit.put("locals", localsJson);
        hit.put("truncated", anyTruncated);
    }

    private void populateCodeHit(
        JSONObject hit,
        ProbeRecord record,
        Object selfObj,
        Map<String, Object> localsMap,
        String hitLocation,
        int droppedLocalCount
    ) throws JSONException {
        if (droppedLocalCount > 0) {
            hit.put("localsTruncated", true);
            hit.put("droppedLocals", droppedLocalCount);
            hit.put("truncated", true);
        }
        JuggProbeEntry entry = record.compiledEntry;
        if (entry == null) {
            hit.put("error", "Probe entry has been released.");
            hit.put("errorType", IllegalStateException.class.getName());
            return;
        }
        ProbeContext ctx = new ProbeContext(
            resolveApplication(appContext),
            hierarchySource,
            record.allowWrite,
            selfObj,
            localsMap,
            hitLocation
        );
        long startNanos = System.nanoTime();
        try {
            Object rawResult = entry.run(ctx);
            Object serializableResult = (rawResult == ctx.getLocals())
                ? new LinkedHashMap<>(localsMap)
                : rawResult;
            ProbeValueSerializer.SerializationResult serialized =
                ProbeValueSerializer.serializeSnapshot(serializableResult, record.maxDepth);
            long execMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            if (record.allowWrite || ctx.isMutated()) {
                processMutated = true;
            }
            hit.put("execMs", execMs);
            hit.put("result", serialized.jsonValue == null ? JSONObject.NULL : serialized.jsonValue);
            hit.put("resultType", serialized.typeName);
            hit.put("truncated", serialized.truncated || droppedLocalCount > 0);
        } catch (Throwable t) {
            long execMs = Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
            if (record.allowWrite || ctx.isMutated()) {
                processMutated = true;
            }
            String message = t.getMessage();
            String safeMessage = message == null || message.isEmpty()
                ? t.getClass().getSimpleName()
                : t.getClass().getSimpleName() + ": " + message;
            hit.put("execMs", execMs);
            hit.put("error", safeMessage);
            hit.put("errorType", t.getClass().getName());
            hit.put("stackTrace", formatStackTrace(t));
        }
    }

    private RecordSnapshot snapshotRecord(ProbeRecord record, boolean includeHits) {
        synchronized (record.lock) {
            return new RecordSnapshot(
                record.status,
                record.error,
                record.hits.size(),
                record.lastHitAtMs,
                record.memoryBudgetExceeded,
                new ArrayList<>(record.resolvedLocations),
                includeHits ? new ArrayList<>(record.hits) : Collections.emptyList()
            );
        }
    }

    private JSONObject buildSummaryJson(
        ProbeRecord record,
        RecordSnapshot snap,
        boolean includeProcessMutated
    ) throws JSONException {
        JSONObject out = new JSONObject();
        out.put("probeId", record.probeId);
        out.put("at", record.at);
        out.put("mode", record.mode);
        out.put("maxHits", record.maxHits);
        out.put("createdAtMs", record.createdAtMs);
        out.put("status", snap.status);
        out.put("hitCount", snap.hitCount);
        out.put("lastHitAtMs", snap.lastHitAtMs);
        out.put("resolvedLocations", new JSONArray(snap.resolvedLocations));
        if (snap.error != null) {
            out.put("error", snap.error);
        }
        if (snap.memoryBudgetExceeded) {
            out.put("memoryBudgetExceeded", true);
            out.put("truncated", true);
        }
        if (includeProcessMutated) {
            out.put("processMutated", processMutated);
        }
        return out;
    }

    private void cleanupNativeProbeQuietly(String probeId) {
        try {
            backend.removeProbe(probeId);
        } catch (Throwable ignore) {
            // Best-effort native cleanup after install exception, empty result, or unexpected status.
        }
    }

    private void removeRecordQuietly(String probeId) {
        ProbeRecord removed = probes.remove(probeId);
        if (removed != null) {
            releaseRecordResources(removed);
        }
    }

    private String resolvePackageName() {
        try {
            return appContext == null ? null : appContext.getPackageName();
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static String extractErrorDetail(String nativeRes) {
        int tab = nativeRes.indexOf('\t');
        return tab >= 0 && tab + 1 < nativeRes.length() ? nativeRes.substring(tab + 1) : nativeRes;
    }

    private static int utf8Length(JSONObject json) {
        return json.toString().getBytes(StandardCharsets.UTF_8).length;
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

    private static Map<String, Object> buildLocalsMap(String[] varNames, Object[] varValues) {
        if (varNames == null || varNames.length == 0) {
            return Collections.emptyMap();
        }
        int len = varValues == null ? 0 : Math.min(varNames.length, varValues.length);
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < len; i++) {
            String name = varNames[i];
            if (name != null && !name.isEmpty()) {
                map.put(name, varValues[i]);
            }
        }
        return map;
    }

    private static String formatHitLocation(
        String className,
        String methodName,
        String methodDesc,
        String sourceFile,
        int lineNumber
    ) {
        String sig = className + "#" + methodName + methodDesc;
        if (lineNumber > 0) {
            if (!sourceFile.isEmpty()) {
                return sig + " (" + sourceFile + ":" + lineNumber + ")";
            }
            return sig + ":" + lineNumber;
        }
        return sig;
    }

    private static int clampMaxHits(int requested) {
        return Math.max(MIN_MAX_HITS, Math.min(MAX_MAX_HITS, requested));
    }

    private static List<String> parseStringList(JSONArray array) {
        if (array == null || array.length() == 0) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            String item = array.optString(i, "").trim();
            if (!item.isEmpty() && !list.contains(item)) {
                list.add(item);
            }
        }
        return list;
    }

    private static String optTrimmedString(JSONObject obj, String key) {
        if (obj == null) {
            return null;
        }
        Object raw = obj.opt(key);
        if (raw == null || raw == JSONObject.NULL) {
            return null;
        }
        String trimmed = String.valueOf(raw).trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static int optInt(JSONObject obj, String key, int defaultValue) {
        if (obj == null) {
            return defaultValue;
        }
        Object raw = obj.opt(key);
        if (raw == null || raw == JSONObject.NULL) {
            return defaultValue;
        }
        if (raw instanceof Number) {
            return ((Number) raw).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(raw));
        } catch (Throwable ignore) {
            return defaultValue;
        }
    }

    private static boolean optBoolean(JSONObject obj, String key, boolean defaultValue) {
        if (obj == null) {
            return defaultValue;
        }
        Object raw = obj.opt(key);
        if (raw == null || raw == JSONObject.NULL) {
            return defaultValue;
        }
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        return Boolean.parseBoolean(String.valueOf(raw));
    }

    private static int resolvePid() {
        try {
            return Process.myPid();
        } catch (Throwable ignore) {
            return 0;
        }
    }

    private static String resolveProcessAbi() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                boolean is64 = Process.is64Bit();
                String[] abis = is64 ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
                if (abis != null && abis.length > 0 && abis[0] != null && !abis[0].isEmpty()) {
                    return abis[0];
                }
            }
            if (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                && Build.SUPPORTED_ABIS[0] != null && !Build.SUPPORTED_ABIS[0].isEmpty()) {
                return Build.SUPPORTED_ABIS[0];
            }
        } catch (Throwable ignore) {
            // Fall through to JVM os.arch mapping in unit tests.
        }
        String arch = System.getProperty("os.arch", "");
        if ("aarch64".equalsIgnoreCase(arch) || "arm64".equalsIgnoreCase(arch)) {
            return "arm64-v8a";
        }
        if (arch.toLowerCase().startsWith("arm")) {
            return "armeabi-v7a";
        }
        if ("x86_64".equalsIgnoreCase(arch) || "amd64".equalsIgnoreCase(arch)) {
            return "x86_64";
        }
        if ("x86".equalsIgnoreCase(arch) || "i386".equalsIgnoreCase(arch) || "i686".equalsIgnoreCase(arch)) {
            return "x86";
        }
        return arch.isEmpty() ? "unknown" : arch;
    }

    private static Application resolveApplication(Context context) {
        if (context instanceof Application) {
            return (Application) context;
        }
        Context app = context == null ? null : context.getApplicationContext();
        if (app instanceof Application) {
            return (Application) app;
        }
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Method currentApplication = activityThreadClass.getDeclaredMethod("currentApplication");
            currentApplication.setAccessible(true);
            Object instance = currentApplication.invoke(null);
            return instance instanceof Application ? (Application) instance : null;
        } catch (Throwable ignore) {
            return null;
        }
    }
}
