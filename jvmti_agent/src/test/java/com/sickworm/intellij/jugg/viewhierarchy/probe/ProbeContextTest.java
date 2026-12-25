package com.sickworm.intellij.jugg.viewhierarchy.probe;

import org.junit.Assert;
import org.junit.Test;

public class ProbeContextTest {

    @SuppressWarnings("unused")
    private static class BaseSample {
        private String baseSecret = "base-value";
        private static int staticCounter = 41;

        private String formatSecret(int delta) {
            return baseSecret + ":" + (staticCounter + delta);
        }

        private static String staticJoin(String prefix, int count) {
            return prefix + "=" + count;
        }
    }

    private static final class ChildSample extends BaseSample {
        private int localCount = 7;
        private String staticCounter = "instance-shadow";
    }

    @Test
    public void fieldAndCall_traverseSuperclassAndSupportStaticTargets() throws Throwable {
        ProbeContext ctx = new ProbeContext(null, null, false);
        ChildSample sample = new ChildSample();

        Assert.assertEquals("base-value", ctx.field(sample, "baseSecret"));
        Assert.assertEquals(7, ctx.field(sample, "localCount"));
        Assert.assertEquals(41, ctx.field(BaseSample.class, "staticCounter"));
        Assert.assertEquals(41, ctx.field(ChildSample.class, "staticCounter"));
        Assert.assertEquals("instance-shadow", ctx.field(sample, "staticCounter"));
        Assert.assertEquals("base-value:42", ctx.call(sample, "formatSecret", 1));
        Assert.assertEquals("items=3", ctx.call(BaseSample.class, "staticJoin", "items", 3));
        Assert.assertFalse(ctx.isMutated());

        try {
            ctx.field(ChildSample.class, "localCount");
            Assert.fail("Expected NoSuchFieldException for instance field on Class target");
        } catch (NoSuchFieldException expected) {
            Assert.assertTrue(expected.getMessage().contains("localCount"));
        }
    }

    @Test
    public void setField_enforcesAllowWriteGateAndMarksMutated() throws Throwable {
        ChildSample sample = new ChildSample();
        ProbeContext readOnlyCtx = new ProbeContext(null, null, false);
        try {
            readOnlyCtx.setField(sample, "localCount", 99);
            Assert.fail("Expected IllegalStateException when allowWrite is false");
        } catch (IllegalStateException expected) {
            Assert.assertTrue(expected.getMessage().contains("--allow-write"));
        }
        Assert.assertEquals(7, readOnlyCtx.field(sample, "localCount"));
        Assert.assertFalse(readOnlyCtx.isMutated());

        ProbeContext writableCtx = new ProbeContext(null, null, true);
        writableCtx.setField(sample, "localCount", 99);
        writableCtx.setField(sample, "baseSecret", "updated");
        Assert.assertEquals(99, writableCtx.field(sample, "localCount"));
        Assert.assertEquals("updated", writableCtx.field(sample, "baseSecret"));
        Assert.assertTrue(writableCtx.isMutated());
    }

    @Test
    public void executeEntry_capturesThrowableWithoutCrashingCaller() {
        ProbeContext ctx = new ProbeContext(null, null, false);
        ProbeDexExecutor.ExecutionResult result = ProbeDexExecutor.executeEntry(
            probeCtx -> {
                throw new IllegalArgumentException("boom");
            },
            ctx,
            2
        );
        Assert.assertFalse(result.ok);
        Assert.assertEquals("java.lang.IllegalArgumentException", result.errorType);
        Assert.assertTrue(result.errorMessage.contains("boom"));
        Assert.assertNotNull(result.stackTrace);
    }

    @Test
    public void breakpointContext_exposesSelfUnmodifiableLocalsAndHitLocation() {
        ProbeContext immediateCtx = new ProbeContext(null, null, false);
        Assert.assertNull(immediateCtx.getSelf());
        Assert.assertTrue(immediateCtx.getLocals().isEmpty());
        Assert.assertNull(immediateCtx.local("x"));
        Assert.assertNull(immediateCtx.getHitLocation());

        java.util.Map<String, Object> rawLocals = new java.util.LinkedHashMap<>();
        rawLocals.put("amount", 42);
        rawLocals.put("tag", "vip");
        ChildSample self = new ChildSample();
        ProbeContext bpCtx = new ProbeContext(
            null,
            null,
            false,
            self,
            rawLocals,
            "com.example.PayVm#submit(ILjava/lang/String;)V (PayVm.kt:42)"
        );

        Assert.assertSame(self, bpCtx.getSelf());
        Assert.assertEquals(42, bpCtx.local("amount"));
        Assert.assertEquals("vip", bpCtx.local("tag"));
        Assert.assertNull(bpCtx.local("absent"));
        Assert.assertEquals(
            "com.example.PayVm#submit(ILjava/lang/String;)V (PayVm.kt:42)",
            bpCtx.getHitLocation()
        );
        try {
            bpCtx.getLocals().put("injected", 1);
            Assert.fail("Expected UnsupportedOperationException for getLocals() mutation");
        } catch (UnsupportedOperationException expected) {
            // Expected.
        }
    }
}
