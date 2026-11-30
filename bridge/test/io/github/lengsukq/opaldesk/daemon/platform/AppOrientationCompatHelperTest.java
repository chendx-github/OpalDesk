package io.github.lengsukq.opaldesk.daemon.platform;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AppOrientationCompatHelperTest {

    @Test
    public void gatesOnAndroid14AndExcludesSystemAndBlockedPackages() {
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(33, "com.example.piliplus"));
        assertTrue(AppOrientationCompatHelper.shouldApplyForPackage(34, "com.example.piliplus"));
        assertTrue(AppOrientationCompatHelper.shouldApplyForPackage(37, "com.tencent.mm"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "com.android.settings"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "com.android.systemui"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "android"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "io.github.lengsukq.opaldesk"));
        assertFalse(AppOrientationCompatHelper.shouldApplyForPackage(37, "bad;pkg"));
    }

    @Test
    public void buildsExpectedChangeIdsForApi34AndApi36() {
        String[] cmd34 = AppOrientationCompatHelper.buildApplyCommand(34, "com.example.piliplus");
        assertEquals("sh", cmd34[0]);
        assertEquals("-c", cmd34[1]);
        assertTrue(cmd34[2].contains("enable --no-kill 310816437"));
        assertTrue(cmd34[2].contains("enable --no-kill 254631730"));
        assertTrue(cmd34[2].contains("disable --no-kill 265452344"));
        assertFalse(cmd34[2].contains("357141415"));
        assertEquals("com.example.piliplus", cmd34[4]);

        String[] cmd36 = AppOrientationCompatHelper.buildApplyCommand(36, "com.example.piliplus");
        assertTrue(cmd36[2].contains("enable --no-kill 357141415"));
    }

    @Test
    public void appliesOncePerPackageAndResetsOnShutdown() {
        List<String[]> calls = new ArrayList<>();
        AppOrientationCompatHelper helper = new AppOrientationCompatHelper(argv -> {
            calls.add(argv);
            return true;
        });

        assertTrue(helper.ensureApplied(37, "com.example.piliplus"));
        assertTrue(helper.ensureApplied(37, "com.example.piliplus"));
        assertEquals(1, calls.size());

        helper.resetAllApplied(37);
        assertEquals(2, calls.size());
        assertTrue(calls.get(1)[2].contains("reset --no-kill 310816437"));
        assertTrue(calls.get(1)[2].contains("reset --no-kill 357141415"));

        // After reset, applying again should re-run cleanly.
        assertTrue(helper.ensureApplied(37, "com.example.piliplus"));
        assertEquals(3, calls.size());
    }
}
