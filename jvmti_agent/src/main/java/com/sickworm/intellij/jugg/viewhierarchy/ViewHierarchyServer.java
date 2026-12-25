package com.sickworm.intellij.jugg.viewhierarchy;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.text.TextUtils;
import android.view.View;

import com.sickworm.intellij.jugg.hotfix.LogUtils;
import com.sickworm.intellij.jugg.viewhierarchy.probe.BreakpointProbeManager;
import com.sickworm.intellij.jugg.viewhierarchy.probe.ProbeDexExecutor;
import com.sickworm.intellij.jugg.viewhierarchy.probe.ProbeValueSerializer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ViewHierarchyServer serves layout/element/tap actions inside app process via LocalSocket.
 */
public class ViewHierarchyServer {

    private static final String TAG = "Jugg#ViewHierarchyServer";
    private static final String SOCKET_PREFIX = "jugg_vh_";
    private static final String PROTOCOL_VERSION = "1.3";
    private static final long MAIN_THREAD_TIMEOUT_MS = 10000L;
    private static final long DEFAULT_EXEC_TIMEOUT_MS = 5000L;
    private static final long MIN_EXEC_TIMEOUT_MS = 100L;
    private static final int SHELL_UID = 2000;
    private static final int ROOT_UID = 0;

    private static volatile ViewHierarchyServer sInstance;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final DragonflyHierarchySource hierarchySource = new DragonflyHierarchySource();
    private final ViewTapper viewTapper = new ViewTapper();
    private final BreakpointProbeManager probeManager;

    private volatile boolean running;
    private volatile boolean processMutated;

    private ViewHierarchyServer(Context appContext) {
        this.appContext = appContext;
        this.probeManager = new BreakpointProbeManager(appContext, hierarchySource);
    }

    /**
     * Start singleton server in background thread.
     */
    public static synchronized boolean start(Context context) {
        if (sInstance != null) {
            return true;
        }
        Context applicationContext = context.getApplicationContext();
        Context safeContext = applicationContext != null ? applicationContext : context;
        ViewHierarchyServer server = new ViewHierarchyServer(safeContext);
        try {
            server.startInternal();
            sInstance = server;
            return true;
        } catch (Throwable t) {
            LogUtils.e(TAG, "start failed", t);
            sInstance = null;
            return false;
        }
    }

    private void startInternal() {
        if (running) {
            return;
        }
        running = true;
        probeManager.attachBridge();
        Thread serverThread = new Thread(this::runServerLoop, "jugg-view-hierarchy-server");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    private void runServerLoop() {
        String socketName = SOCKET_PREFIX + Process.myPid();
        LogUtils.i(TAG, "Starting ViewHierarchyServer on socket: " + socketName + " pkg=" + appContext.getPackageName());

        try (LocalServerSocket serverSocket = new LocalServerSocket(socketName)) {
            while (running) {
                LocalSocket client = null;
                try {
                    client = serverSocket.accept();
                    handleClient(client);
                } catch (Throwable t) {
                    LogUtils.e(TAG, "accept/handle client failed", t);
                } finally {
                    closeQuietly(client);
                }
            }
        } catch (Throwable t) {
            LogUtils.e(TAG, "ViewHierarchyServer loop crashed", t);
        }
    }

    private void handleClient(LocalSocket client) {
        if (client == null) {
            return;
        }
        try (
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8))
        ) {
            int peerUid = resolvePeerUid(client);
            String requestLine = reader.readLine();
            JSONObject response = dispatchRequest(requestLine, peerUid);
            writer.write(response.toString());
            writer.write('\n');
            writer.flush();
        } catch (Throwable t) {
            LogUtils.e(TAG, "handleClient failed", t);
        }
    }

    private int resolvePeerUid(LocalSocket client) {
        try {
            Credentials credentials = client.getPeerCredentials();
            return credentials != null ? credentials.getUid() : -1;
        } catch (Throwable t) {
            LogUtils.w(TAG, "Failed to read LocalSocket peer credentials: " + t);
            return -1;
        }
    }

    private JSONObject dispatchRequest(String requestLine) {
        return dispatchRequest(requestLine, -1);
    }

    private JSONObject dispatchRequest(String requestLine, int peerUid) {
        if (TextUtils.isEmpty(requestLine)) {
            return error("Empty request.", null);
        }

        try {
            JSONObject request = new JSONObject(requestLine);
            String action = request.optString("action", "");
            JSONObject params = request.optJSONObject("params");
            if (params == null) {
                params = new JSONObject();
            }

            switch (action) {
                case "layout_dump":
                    JSONObject finalParamsDump = params;
                    return runOnMainThread(() -> doLayoutDump(finalParamsDump));
                case "find_elements":
                    JSONObject finalParamsFind = params;
                    return runOnMainThread(() -> doFindElements(finalParamsFind));
                case "find_and_tap":
                    JSONObject finalParamsFindAndTap = params;
                    return runOnMainThread(() -> doFindAndTap(finalParamsFindAndTap));
                case "find_and_long_press":
                    JSONObject finalParamsFindAndLongPress = params;
                    return runOnMainThread(() -> doFindAndLongPress(finalParamsFindAndLongPress));
                case "tap_coordinate":
                    JSONObject finalParamsTap = params;
                    return runOnMainThread(() -> doTapCoordinate(finalParamsTap));
                case "verify":
                    JSONObject finalParamsVerify = params;
                    return runOnMainThread(() -> doVerify(finalParamsVerify));
                case "eval_view":
                    JSONObject finalParamsEval = params;
                    return runOnMainThread(() -> doEvalView(finalParamsEval));
                case "exec_dex":
                    return handleExecDex(params, peerUid);
                case "probe_status":
                case "probe_install":
                case "probe_poll":
                case "probe_list":
                case "probe_clear":
                    return handleProbeAction(action, params, peerUid);
                default:
                    return error("Unsupported action: " + action, null);
            }
        } catch (Throwable t) {
            LogUtils.e(TAG, "dispatchRequest parse failed", t);
            return error("Malformed request: " + t.getMessage(), null);
        }
    }

    /** Initialize Compose once, then capture after traversal without blocking the main thread. */
    private JSONObject runOnMainThread(Callable<JSONObject> task) {
        FutureTask<JSONObject> request = new FutureTask<>(task);
        AtomicReference<View> frameRoot = new AtomicReference<>();
        Runnable afterFrame = () -> {
            if (!request.isCancelled()) mainHandler.post(request);
        };
        Runnable start = () -> {
            if (request.isCancelled()) return;
            View root = hierarchySource.prepareCompose();
            if (root == null) {
                request.run();
            } else if (!request.isCancelled()) {
                frameRoot.set(root);
                root.requestLayout();
                root.invalidate();
                root.postOnAnimation(afterFrame);
                if (request.isCancelled()) root.removeCallbacks(afterFrame);
            }
        };
        mainHandler.post(start);
        try {
            return request.get(MAIN_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            return error("Main thread operation timeout.", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error("Main thread operation interrupted.", null);
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            LogUtils.w(TAG, "Main thread action failed: " + android.util.Log.getStackTraceString(cause));
            return error("Main thread action failed: " + cause, null);
        } finally {
            request.cancel(false);
            mainHandler.removeCallbacks(start);
            mainHandler.removeCallbacks(request);
            View root = frameRoot.get();
            if (root != null) root.removeCallbacks(afterFrame);
        }
    }

    private JSONObject handleExecDex(JSONObject params, int peerUid) {
        if (!isDebuggableBuild()) {
            return error("exec_dex is only allowed in debuggable builds.", null);
        }
        if (!isAllowedPeerUid(peerUid)) {
            return error("exec_dex rejected unauthorized peer uid: " + peerUid, null);
        }
        if (Build.VERSION.SDK_INT > 0 && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return error("exec_dex requires Android 8.0+ (API 26) for InMemoryDexClassLoader.", null);
        }

        String dexBase64 = optString(params, "dexBase64");
        if (dexBase64 == null) {
            return error("exec_dex requires 'dexBase64'.", null);
        }
        String className = optString(params, "className");
        if (className == null) {
            return error("exec_dex requires 'className'.", null);
        }

        String threadMode = optString(params, "thread");
        if (threadMode == null) {
            threadMode = "main";
        }
        if (!"main".equals(threadMode) && !"background".equals(threadMode)) {
            return error("exec_dex invalid thread mode: " + threadMode, null);
        }

        boolean allowWrite = optBoolean(params, "allowWrite", false);
        Integer depthParam = optInt(params, "maxDepth");
        int maxDepth = ProbeValueSerializer.clampDepth(
            depthParam == null ? ProbeValueSerializer.DEFAULT_MAX_DEPTH : depthParam
        );
        Integer timeoutParam = optInt(params, "timeoutMs");
        long timeoutMs = timeoutParam == null
            ? DEFAULT_EXEC_TIMEOUT_MS
            : Math.max(MIN_EXEC_TIMEOUT_MS, Math.min(MAIN_THREAD_TIMEOUT_MS, timeoutParam.longValue()));

        byte[] dexBytes;
        try {
            dexBytes = ProbeDexExecutor.decodeBase64(dexBase64);
        } catch (IllegalArgumentException e) {
            return error("exec_dex invalid base64 payload: " + e.getMessage(), null);
        }
        if (dexBytes.length > ProbeDexExecutor.MAX_DEX_BYTES) {
            return error(
                "exec_dex DEX payload exceeds limit (" + ProbeDexExecutor.MAX_DEX_BYTES + " bytes).",
                null
            );
        }

        String finalThreadMode = threadMode;
        AtomicInteger execState = new AtomicInteger(0);
        Callable<JSONObject> task = () -> {
            if (!execState.compareAndSet(0, 1)) {
                return error("exec_dex cancelled before start.", null);
            }
            return executeDexTask(dexBytes, className, allowWrite, maxDepth, finalThreadMode);
        };
        return "main".equals(threadMode)
            ? runDirectOnMainThread(task, timeoutMs, finalThreadMode, allowWrite, execState)
            : runOnBackgroundThread(task, timeoutMs, finalThreadMode, allowWrite, execState);
    }

    private JSONObject executeDexTask(
        byte[] dexBytes,
        String className,
        boolean allowWrite,
        int maxDepth,
        String threadMode
    ) {
        if (allowWrite) {
            processMutated = true;
            probeManager.markProcessMutated();
        }
        ProbeDexExecutor.ExecutionResult execResult = ProbeDexExecutor.executeDex(
            appContext,
            hierarchySource,
            dexBytes,
            className,
            allowWrite,
            maxDepth
        );
        if (allowWrite || execResult.mutated) {
            processMutated = true;
            probeManager.markProcessMutated();
        }
        boolean mergedMutated = processMutated || probeManager.isProcessMutated();
        if (mergedMutated) {
            processMutated = true;
        }
        try {
            JSONObject data = new JSONObject();
            data.put("thread", threadMode);
            data.put("allowWrite", allowWrite);
            data.put("execMs", execResult.execMs);
            data.put("processMutated", mergedMutated);
            if (!execResult.ok) {
                data.put("errorType", execResult.errorType);
                data.put("stackTrace", execResult.stackTrace);
                return error(execResult.errorMessage, data);
            }
            data.put("result", execResult.jsonValue == null ? JSONObject.NULL : execResult.jsonValue);
            data.put("resultType", execResult.resultType);
            data.put("truncated", execResult.truncated);
            return ok(data);
        } catch (Throwable t) {
            LogUtils.e(TAG, "executeDexTask response build failed", t);
            return error("exec_dex failed: " + t.getMessage(), null);
        }
    }

    private JSONObject runDirectOnMainThread(
        Callable<JSONObject> task,
        long timeoutMs,
        String threadMode,
        boolean allowWrite,
        AtomicInteger execState
    ) {
        FutureTask<JSONObject> request = new FutureTask<>(task);
        mainHandler.post(request);
        try {
            return request.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            boolean cancelledBeforeStart = execState.compareAndSet(0, 2);
            boolean mayStillBeRunning = !cancelledBeforeStart;
            if (mayStillBeRunning && allowWrite) {
                processMutated = true;
                probeManager.markProcessMutated();
            }
            String detail = mayStillBeRunning
                ? " (execution already started and may still be running)."
                : " (task did not start before timeout).";
            return error(
                "exec_dex timed out on main thread after " + timeoutMs + "ms" + detail,
                buildExecErrorData(threadMode, allowWrite, true, mayStillBeRunning)
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            boolean cancelledBeforeStart = execState.compareAndSet(0, 2);
            boolean mayStillBeRunning = !cancelledBeforeStart;
            if (mayStillBeRunning && allowWrite) {
                processMutated = true;
                probeManager.markProcessMutated();
            }
            return error(
                "exec_dex interrupted on main thread.",
                buildExecErrorData(threadMode, allowWrite, false, mayStillBeRunning)
            );
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            return error(
                "exec_dex failed on main thread: " + cause,
                buildExecErrorData(threadMode, allowWrite, false, false)
            );
        } finally {
            request.cancel(false);
            mainHandler.removeCallbacks(request);
        }
    }

    private JSONObject runOnBackgroundThread(
        Callable<JSONObject> task,
        long timeoutMs,
        String threadMode,
        boolean allowWrite,
        AtomicInteger execState
    ) {
        FutureTask<JSONObject> request = new FutureTask<>(task);
        Thread worker = new Thread(request, "jugg-probe-exec");
        worker.setDaemon(true);
        worker.start();
        try {
            return request.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            boolean cancelledBeforeStart = execState.compareAndSet(0, 2);
            boolean mayStillBeRunning = !cancelledBeforeStart;
            if (mayStillBeRunning && allowWrite) {
                processMutated = true;
                probeManager.markProcessMutated();
            }
            String detail = mayStillBeRunning
                ? " (execution already started and may still be running)."
                : " (task did not start before timeout).";
            return error(
                "exec_dex timed out on background thread after " + timeoutMs + "ms" + detail,
                buildExecErrorData(threadMode, allowWrite, true, mayStillBeRunning)
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            boolean cancelledBeforeStart = execState.compareAndSet(0, 2);
            boolean mayStillBeRunning = !cancelledBeforeStart;
            if (mayStillBeRunning && allowWrite) {
                processMutated = true;
                probeManager.markProcessMutated();
            }
            return error(
                "exec_dex interrupted on background thread.",
                buildExecErrorData(threadMode, allowWrite, false, mayStillBeRunning)
            );
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            return error(
                "exec_dex failed on background thread: " + cause,
                buildExecErrorData(threadMode, allowWrite, false, false)
            );
        } finally {
            request.cancel(true);
        }
    }

    private JSONObject buildExecErrorData(
        String threadMode,
        boolean allowWrite,
        boolean timedOut,
        boolean mayStillBeRunning
    ) {
        boolean mergedMutated = processMutated || probeManager.isProcessMutated();
        if (mergedMutated) {
            processMutated = true;
        }
        try {
            JSONObject data = new JSONObject();
            data.put("thread", threadMode);
            data.put("allowWrite", allowWrite);
            data.put("processMutated", mergedMutated);
            if (timedOut) {
                data.put("timedOut", true);
            }
            if (mayStillBeRunning) {
                data.put("mayStillBeRunning", true);
            }
            return data;
        } catch (Throwable ignore) {
            return null;
        }
    }

    private JSONObject handleProbeAction(String action, JSONObject params, int peerUid) {
        if (!isDebuggableBuild()) {
            return error(action + " is only allowed in debuggable builds.", null);
        }
        if (!isAllowedPeerUid(peerUid)) {
            return error(action + " rejected unauthorized peer uid: " + peerUid, null);
        }
        if (processMutated) {
            probeManager.markProcessMutated();
        }
        BreakpointProbeManager.ActionOutcome outcome;
        switch (action) {
            case "probe_status":
                outcome = probeManager.getStatus();
                break;
            case "probe_install":
                outcome = probeManager.installProbe(params);
                break;
            case "probe_poll":
                outcome = probeManager.pollProbe(optString(params, "probeId"));
                break;
            case "probe_list":
                outcome = probeManager.listProbes();
                break;
            case "probe_clear":
                outcome = probeManager.clearProbe(optString(params, "probeId"));
                break;
            default:
                return error("Unsupported action: " + action, null);
        }
        if (probeManager.isProcessMutated()) {
            processMutated = true;
        }
        return outcome.ok ? ok(outcome.data) : error(outcome.errorMessage, outcome.data);
    }

    private boolean isDebuggableBuild() {
        ApplicationInfo info = appContext == null ? null : appContext.getApplicationInfo();
        return info != null && (info.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    private boolean isAllowedPeerUid(int peerUid) {
        return peerUid >= 0
            && (peerUid == Process.myUid() || peerUid == SHELL_UID || peerUid == ROOT_UID);
    }

    private JSONObject doLayoutDump(JSONObject params) {
        try {
            String rootLayout = optString(params, "rootLayout");
            boolean excludeGone = optBoolean(params, "excludeGone", false);
            boolean topWindowOnly = optBoolean(params, "topWindowOnly", true);
            return ok(hierarchySource.dumpWindowsJson(rootLayout, excludeGone, topWindowOnly));
        } catch (Throwable t) {
            LogUtils.e(TAG, "doLayoutDump failed", t);
            return error("layout_dump failed: " + t.getMessage(), null);
        }
    }

    private JSONObject doFindElements(JSONObject params) {
        String text = optString(params, "text");
        String resourceId = optString(params, "resourceId");
        String contentDesc = optString(params, "contentDesc");
        String className = optString(params, "className");
        boolean visibleOnly = optBoolean(params, "visibleOnly", true);
        Integer maxResultsValue = optInt(params, "maxResults");
        int maxResults = maxResultsValue == null ? 10 : Math.max(1, Math.min(100, maxResultsValue));
        boolean topWindowOnly = optBoolean(params, "topWindowOnly", true);

        try {
            DragonflyHierarchySource.Snapshot snapshot = hierarchySource.capture(topWindowOnly);
            ElementFinder elementFinder = new ElementFinder(snapshot);
            List<MatchedElement> matches = visibleOnly
                ? elementFinder.find(text, resourceId, contentDesc, className, topWindowOnly)
                : elementFinder.findInspectable(text, resourceId, contentDesc, className, topWindowOnly);
            JSONObject data = withWarnings(buildFindElementsData(matches, maxResults), snapshot);
            return matches.isEmpty() && !snapshot.warnings().isEmpty()
                ? missingElement("No matching UI element found.", data, snapshot) : ok(data);
        } catch (Throwable t) {
            LogUtils.e(TAG, "doFindElements failed", t);
            return error("find_elements failed: " + t.getMessage(), null);
        }
    }

    private JSONObject doFindAndTap(JSONObject params) {
        return doFindAndPress(params, false);
    }

    private JSONObject doFindAndLongPress(JSONObject params) {
        return doFindAndPress(params, true);
    }

    private JSONObject doFindAndPress(JSONObject params, boolean isLongPress) {
        String text = optString(params, "text");
        String resourceId = optString(params, "resourceId");
        String contentDesc = optString(params, "contentDesc");
        String className = optString(params, "className");
        Integer durationValue = optInt(params, "duration");
        int duration = durationValue != null ? Math.max(50, durationValue) : 500;
        boolean topWindowOnly = optBoolean(params, "topWindowOnly", true);
        String actionName = isLongPress ? "find_and_long_press" : "find_and_tap";

        try {
            DragonflyHierarchySource.Snapshot snapshot = hierarchySource.capture(topWindowOnly);
            ElementFinder elementFinder = new ElementFinder(snapshot);
            List<MatchedElement> matches = elementFinder.find(text, resourceId, contentDesc, className, topWindowOnly);
            if (matches.isEmpty()) {
                List<MatchedElement> candidates = elementFinder.findClickableCandidates(5, topWindowOnly);
                JSONObject data = withWarnings(buildElementsData(candidates), snapshot);
                data.put("matchCount", 0);
                return missingElement("No matching UI element found.", data, snapshot);
            }
            if (matches.size() > 1) {
                JSONObject data = withWarnings(buildElementsData(matches), snapshot);
                return error("Multiple elements matched (" + matches.size() + "). Use coordinate mode to tap.", data);
            }

            MatchedElement target = matches.get(0);
            boolean pressed = isLongPress ? viewTapper.longPress(target, duration) : viewTapper.tap(target);
            JSONObject data = new JSONObject();
            data.put(isLongPress ? "longPressed" : "tapped", pressed);
            data.put("matchCount", 1);
            data.put("x", target.centerX);
            data.put("y", target.centerY);
            data.put("matchedElement", target.toMatchedElementJson());
            withWarnings(data, snapshot);
            if (isLongPress) {
                data.put("duration", duration);
            }

            if (!pressed) {
                String failedAction = isLongPress ? "long press" : "tap";
                return error(actionName + " matched but " + failedAction + " dispatch failed.", data);
            }
            return ok(data);
        } catch (Throwable t) {
            LogUtils.e(TAG, "doFindAndPress failed", t);
            return error(actionName + " failed: " + t.getMessage(), null);
        }
    }

    private JSONObject doTapCoordinate(JSONObject params) {
        Integer x = optInt(params, "x");
        Integer y = optInt(params, "y");
        if (x == null || y == null) {
            return error("tap_coordinate requires x and y.", null);
        }

        try {
            boolean tapped = viewTapper.tapCoordinate(hierarchySource.capture(false).rootViews(), x, y);
            JSONObject data = new JSONObject();
            data.put("x", x);
            data.put("y", y);
            data.put("tapped", tapped);
            if (!tapped) {
                return error("tap_coordinate dispatch failed.", data);
            }
            return ok(data);
        } catch (Throwable t) {
            LogUtils.e(TAG, "doTapCoordinate failed", t);
            return error("tap_coordinate failed: " + t.getMessage(), null);
        }
    }

    private JSONObject doVerify(JSONObject params) {
        try {
            DragonflyHierarchySource.Snapshot snapshot = hierarchySource.capture(true);
            LayoutVerifier layoutVerifier = new LayoutVerifier(
                new ElementFinder(snapshot),
                android.content.res.Resources.getSystem().getDisplayMetrics()
            );
            return withWarnings(layoutVerifier.verify(params), snapshot);
        } catch (Throwable t) {
            LogUtils.e(TAG, "doVerify failed", t);
            return error("verify failed: " + t.getMessage(), null);
        }
    }

    private JSONObject doEvalView(JSONObject params) {
        try {
            JSONObject targetObj = params.optJSONObject("target");
            if (targetObj == null) {
                return error("eval_view requires 'target' selector.", null);
            }

            String text = optString(targetObj, "text");
            String resourceId = optString(targetObj, "resourceId");
            String contentDesc = optString(targetObj, "contentDesc");
            String className = optString(targetObj, "className");

            JSONArray expressions = params.optJSONArray("expressions");
            if (expressions == null || expressions.length() == 0) {
                return error("eval_view requires non-empty 'expressions' array.", null);
            }

            DragonflyHierarchySource.Snapshot snapshot = hierarchySource.capture(true);
            ElementFinder elementFinder = new ElementFinder(snapshot);
            List<MatchedElement> matches = elementFinder.findInspectable(
                text, resourceId, contentDesc, className, true);

            if (matches.isEmpty()) {
                List<MatchedElement> candidates = elementFinder.findClickableCandidates(5, true);
                JSONObject data = new JSONObject();
                JSONArray candidatesArray = new JSONArray();
                for (MatchedElement c : candidates) {
                    candidatesArray.put(c.toMatchedElementJson());
                }
                data.put("candidates", candidatesArray);
                return missingElement("No matching element found for selector {"
                    + describeSelector(targetObj) + "}.", withWarnings(data, snapshot), snapshot);
            }
            if (matches.size() > 1) {
                JSONObject data = new JSONObject();
                JSONArray matchesArray = new JSONArray();
                for (MatchedElement m : matches) {
                    matchesArray.put(m.toMatchedElementJson());
                }
                data.put("matchCount", matches.size());
                data.put("matches", matchesArray);
                withWarnings(data, snapshot);
                return error("Multiple elements matched (" + matches.size()
                    + "). Narrow the selector or add className.", data);
            }

            MatchedElement target = matches.get(0);
            Object inspectTarget = target.inspectTarget();
            if (inspectTarget == null) {
                return error("Matched element has no inspectable runtime object.", null);
            }

            JSONArray values = new JSONArray();
            for (int i = 0; i < expressions.length(); i++) {
                String expr = expressions.getString(i);
                JSONObject entry = new JSONObject();
                entry.put("expression", expr);
                try {
                    ViewExpressionEvaluator.Result result =
                        ViewExpressionEvaluator.evaluate(inspectTarget, expr);
                    entry.put("value", result.jsonValue == null
                        ? JSONObject.NULL : result.jsonValue);
                    entry.put("type", result.typeName);
                } catch (Exception e) {
                    entry.put("value", JSONObject.NULL);
                    entry.put("type", "error");
                    entry.put("error", e.getClass().getSimpleName()
                        + ": " + e.getMessage());
                }
                values.put(entry);
            }

            JSONObject data = new JSONObject();
            data.put("className", inspectTarget.getClass().getName());
            data.put("resourceId", ViewNode.shortenId(target.resourceId));
            data.put("density", android.content.res.Resources.getSystem()
                .getDisplayMetrics().density);
            JSONObject source = target.sourceLocationJson();
            if (source != null) {
                data.put("source", source);
            }
            data.put("values", values);
            withWarnings(data, snapshot);
            return ok(data);

        } catch (Throwable t) {
            LogUtils.e(TAG, "doEvalView failed", t);
            return error("eval_view failed: " + t.getMessage(), null);
        }
    }

    private String describeSelector(JSONObject selector) {
        StringBuilder sb = new StringBuilder();
        String rid = optString(selector, "resourceId");
        String txt = optString(selector, "text");
        String cd = optString(selector, "contentDesc");
        String cn = optString(selector, "className");
        if (rid != null) sb.append("resourceId='").append(rid).append("'");
        if (txt != null) {
            if (sb.length() > 0) sb.append(", ");
            sb.append("text='").append(txt).append("'");
        }
        if (cd != null) {
            if (sb.length() > 0) sb.append(", ");
            sb.append("contentDesc='").append(cd).append("'");
        }
        if (cn != null) {
            if (sb.length() > 0) sb.append(", ");
            sb.append("className='").append(cn).append("'");
        }
        return sb.toString();
    }

    private JSONObject withWarnings(JSONObject data, DragonflyHierarchySource.Snapshot snapshot) throws Exception {
        List<String> warnings = snapshot.warnings();
        if (!warnings.isEmpty()) data.put("warnings", new JSONArray(warnings));
        return data;
    }

    private JSONObject missingElement(String message, JSONObject data, DragonflyHierarchySource.Snapshot snapshot) {
        List<String> warnings = snapshot.warnings();
        if (warnings.isEmpty()) return error(message, data);
        return error("UI_HIERARCHY_INCOMPLETE: " + TextUtils.join("; ", warnings), data);
    }

    private JSONObject buildElementsData(List<MatchedElement> matches) throws Exception {
        JSONObject data = new JSONObject();
        JSONArray elements = new JSONArray();
        for (MatchedElement match : matches) {
            elements.put(match.toMatchedElementJson());
        }
        data.put("matchCount", matches.size());
        data.put("elements", elements);
        return data;
    }

    private JSONObject buildFindElementsData(List<MatchedElement> matches, int maxResults) throws Exception {
        JSONObject data = new JSONObject();
        JSONArray elements = new JSONArray();
        int returnedCount = Math.min(matches.size(), maxResults);
        for (int index = 0; index < returnedCount; index++) {
            elements.put(matches.get(index).toMatchedElementJson());
        }
        data.put("matchCount", matches.size());
        data.put("returnedCount", returnedCount);
        data.put("truncated", returnedCount < matches.size());
        data.put("density", android.content.res.Resources.getSystem().getDisplayMetrics().density);
        data.put("elements", elements);
        return data;
    }

    private String optString(JSONObject params, String key) {
        Object value = params.opt(key);
        if (value == null || value == JSONObject.NULL) {
            return null;
        }
        String str = String.valueOf(value).trim();
        return str.isEmpty() ? null : str;
    }

    private boolean optBoolean(JSONObject params, String key, boolean defaultValue) {
        Object value = params.opt(key);
        if (value == null || value == JSONObject.NULL) {
            return defaultValue;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private Integer optInt(JSONObject params, String key) {
        Object value = params.opt(key);
        if (value == null || value == JSONObject.NULL) {
            return null;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (Throwable ignore) {
            return null;
        }
    }

    private JSONObject ok(JSONObject data) {
        JSONObject response = new JSONObject();
        try {
            response.put("status", "ok");
            response.put("version", PROTOCOL_VERSION);
            response.put("data", data != null ? data : new JSONObject());
        } catch (Throwable t) {
            LogUtils.e(TAG, "build ok response failed", t);
        }
        return response;
    }

    private JSONObject error(String message, JSONObject data) {
        JSONObject response = new JSONObject();
        try {
            response.put("status", "error");
            response.put("version", PROTOCOL_VERSION);
            response.put("message", message != null ? message : "Unknown error");
            if (data != null) {
                response.put("data", data);
            }
        } catch (Throwable t) {
            LogUtils.e(TAG, "build error response failed", t);
        }
        return response;
    }

    private void closeQuietly(LocalSocket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (Throwable ignore) {
        }
    }
}
