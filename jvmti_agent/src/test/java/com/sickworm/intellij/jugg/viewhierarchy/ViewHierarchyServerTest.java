package com.sickworm.intellij.jugg.viewhierarchy;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.res.Resources;
import android.os.Handler;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.View;

import com.sickworm.intellij.jugg.internal.dragonfly.node.HierarchyNode;
import com.sickworm.intellij.jugg.viewhierarchy.probe.ProbeDexExecutor;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class ViewHierarchyServerTest {

    private MockedStatic<TextUtils> textUtilsMock;
    private MockedStatic<Resources> resourcesMock;

    private Context appContext;
    private Handler mainHandler;
    private DragonflyHierarchySource hierarchySource;
    private ViewTapper viewTapper;
    private ViewHierarchyServer server;
    private Method dispatchRequestMethod;
    private Method dispatchRequestWithPeerMethod;

    @Before
    public void setUp() throws Exception {
        textUtilsMock = Mockito.mockStatic(TextUtils.class);
        textUtilsMock.when(() -> TextUtils.isEmpty(Mockito.any())).thenAnswer(invocation -> {
            CharSequence value = invocation.getArgument(0);
            return value == null || value.length() == 0;
        });
        textUtilsMock.when(() -> TextUtils.join(Mockito.any(), Mockito.any(Iterable.class)))
            .thenAnswer(invocation -> {
                CharSequence delimiter = invocation.getArgument(0);
                Iterable<?> tokens = invocation.getArgument(1);
                StringBuilder sb = new StringBuilder();
                boolean first = true;
                for (Object token : tokens) {
                    if (!first) {
                        sb.append(delimiter);
                    }
                    sb.append(token);
                    first = false;
                }
                return sb.toString();
            });

        DisplayMetrics metrics = new DisplayMetrics();
        metrics.density = 2.0f;
        metrics.scaledDensity = 2.0f;
        metrics.widthPixels = 1080;
        metrics.heightPixels = 2400;
        Resources mockResources = Mockito.mock(Resources.class);
        Mockito.when(mockResources.getDisplayMetrics()).thenReturn(metrics);
        resourcesMock = Mockito.mockStatic(Resources.class);
        resourcesMock.when(Resources::getSystem).thenReturn(mockResources);

        mainHandler = Mockito.mock(Handler.class);
        Mockito.when(mainHandler.post(Mockito.any(Runnable.class))).thenAnswer(invocation -> {
            Runnable runnable = invocation.getArgument(0);
            runnable.run();
            return true;
        });

        hierarchySource = Mockito.mock(DragonflyHierarchySource.class);
        Mockito.when(hierarchySource.prepareCompose()).thenReturn(null);
        viewTapper = Mockito.mock(ViewTapper.class);

        Constructor<ViewHierarchyServer> ctor =
            ViewHierarchyServer.class.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        appContext = Mockito.mock(Context.class);
        server = ctor.newInstance(appContext);
        setPrivateField(server, "mainHandler", mainHandler);
        setPrivateField(server, "hierarchySource", hierarchySource);
        setPrivateField(server, "viewTapper", viewTapper);

        dispatchRequestMethod =
            ViewHierarchyServer.class.getDeclaredMethod("dispatchRequest", String.class);
        dispatchRequestMethod.setAccessible(true);
        dispatchRequestWithPeerMethod =
            ViewHierarchyServer.class.getDeclaredMethod("dispatchRequest", String.class, int.class);
        dispatchRequestWithPeerMethod.setAccessible(true);
    }

    @After
    public void tearDown() {
        if (resourcesMock != null) {
            resourcesMock.close();
        }
        if (textUtilsMock != null) {
            textUtilsMock.close();
        }
    }

    @Test
    public void dispatchRequest_rejectsEmptyMalformedAndUnsupportedActions() throws Exception {
        JSONObject emptyResp = dispatch("");
        Assert.assertEquals("error", emptyResp.getString("status"));
        Assert.assertEquals("1.3", emptyResp.getString("version"));
        Assert.assertEquals("Empty request.", emptyResp.getString("message"));

        JSONObject nullResp = dispatch(null);
        Assert.assertEquals("error", nullResp.getString("status"));
        Assert.assertEquals("Empty request.", nullResp.getString("message"));

        JSONObject malformedResp = dispatch("{not-json");
        Assert.assertEquals("error", malformedResp.getString("status"));
        Assert.assertTrue(malformedResp.getString("message").startsWith("Malformed request:"));

        JSONObject unsupportedResp = dispatch("{\"action\":\"unknown_op\"}");
        Assert.assertEquals("error", unsupportedResp.getString("status"));
        Assert.assertEquals("Unsupported action: unknown_op", unsupportedResp.getString("message"));
    }

    @Test
    public void dispatchRequest_routesLayoutDumpWithNullParamsDefaulting() throws Exception {
        JSONObject dumpPayload = new JSONObject().put("windows", new JSONArray());
        Mockito.when(hierarchySource.dumpWindowsJson(null, false, true)).thenReturn(dumpPayload);

        JSONObject resp = dispatch("{\"action\":\"layout_dump\"}");

        Assert.assertEquals("ok", resp.getString("status"));
        Assert.assertEquals("1.3", resp.getString("version"));
        Assert.assertSame(dumpPayload, resp.getJSONObject("data"));
        Mockito.verify(hierarchySource).dumpWindowsJson(null, false, true);
    }

    @Test
    public void doFindElements_clampsMaxResultsAndSwitchesVisibleOnlyAndPropagatesWarnings() throws Exception {
        List<HierarchyNode> manyButtons = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            manyButtons.add(node("android.widget.Button", properties(
                "text", "Item",
                "bounds", "0," + (i * 10) + ",100," + ((i + 1) * 10),
                "clickable", "true"
            )));
        }
        manyButtons.add(node("android.widget.Button", properties(
            "text", "HiddenItem",
            "visibility", "gone",
            "bounds", "0,0,0,0"
        )));
        DragonflyHierarchySource.Snapshot richSnapshot = buildSnapshot(
            node("Root", properties("bounds", "0,0,500,500"), manyButtons.toArray(new HierarchyNode[0]))
        );
        Mockito.when(hierarchySource.capture(true)).thenReturn(richSnapshot);

        // maxResults = 0 clamps to 1 and sets truncated = true.
        JSONObject clampedLow = dispatch(
            "{\"action\":\"find_elements\",\"params\":{\"text\":\"Item\",\"maxResults\":0}}"
        );
        Assert.assertEquals("ok", clampedLow.getString("status"));
        JSONObject lowData = clampedLow.getJSONObject("data");
        Assert.assertEquals(12, lowData.getInt("matchCount"));
        Assert.assertEquals(1, lowData.getInt("returnedCount"));
        Assert.assertTrue(lowData.getBoolean("truncated"));
        Assert.assertEquals(2.0, lowData.getDouble("density"), 0.001);

        // Default maxResults = 10 truncates 12 matches to 10.
        JSONObject defaultResp = dispatch(
            "{\"action\":\"find_elements\",\"params\":{\"text\":\"Item\"}}"
        );
        Assert.assertEquals(10, defaultResp.getJSONObject("data").getInt("returnedCount"));
        Assert.assertTrue(defaultResp.getJSONObject("data").getBoolean("truncated"));

        // maxResults = 500 clamps to 100 and returns all 12 without truncation.
        JSONObject clampedHigh = dispatch(
            "{\"action\":\"find_elements\",\"params\":{\"text\":\"Item\",\"maxResults\":500}}"
        );
        Assert.assertEquals(12, clampedHigh.getJSONObject("data").getInt("returnedCount"));
        Assert.assertFalse(clampedHigh.getJSONObject("data").getBoolean("truncated"));

        // visibleOnly=true filters out gone elements, visibleOnly=false finds inspectable gone elements.
        JSONObject visibleOnlyResp = dispatch(
            "{\"action\":\"find_elements\",\"params\":{\"text\":\"HiddenItem\",\"visibleOnly\":true}}"
        );
        Assert.assertEquals("ok", visibleOnlyResp.getString("status"));
        Assert.assertEquals(0, visibleOnlyResp.getJSONObject("data").getInt("matchCount"));

        JSONObject inspectableResp = dispatch(
            "{\"action\":\"find_elements\",\"params\":{\"text\":\"HiddenItem\",\"visibleOnly\":false}}"
        );
        Assert.assertEquals("ok", inspectableResp.getString("status"));
        Assert.assertEquals(1, inspectableResp.getJSONObject("data").getInt("matchCount"));

        // Empty match with snapshot warnings returns UI_HIERARCHY_INCOMPLETE error and warnings array.
        DragonflyHierarchySource.Snapshot warningSnapshot = buildSnapshot(
            node("Root", properties("bounds", "0,0,500,500"),
                node("ComposeView", properties("error", "Compose tooling unavailable")))
        );
        Mockito.when(hierarchySource.capture(true)).thenReturn(warningSnapshot);

        JSONObject incompleteResp = dispatch(
            "{\"action\":\"find_elements\",\"params\":{\"text\":\"Missing\"}}"
        );
        Assert.assertEquals("error", incompleteResp.getString("status"));
        Assert.assertTrue(incompleteResp.getString("message").contains("UI_HIERARCHY_INCOMPLETE"));
        Assert.assertTrue(incompleteResp.getString("message").contains("Compose tooling unavailable"));
        Assert.assertEquals(
            "Compose tooling unavailable",
            incompleteResp.getJSONObject("data").getJSONArray("warnings").getString(0)
        );
    }

    @Test
    public void doFindAndPress_handlesZeroMultipleSingleDispatchFailureAndDurationClamp() throws Exception {
        // 0 match without warnings returns standard missing error plus clickable candidates.
        DragonflyHierarchySource.Snapshot singleClickable = buildSnapshot(
            node("Root", properties("bounds", "0,0,400,400"),
                node("android.widget.Button", properties(
                    "id", "com.example:id/btn_ok",
                    "text", "Confirm",
                    "bounds", "10,20,110,80",
                    "clickable", "true"
                )))
        );
        Mockito.when(hierarchySource.capture(true)).thenReturn(singleClickable);

        JSONObject notFound = dispatch(
            "{\"action\":\"find_and_tap\",\"params\":{\"text\":\"NonExistent\"}}"
        );
        Assert.assertEquals("error", notFound.getString("status"));
        Assert.assertEquals("No matching UI element found.", notFound.getString("message"));
        Assert.assertEquals(0, notFound.getJSONObject("data").getInt("matchCount"));
        Assert.assertEquals(1, notFound.getJSONObject("data").getJSONArray("elements").length());

        // 0 match with warnings returns UI_HIERARCHY_INCOMPLETE.
        DragonflyHierarchySource.Snapshot warningSnapshot = buildSnapshot(
            node("Root", properties("bounds", "0,0,400,400"),
                node("ComposeView", properties("error", "Semantics tree missing")))
        );
        Mockito.when(hierarchySource.capture(true)).thenReturn(warningSnapshot);
        JSONObject warningNotFound = dispatch(
            "{\"action\":\"find_and_tap\",\"params\":{\"text\":\"Confirm\"}}"
        );
        Assert.assertEquals("error", warningNotFound.getString("status"));
        Assert.assertTrue(warningNotFound.getString("message").startsWith("UI_HIERARCHY_INCOMPLETE:"));

        // Multiple matches return error with all matched elements.
        DragonflyHierarchySource.Snapshot duplicateSnapshot = buildSnapshot(
            node("Root", properties("bounds", "0,0,400,400"),
                node("android.widget.Button", properties("text", "Dup", "bounds", "0,0,50,50")),
                node("android.widget.Button", properties("text", "Dup", "bounds", "60,0,110,50")))
        );
        Mockito.when(hierarchySource.capture(true)).thenReturn(duplicateSnapshot);
        JSONObject multiResp = dispatch(
            "{\"action\":\"find_and_tap\",\"params\":{\"text\":\"Dup\"}}"
        );
        Assert.assertEquals("error", multiResp.getString("status"));
        Assert.assertTrue(multiResp.getString("message").contains("Multiple elements matched (2)"));
        Assert.assertEquals(2, multiResp.getJSONObject("data").getInt("matchCount"));

        // Single match long press clamps duration < 50 up to 50 and reports dispatch failure while keeping data.
        Mockito.when(hierarchySource.capture(true)).thenReturn(singleClickable);
        Mockito.when(viewTapper.longPress(Mockito.any(MatchedElement.class), Mockito.eq(50L)))
            .thenReturn(false);

        JSONObject failedLongPress = dispatch(
            "{\"action\":\"find_and_long_press\",\"params\":{\"text\":\"Confirm\",\"duration\":10}}"
        );
        Assert.assertEquals("error", failedLongPress.getString("status"));
        Assert.assertTrue(failedLongPress.getString("message").contains("long press dispatch failed"));
        JSONObject failData = failedLongPress.getJSONObject("data");
        Assert.assertFalse(failData.getBoolean("longPressed"));
        Assert.assertEquals(50, failData.getInt("duration"));
        Assert.assertEquals(60, failData.getInt("x"));
        Assert.assertEquals(50, failData.getInt("y"));
        Assert.assertEquals("Confirm", failData.getJSONObject("matchedElement").getString("text"));

        // Default long press duration is 500ms when omitted, and returns ok when dispatched.
        Mockito.when(viewTapper.longPress(Mockito.any(MatchedElement.class), Mockito.eq(500L)))
            .thenReturn(true);
        JSONObject okLongPress = dispatch(
            "{\"action\":\"find_and_long_press\",\"params\":{\"text\":\"Confirm\"}}"
        );
        Assert.assertEquals("ok", okLongPress.getString("status"));
        Assert.assertTrue(okLongPress.getJSONObject("data").getBoolean("longPressed"));
        Assert.assertEquals(500, okLongPress.getJSONObject("data").getInt("duration"));
    }

    @Test
    public void doTapCoordinate_validatesCoordinatesParsesStringNumbersAndCapturesAllWindows() throws Exception {
        JSONObject missingResp = dispatch("{\"action\":\"tap_coordinate\",\"params\":{\"x\":120}}");
        Assert.assertEquals("error", missingResp.getString("status"));
        Assert.assertEquals("tap_coordinate requires x and y.", missingResp.getString("message"));

        DragonflyHierarchySource.Snapshot snapshot = DragonflyHierarchySource.Snapshot.empty();
        Mockito.when(hierarchySource.capture(false)).thenReturn(snapshot);
        Mockito.when(viewTapper.tapCoordinate(Mockito.anyList(), Mockito.eq(120), Mockito.eq(340)))
            .thenReturn(true);

        JSONObject okResp = dispatch(
            "{\"action\":\"tap_coordinate\",\"params\":{\"x\":\"120\",\"y\":\"340\"}}"
        );
        Assert.assertEquals("ok", okResp.getString("status"));
        Assert.assertEquals(120, okResp.getJSONObject("data").getInt("x"));
        Assert.assertEquals(340, okResp.getJSONObject("data").getInt("y"));
        Assert.assertTrue(okResp.getJSONObject("data").getBoolean("tapped"));
        Mockito.verify(hierarchySource).capture(false);

        Mockito.when(viewTapper.tapCoordinate(Mockito.anyList(), Mockito.eq(50), Mockito.eq(60)))
            .thenReturn(false);
        JSONObject failResp = dispatch(
            "{\"action\":\"tap_coordinate\",\"params\":{\"x\":50,\"y\":60}}"
        );
        Assert.assertEquals("error", failResp.getString("status"));
        Assert.assertEquals("tap_coordinate dispatch failed.", failResp.getString("message"));
        Assert.assertFalse(failResp.getJSONObject("data").getBoolean("tapped"));
    }

    @Test
    public void doVerify_returnsVerifierResultWithSnapshotWarnings() throws Exception {
        DragonflyHierarchySource.Snapshot snapshot = buildSnapshot(
            node("Root", properties("bounds", "0,0,400,400"),
                node("android.widget.TextView", properties(
                    "id", "com.example:id/title",
                    "text", "Hello",
                    "bounds", "0,0,200,80"
                )),
                node("ComposeView", properties("error", "Partial compose warning")))
        );
        Mockito.when(hierarchySource.capture(true)).thenReturn(snapshot);

        JSONObject resp = dispatch(
            "{\"action\":\"verify\",\"params\":{\"target\":{\"text\":\"Hello\"},"
                + "\"assert\":{\"property\":\"text\",\"op\":\"eq\",\"value\":\"Hello\"}}}"
        );
        Assert.assertEquals("ok", resp.getString("status"));
        Assert.assertEquals("PASS", resp.getJSONObject("data").getString("result"));
        Assert.assertEquals("Partial compose warning", resp.getJSONArray("warnings").getString(0));
    }

    @Test
    public void doEvalView_validatesInputsAndKeepsOkStatusOnPartialExpressionFailure() throws Exception {
        JSONObject missingTarget = dispatch(
            "{\"action\":\"eval_view\",\"params\":{\"expressions\":[\"getName()\"]}}"
        );
        Assert.assertEquals("error", missingTarget.getString("status"));
        Assert.assertEquals("eval_view requires 'target' selector.", missingTarget.getString("message"));

        JSONObject emptyExpressions = dispatch(
            "{\"action\":\"eval_view\",\"params\":{\"target\":{\"text\":\"Hello\"},\"expressions\":[]}}"
        );
        Assert.assertEquals("error", emptyExpressions.getString("status"));
        Assert.assertEquals(
            "eval_view requires non-empty 'expressions' array.",
            emptyExpressions.getString("message")
        );

        DragonflyHierarchySource.Snapshot singleSnapshot = buildSnapshot(
            node("Root", properties("bounds", "0,0,400,400"),
                node("android.widget.TextView", properties(
                    "id", "com.example:id/title",
                    "text", "Hello",
                    "bounds", "0,0,200,80"
                )))
        );
        Mockito.when(hierarchySource.capture(true)).thenReturn(singleSnapshot);

        // 0 match includes selector description.
        JSONObject zeroMatch = dispatch(
            "{\"action\":\"eval_view\",\"params\":{\"target\":{\"text\":\"Absent\"},\"expressions\":[\"getName()\"]}}"
        );
        Assert.assertEquals("error", zeroMatch.getString("status"));
        Assert.assertTrue(zeroMatch.getString("message").contains("text='Absent'"));

        // Single match evaluates valid getter and records error entry for blocked/invalid expression without failing request.
        JSONObject evalResp = dispatch(
            "{\"action\":\"eval_view\",\"params\":{\"target\":{\"text\":\"Hello\"},"
                + "\"expressions\":[\"getName()\",\"setForbidden()\"]}}"
        );
        Assert.assertEquals("ok", evalResp.getString("status"));
        JSONObject data = evalResp.getJSONObject("data");
        Assert.assertEquals("title", data.getString("resourceId"));
        Assert.assertEquals(2.0, data.getDouble("density"), 0.001);

        JSONArray values = data.getJSONArray("values");
        Assert.assertEquals(2, values.length());
        Assert.assertEquals("android.widget.TextView", values.getJSONObject(0).getString("value"));
        Assert.assertEquals("string", values.getJSONObject(0).getString("type"));
        Assert.assertEquals("error", values.getJSONObject(1).getString("type"));
        Assert.assertTrue(values.getJSONObject(1).getString("error").contains("EvalException"));

        // Multiple matches return error with matchCount and matches array.
        DragonflyHierarchySource.Snapshot multiSnapshot = buildSnapshot(
            node("Root", properties("bounds", "0,0,400,400"),
                node("android.widget.TextView", properties("text", "Hello", "bounds", "0,0,100,40")),
                node("android.widget.TextView", properties("text", "Hello", "bounds", "0,50,100,90")))
        );
        Mockito.when(hierarchySource.capture(true)).thenReturn(multiSnapshot);
        JSONObject multiResp = dispatch(
            "{\"action\":\"eval_view\",\"params\":{\"target\":{\"text\":\"Hello\"},\"expressions\":[\"getName()\"]}}"
        );
        Assert.assertEquals("error", multiResp.getString("status"));
        Assert.assertTrue(multiResp.getString("message").contains("Multiple elements matched (2)"));
        Assert.assertEquals(2, multiResp.getJSONObject("data").getInt("matchCount"));
    }

    @Test
    public void runOnMainThread_yieldsFrameWhenComposePreparedAndCleansUpAfterExecution() throws Exception {
        View composeRoot = Mockito.mock(View.class);
        Mockito.when(hierarchySource.prepareCompose()).thenReturn(composeRoot);
        Mockito.doAnswer(invocation -> {
            Runnable afterFrame = invocation.getArgument(0);
            afterFrame.run();
            return null;
        }).when(composeRoot).postOnAnimation(Mockito.any(Runnable.class));

        JSONObject dumpPayload = new JSONObject().put("windows", new JSONArray());
        Mockito.when(hierarchySource.dumpWindowsJson(null, false, true)).thenReturn(dumpPayload);

        JSONObject resp = dispatch("{\"action\":\"layout_dump\"}");

        Assert.assertEquals("ok", resp.getString("status"));
        Mockito.verify(composeRoot).requestLayout();
        Mockito.verify(composeRoot).invalidate();
        ArgumentCaptor<Runnable> afterFrameCaptor = ArgumentCaptor.forClass(Runnable.class);
        Mockito.verify(composeRoot).postOnAnimation(afterFrameCaptor.capture());
        Mockito.verify(composeRoot).removeCallbacks(afterFrameCaptor.getValue());
    }

    @Test
    public void runOnMainThread_preservesInterruptFlagAndCleansUpCallbacksWhenInterrupted() throws Exception {
        View composeRoot = Mockito.mock(View.class);
        CountDownLatch postedLatch = new CountDownLatch(1);
        Mockito.when(hierarchySource.prepareCompose()).thenReturn(composeRoot);
        // Post start inline so composeRoot.postOnAnimation registers afterFrame, then wait without firing afterFrame.
        Mockito.doAnswer(invocation -> {
            postedLatch.countDown();
            return null;
        }).when(composeRoot).postOnAnimation(Mockito.any(Runnable.class));

        AtomicReference<JSONObject> resultRef = new AtomicReference<>();
        AtomicReference<Boolean> interruptedAfterCall = new AtomicReference<>(false);
        Thread worker = new Thread(() -> {
            try {
                resultRef.set(dispatch("{\"action\":\"layout_dump\"}"));
                interruptedAfterCall.set(Thread.currentThread().isInterrupted());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        worker.start();
        Assert.assertTrue(postedLatch.await(2, TimeUnit.SECONDS));
        worker.interrupt();
        worker.join(2000);

        Assert.assertFalse(worker.isAlive());
        Assert.assertTrue(interruptedAfterCall.get());
        Assert.assertEquals("error", resultRef.get().getString("status"));
        Assert.assertEquals("Main thread operation interrupted.", resultRef.get().getString("message"));
        Mockito.verify(mainHandler, Mockito.atLeast(2)).removeCallbacks(Mockito.any(Runnable.class));
        Mockito.verify(composeRoot).removeCallbacks(Mockito.any(Runnable.class));
    }

    @Test
    public void execDex_enforcesDebuggableFlagPeerUidAndPayloadGuards() throws Exception {
        ApplicationInfo releaseInfo = new ApplicationInfo();
        releaseInfo.flags = 0;
        Mockito.when(appContext.getApplicationInfo()).thenReturn(releaseInfo);

        JSONObject nonDebuggable = dispatchWithPeer(
            "{\"action\":\"exec_dex\",\"params\":{\"dexBase64\":\"ZGV4Cg==\",\"className\":\"Test\"}}",
            2000
        );
        Assert.assertEquals("error", nonDebuggable.getString("status"));
        Assert.assertTrue(nonDebuggable.getString("message").contains("debuggable"));

        ApplicationInfo debugInfo = new ApplicationInfo();
        debugInfo.flags = ApplicationInfo.FLAG_DEBUGGABLE;
        Mockito.when(appContext.getApplicationInfo()).thenReturn(debugInfo);

        JSONObject unauthorizedPeer = dispatchWithPeer(
            "{\"action\":\"exec_dex\",\"params\":{\"dexBase64\":\"ZGV4Cg==\",\"className\":\"Test\"}}",
            10123
        );
        Assert.assertEquals("error", unauthorizedPeer.getString("status"));
        Assert.assertTrue(unauthorizedPeer.getString("message").contains("unauthorized peer uid"));

        JSONObject badThread = dispatchWithPeer(
            "{\"action\":\"exec_dex\",\"params\":{\"dexBase64\":\"ZGV4Cg==\",\"className\":\"Test\",\"thread\":\"io\"}}",
            2000
        );
        Assert.assertEquals("error", badThread.getString("status"));
        Assert.assertTrue(badThread.getString("message").contains("invalid thread mode"));

        String oversized = Base64.getEncoder().encodeToString(new byte[ProbeDexExecutor.MAX_DEX_BYTES + 1]);
        JSONObject tooLarge = dispatchWithPeer(
            "{\"action\":\"exec_dex\",\"params\":{\"dexBase64\":\"" + oversized + "\",\"className\":\"Test\"}}",
            2000
        );
        Assert.assertEquals("error", tooLarge.getString("status"));
        Assert.assertTrue(tooLarge.getString("message").contains("exceeds limit"));

        JSONObject invalidMagic = dispatchWithPeer(
            "{\"action\":\"exec_dex\",\"params\":{\"dexBase64\":\""
                + Base64.getEncoder().encodeToString(new byte[] {1, 2, 3, 4})
                + "\",\"className\":\"Test\"}}",
            2000
        );
        Assert.assertEquals("error", invalidMagic.getString("status"));
        Assert.assertTrue(invalidMagic.getString("message").contains("Invalid DEX magic"));
    }

    @Test
    public void probeActions_enforceDebuggablePeerUidAndBypassMainThread() throws Exception {
        ApplicationInfo releaseInfo = new ApplicationInfo();
        releaseInfo.flags = 0;
        Mockito.when(appContext.getApplicationInfo()).thenReturn(releaseInfo);

        JSONObject nonDebuggable = dispatchWithPeer("{\"action\":\"probe_status\"}", 2000);
        Assert.assertEquals("error", nonDebuggable.getString("status"));
        Assert.assertEquals("1.3", nonDebuggable.getString("version"));
        Assert.assertTrue(nonDebuggable.getString("message").contains("debuggable"));

        ApplicationInfo debugInfo = new ApplicationInfo();
        debugInfo.flags = ApplicationInfo.FLAG_DEBUGGABLE;
        Mockito.when(appContext.getApplicationInfo()).thenReturn(debugInfo);

        JSONObject unauthorized = dispatchWithPeer("{\"action\":\"probe_list\"}", 10123);
        Assert.assertEquals("error", unauthorized.getString("status"));
        Assert.assertTrue(unauthorized.getString("message").contains("unauthorized peer uid"));

        JSONObject statusResp = dispatchWithPeer("{\"action\":\"probe_status\"}", 2000);
        Assert.assertEquals("ok", statusResp.getString("status"));
        Assert.assertEquals("1.3", statusResp.getString("version"));
        Assert.assertTrue(statusResp.getJSONObject("data").has("jvmtiReady"));
        Assert.assertTrue(statusResp.getJSONObject("data").has("abi"));

        JSONObject listResp = dispatchWithPeer("{\"action\":\"probe_list\"}", 2000);
        Assert.assertEquals("ok", listResp.getString("status"));
        Assert.assertTrue(listResp.getJSONObject("data").has("pid"));
        Assert.assertEquals(0, listResp.getJSONObject("data").getJSONArray("probes").length());

        JSONObject clearAll = dispatchWithPeer("{\"action\":\"probe_clear\",\"params\":{\"probeId\":\"all\"}}", 2000);
        Assert.assertEquals("ok", clearAll.getString("status"));
        Assert.assertTrue(clearAll.getJSONObject("data").has("pid"));
        Assert.assertEquals(0, clearAll.getJSONObject("data").getInt("cleared"));

        // Verify probe_* actions never posted onto mainHandler.
        Mockito.verify(mainHandler, Mockito.never()).post(Mockito.any(Runnable.class));
    }

    @Test
    public void execDex_timeoutReportsRunningAndMutationStateAccurately() throws Exception {
        ApplicationInfo debugInfo = new ApplicationInfo();
        debugInfo.flags = ApplicationInfo.FLAG_DEBUGGABLE;
        Mockito.when(appContext.getApplicationInfo()).thenReturn(debugInfo);

        String validMagicBase64 = Base64.getEncoder().encodeToString(new byte[] {'d', 'e', 'x', '\n', '0', '3', '5', 0});

        // 1. Queued main-thread task that never starts before timeout is not marked mutated or running.
        Mockito.when(mainHandler.post(Mockito.any(Runnable.class))).thenReturn(true);
        JSONObject neverStarted = dispatchWithPeer(
            "{\"action\":\"exec_dex\",\"params\":{\"dexBase64\":\"" + validMagicBase64
                + "\",\"className\":\"Test\",\"thread\":\"main\",\"allowWrite\":true,\"timeoutMs\":100}}",
            2000
        );
        Assert.assertEquals("error", neverStarted.getString("status"));
        Assert.assertTrue(neverStarted.getString("message").contains("did not start"));
        JSONObject neverStartedData = neverStarted.getJSONObject("data");
        Assert.assertTrue(neverStartedData.getBoolean("timedOut"));
        Assert.assertFalse(neverStartedData.optBoolean("mayStillBeRunning", false));
        Assert.assertFalse(neverStartedData.getBoolean("processMutated"));

        // 2. Background task that starts and blocks past timeout marks processMutated=true for allowWrite=true.
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Mockito.when(appContext.getClassLoader()).thenAnswer(invocation -> {
            entered.countDown();
            release.await(2, TimeUnit.SECONDS);
            return ViewHierarchyServerTest.class.getClassLoader();
        });
        try {
            JSONObject startedTimeout = dispatchWithPeer(
                "{\"action\":\"exec_dex\",\"params\":{\"dexBase64\":\"" + validMagicBase64
                    + "\",\"className\":\"Test\",\"thread\":\"background\",\"allowWrite\":true,\"timeoutMs\":100}}",
                2000
            );
            Assert.assertTrue(entered.await(2, TimeUnit.SECONDS));
            Assert.assertEquals("error", startedTimeout.getString("status"));
            Assert.assertTrue(startedTimeout.getString("message").contains("may still be running"));
            JSONObject startedData = startedTimeout.getJSONObject("data");
            Assert.assertTrue(startedData.getBoolean("timedOut"));
            Assert.assertTrue(startedData.getBoolean("mayStillBeRunning"));
            Assert.assertTrue(startedData.getBoolean("processMutated"));

            // 3. Subsequent read-only timeout still reports processMutated=true instead of false.
            JSONObject subsequentReadTimeout = dispatchWithPeer(
                "{\"action\":\"exec_dex\",\"params\":{\"dexBase64\":\"" + validMagicBase64
                    + "\",\"className\":\"Test\",\"thread\":\"main\",\"allowWrite\":false,\"timeoutMs\":100}}",
                2000
            );
            Assert.assertEquals("error", subsequentReadTimeout.getString("status"));
            Assert.assertTrue(subsequentReadTimeout.getJSONObject("data").getBoolean("processMutated"));
        } finally {
            release.countDown();
        }
    }

    private JSONObject dispatch(String requestLine) throws Exception {
        return (JSONObject) dispatchRequestMethod.invoke(server, requestLine);
    }

    private JSONObject dispatchWithPeer(String requestLine, int peerUid) throws Exception {
        return (JSONObject) dispatchRequestWithPeerMethod.invoke(server, requestLine, peerUid);
    }

    private static void setPrivateField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static DragonflyHierarchySource.Snapshot buildSnapshot(HierarchyNode root) {
        HierarchyNode window = node("MainActivity", Collections.emptyMap(), root);
        return new DragonflyHierarchySource().buildSnapshot(Collections.singletonList(window));
    }

    private static HierarchyNode node(
        String name,
        Map<String, String> properties,
        HierarchyNode... children
    ) {
        HierarchyNode node = Mockito.mock(HierarchyNode.class);
        Mockito.when(node.getName()).thenReturn(name);
        Mockito.when(node.properties()).thenReturn(properties);
        Mockito.when(node.getChildren()).thenReturn(Arrays.asList(children));
        return node;
    }

    private static Map<String, String> properties(String... values) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < values.length; i += 2) {
            result.put(values[i], values[i + 1]);
        }
        return result;
    }
}
