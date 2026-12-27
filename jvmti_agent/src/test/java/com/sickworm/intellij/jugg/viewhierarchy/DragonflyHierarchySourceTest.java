package com.sickworm.intellij.jugg.viewhierarchy;

import com.sickworm.intellij.jugg.internal.dragonfly.node.HierarchyNode;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;

import java.util.AbstractMap;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class DragonflyHierarchySourceTest {

    @Test
    public void translateComposeBounds_shouldShiftOnlyNonEmptyComposeBounds() {
        ViewNode.Bounds composeBounds = new ViewNode.Bounds();
        composeBounds.left = 20;
        composeBounds.top = 500;
        composeBounds.right = 86;
        composeBounds.bottom = 582;
        DragonflyHierarchySource.translateComposeBounds(composeBounds, true, 10, 128);
        Assert.assertEquals(30, composeBounds.left);
        Assert.assertEquals(628, composeBounds.top);
        Assert.assertEquals(96, composeBounds.right);
        Assert.assertEquals(710, composeBounds.bottom);
        Assert.assertEquals(63, composeBounds.centerX());
        Assert.assertEquals(669, composeBounds.centerY());

        ViewNode.Bounds emptyComposeBounds = new ViewNode.Bounds();
        DragonflyHierarchySource.translateComposeBounds(emptyComposeBounds, true, 10, 128);
        Assert.assertEquals(0, emptyComposeBounds.left);
        Assert.assertEquals(0, emptyComposeBounds.top);
        Assert.assertEquals(0, emptyComposeBounds.right);
        Assert.assertEquals(0, emptyComposeBounds.bottom);

        ViewNode.Bounds androidViewBounds = new ViewNode.Bounds();
        androidViewBounds.left = 40;
        androidViewBounds.top = 700;
        androidViewBounds.right = 140;
        androidViewBounds.bottom = 800;
        DragonflyHierarchySource.translateComposeBounds(androidViewBounds, false, 10, 128);
        Assert.assertEquals(40, androidViewBounds.left);
        Assert.assertEquals(700, androidViewBounds.top);
    }

    @Test
    public void composeSemantics_shouldExposeMergedDescriptionAndPreserveDisabledState() throws Exception {
        ViewNode button = new ViewNode();
        ComposeSemantics.applyProperties(button, Arrays.asList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("OnClick"), new Object()),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("ContentDescription"),
                Arrays.asList("", "Next soundscape"))
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertTrue(button.clickable);
        Assert.assertTrue(button.enabled);
        Assert.assertEquals("Next soundscape", button.contentDesc);

        ComposeSemantics.applyProperties(button, Collections.singletonList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Disabled"), new Object())
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertFalse(button.enabled);
    }

    @Test
    public void composeSemantics_shouldExtractSingleAndMultiSegmentText() throws Exception {
        ViewNode single = new ViewNode();
        ComposeSemantics.applyProperties(single, Collections.singletonList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"),
                Collections.singletonList(new StringBuilder("Play")))
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertEquals("Play", single.text);

        ViewNode merged = new ViewNode();
        ComposeSemantics.applyProperties(merged, Collections.singletonList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"),
                Arrays.asList(null, "", "   ", Integer.valueOf(42), "Save", new StringBuilder("Draft")))
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertEquals("Save Draft", merged.text);
    }

    @Test
    public void composeSemantics_shouldExtractEditableText() throws Exception {
        ViewNode input = new ViewNode();
        ComposeSemantics.applyProperties(input, Collections.singletonList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("EditableText"),
                new StringBuilder("alice@example.com"))
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertEquals("alice@example.com", input.text);
    }

    @Test
    public void composeSemantics_shouldNotOverwriteExistingText() throws Exception {
        ViewNode existing = new ViewNode();
        existing.text = "Dragonfly text";
        ComposeSemantics.applyProperties(existing, Arrays.asList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"),
                Collections.singletonList("Semantics text")),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("EditableText"),
                "Editable text")
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertEquals("Dragonfly text", existing.text);
    }

    @Test
    public void composeSemantics_shouldPreferEditableTextOverTextRegardlessOfOrder() throws Exception {
        ViewNode textFirst = new ViewNode();
        ComposeSemantics.applyProperties(textFirst, Arrays.asList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"),
                Collections.singletonList("Email label")),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("EditableText"),
                new StringBuilder("alice@example.com"))
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertEquals("alice@example.com", textFirst.text);

        ViewNode editableFirst = new ViewNode();
        ComposeSemantics.applyProperties(editableFirst, Arrays.asList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("EditableText"),
                new StringBuilder("alice@example.com")),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"),
                Collections.singletonList("Email label"))
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertEquals("alice@example.com", editableFirst.text);

        ViewNode emptyEditableFallback = new ViewNode();
        ComposeSemantics.applyProperties(emptyEditableFallback, Arrays.asList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("EditableText"), ""),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"),
                Collections.singletonList("Email label"))
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertEquals("Email label", emptyEditableFallback.text);
    }

    @Test
    public void composeSemantics_shouldIgnoreEmptyOrInvalidTextValuesSafely() throws Exception {
        ViewNode node = new ViewNode();
        ComposeSemantics.applyProperties(node, Collections.singletonList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"),
                Collections.singletonList("Ignored"))
        ).iterator(), null);
        Assert.assertEquals("", node.text);

        ComposeSemantics.applyProperties(node, Arrays.asList(
            null,
            new AbstractMap.SimpleImmutableEntry<>(null, "ignored"),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey(null), "ignored"),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"), null),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"), "not-an-iterable"),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"),
                Arrays.asList(null, "", "   ", Integer.valueOf(7))),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("EditableText"), null),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("EditableText"),
                Collections.singletonList("not-a-char-sequence")),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("EditableText"), "")
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertEquals("", node.text);

        ViewNode nullTextNode = new ViewNode();
        nullTextNode.text = null;
        ComposeSemantics.applyProperties(nullTextNode, Arrays.asList(
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("Text"),
                Collections.singletonList("")),
            new AbstractMap.SimpleImmutableEntry<>(new SemanticsKey("EditableText"), "")
        ).iterator(), SemanticsKey.class.getMethod("getName"));
        Assert.assertNull(nullTextNode.text);
    }

    public static final class SemanticsKey {
        private final String name;

        SemanticsKey(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }
    }

    @Test
    public void dump_shouldLimitWarningsToReturnedSubtreeAndVisibility() throws Exception {
        HierarchyNode target = node("Text", properties("id", "target", "text", "Available"));
        HierarchyNode failed = node("ComposeView", properties("error", "Tooling failed", "visibility", "gone"));
        DragonflyHierarchySource.Snapshot snapshot = new DragonflyHierarchySource().buildSnapshot(
            Collections.singletonList(window(node("Root", Collections.emptyMap(), target, failed))));

        Assert.assertFalse(snapshot.toJson("target", false).has("warnings"));
        Assert.assertFalse(snapshot.toJson(null, true).has("warnings"));
        Assert.assertTrue(snapshot.toJson(null, false).has("warnings"));
    }

    @Test
    public void snapshot_shouldPreserveExtractionFailuresAndValidSiblings() throws Exception {
        HierarchyNode failed = node("ComposeView", properties("error", "NoSuchMethodError: tooling"));
        HierarchyNode valid = node("TextView", properties("text", "Available"));
        DragonflyHierarchySource.Snapshot snapshot = new DragonflyHierarchySource().buildSnapshot(
            Collections.singletonList(window(node("Root", Collections.emptyMap(), failed, valid))));

        JSONObject json = snapshot.toJson(null, false);
        Assert.assertEquals("NoSuchMethodError: tooling", json.getJSONArray("windows")
            .getJSONObject(0).getJSONObject("root").getJSONArray("children")
            .getJSONObject(0).getString("message"));
        Assert.assertTrue(json.getJSONArray("warnings").getString(0).contains("tooling"));
        Assert.assertEquals(1, snapshot.find("Available", null, null, null, false).size());
        Assert.assertFalse(json.getBoolean("truncated"));
    }

    @Test
    public void dump_shouldSearchAllWindowsWhenRootLayoutIsSpecified() throws Exception {
        HierarchyNode target = node(
            "Text",
            properties("id", "com.example:id/target", "text", "Dialog content")
        );
        boolean[] capturedTopWindowOnly = {true};
        DragonflyHierarchySource source = new DragonflyHierarchySource() {
            @Override
            public Snapshot capture(boolean topWindowOnly) {
                capturedTopWindowOnly[0] = topWindowOnly;
                return buildSnapshot(Arrays.asList(
                    window(node("FirstRoot", Collections.emptyMap())),
                    window(node("SecondRoot", Collections.emptyMap(), target))
                ));
            }
        };

        JSONObject dump = source.dumpWindowsJson("target", false, true);

        Assert.assertFalse(capturedTopWindowOnly[0]);
        Assert.assertEquals("target", dump.getString("rootLayout"));
        Assert.assertEquals("Dialog content", dump.getJSONArray("windows")
            .getJSONObject(0).getJSONObject("root").getString("text"));
    }

    @Test
    public void snapshot_shouldDriveDumpAndSelectorFromSameNodes() throws Exception {
        HierarchyNode text = node(
            "Text",
            properties("text", "Compose target", "bounds", "10,20,110,60")
        );
        HierarchyNode window = window(node("Root", properties("bounds", "0,0,200,300"), text));
        DragonflyHierarchySource.Snapshot snapshot = new DragonflyHierarchySource()
            .buildSnapshot(Collections.singletonList(window));

        JSONObject dump = snapshot.toJson(null, false);
        List<MatchedElement> matches = new ElementFinder(snapshot)
            .find("Compose target", null, null, null, true);

        String dumpId = findNodeByText(dump, "Compose target").getString("id");
        Assert.assertEquals(1, matches.size());
        Assert.assertEquals(dumpId, matches.get(0).resourceId);
        Assert.assertEquals("[10,20,110,60]", matches.get(0).toMatchedElementJson()
            .getJSONArray("bounds").toString());
    }

    @Test
    public void snapshot_shouldKeepVirtualIdWhenGoneNodesAreFiltered() throws Exception {
        HierarchyNode visible = node(
            "Text",
            properties("text", "Visible", "bounds", "0,20,100,40")
        );
        HierarchyNode root = node(
            "Root",
            properties("bounds", "0,0,100,100"),
            node("Gone", properties("visibility", "gone", "bounds", "0,0,10,10")),
            visible
        );
        DragonflyHierarchySource.Snapshot snapshot = new DragonflyHierarchySource()
            .buildSnapshot(Collections.singletonList(window(root)));

        String includedId = findNodeByText(snapshot.toJson(null, false), "Visible").getString("id");
        String filteredId = findNodeByText(snapshot.toJson(null, true), "Visible").getString("id");

        Assert.assertEquals(includedId, filteredId);
    }

    @Test
    public void snapshot_shouldGenerateSameVirtualIdsForSameTraversal() throws Exception {
        HierarchyNode window = window(node(
            "Root",
            properties("bounds", "0,0,100,100"),
            node("Text", properties("text", "Stable", "bounds", "0,0,50,20"))
        ));
        DragonflyHierarchySource source = new DragonflyHierarchySource();

        JSONObject first = source.buildSnapshot(Collections.singletonList(window)).toJson(null, false);
        JSONObject second = source.buildSnapshot(Collections.singletonList(window)).toJson(null, false);

        Assert.assertEquals(
            findNodeByText(first, "Stable").getString("id"),
            findNodeByText(second, "Stable").getString("id")
        );
    }

    @Test
    public void snapshot_shouldKeepExistingJsonShapeAndRootLayout() throws Exception {
        HierarchyNode target = node(
            "Text",
            properties(
                "id", "com.example:id/target",
                "text", "Content",
                "bounds", "10,20,110,60",
                "fontSize", "16.sp",
                "textColor", "FF123456"
            )
        );
        HierarchyNode root = node(
            "com.example.RootView",
            properties(
                "id", "com.example:id/root",
                "bounds", "0,0,200,300",
                "padding", "1,2,3,4",
                "alpha", "0.5"
            ),
            target
        );
        DragonflyHierarchySource.Snapshot snapshot = new DragonflyHierarchySource()
            .buildSnapshot(Collections.singletonList(window(root)));

        JSONObject full = snapshot.toJson(null, false);
        JSONObject rootJson = full.getJSONArray("windows").getJSONObject(0).getJSONObject("root");
        JSONObject subtree = snapshot.toJson("target", false);

        Assert.assertEquals("RootView", rootJson.getString("className"));
        Assert.assertEquals("root", rootJson.getString("id"));
        Assert.assertEquals(0.5, rootJson.getDouble("alpha"), 0.0);
        Assert.assertEquals("[1,2,3,4]", rootJson.getJSONArray("padding").toString());
        Assert.assertEquals("#FF123456", rootJson.getJSONArray("children")
            .getJSONObject(0).getString("textColor"));
        Assert.assertTrue(full.has("deviceInfo"));
        Assert.assertEquals("subtree", subtree.getJSONArray("windows")
            .getJSONObject(0).getString("windowType"));
        Assert.assertEquals("target", subtree.getString("rootLayout"));
    }

    @Test
    public void finder_shouldSeparateActionableAndInspectableNodes() {
        HierarchyNode hidden = node(
            "Text",
            properties("text", "Hidden", "visibility", "invisible", "bounds", "0,0,100,40")
        );
        ElementFinder finder = new ElementFinder(new DragonflyHierarchySource().buildSnapshot(
            Collections.singletonList(window(node("Root", properties("bounds", "0,0,100,100"), hidden)))
        ));

        Assert.assertTrue(finder.find("Hidden", null, null, null, true).isEmpty());
        Assert.assertEquals(1, finder.findInspectable("Hidden", null, null, null, true).size());
    }

    @Test
    public void finder_shouldMatchFullAndSimpleClassNameExactly() {
        HierarchyNode target = node(
            "com.example.ProfileCard",
            properties("text", "Profile", "bounds", "0,0,100,40")
        );
        ElementFinder finder = new ElementFinder(new DragonflyHierarchySource().buildSnapshot(
            Collections.singletonList(window(node("Root", properties("bounds", "0,0,100,100"), target)))
        ));

        Assert.assertEquals(1, finder.find(null, null, null, "com.example.ProfileCard", true).size());
        Assert.assertEquals(1, finder.find(null, null, null, "ProfileCard", true).size());
        Assert.assertTrue(finder.find(null, null, null, "Profile", true).isEmpty());
    }

    @Test
    public void matchedElement_shouldExposeSourceLocation() throws Exception {
        HierarchyNode target = node(
            "Text",
            properties(
                "text", "Profile",
                "bounds", "0,0,100,40",
                "sourceFile", "ProfileScreen.kt",
                "lineNumber", "42"
            )
        );
        ElementFinder finder = new ElementFinder(new DragonflyHierarchySource().buildSnapshot(
            Collections.singletonList(window(node("Root", properties("bounds", "0,0,100,100"), target)))
        ));

        JSONObject source = finder.find("Profile", null, null, null, true).get(0)
            .toMatchedElementJson().getJSONObject("source");

        Assert.assertEquals("ProfileScreen.kt", source.getString("file"));
        Assert.assertEquals(42, source.getInt("line"));
    }

    @Test
    public void snapshot_shouldKeepDepthTruncationContract() throws Exception {
        HierarchyNode root = node("Leaf", properties("text", "Beyond limit", "bounds", "0,0,1,1"));
        for (int depth = 0; depth < 62; depth++) {
            root = node("Level" + depth, properties("bounds", "0,0,1,1"), root);
        }

        DragonflyHierarchySource.Snapshot snapshot = new DragonflyHierarchySource().buildSnapshot(
            Collections.singletonList(window(root))
        );
        JSONObject dump = snapshot.toJson(null, false);

        Assert.assertTrue(dump.getBoolean("truncated"));
        Assert.assertTrue(dump.toString().contains("truncated:depth_limit"));
        Assert.assertTrue(new ElementFinder(snapshot)
            .find("Beyond limit", null, null, null, true).isEmpty());
    }

    private static HierarchyNode window(HierarchyNode root) {
        return node("MainActivity", Collections.emptyMap(), root);
    }

    private static HierarchyNode node(String name, Map<String, String> properties, HierarchyNode... children) {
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

    private static JSONObject findNodeByText(JSONObject dump, String text) throws Exception {
        JSONArray windows = dump.getJSONArray("windows");
        for (int index = 0; index < windows.length(); index++) {
            JSONObject found = findInNode(windows.getJSONObject(index).getJSONObject("root"), text);
            if (found != null) {
                return found;
            }
        }
        throw new AssertionError("Node not found: " + text);
    }

    private static JSONObject findInNode(JSONObject node, String text) throws Exception {
        if (text.equals(node.optString("text"))) {
            return node;
        }
        JSONArray children = node.optJSONArray("children");
        if (children == null) {
            return null;
        }
        for (int index = 0; index < children.length(); index++) {
            JSONObject found = findInNode(children.getJSONObject(index), text);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

}
