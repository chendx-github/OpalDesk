package io.github.lengsukq.opaldesk.daemon.input;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Per-app scoping of input binding rules: JSON compatibility, resolution precedence
 * ({@code pkg#u<id>} &gt; {@code pkg} &gt; global), the per-app veto, {@code passthrough}, and the
 * daemon-side {@code opaldesk_input_bindings.json} round trip.
 */
public final class PerAppInputBindingTest {
    private static final String PKG = "com.example.browser";
    private static final String CLONE = "com.example.browser#u999";
    private static final String OTHER_PKG = "com.example.chat";
    private static final int RIGHT = InputBindingRule.MOUSE_BUTTON_SECONDARY;

    @Rule
    public final TemporaryFolder tmpDir = new TemporaryFolder();

    private static InputBindingRule rule(String id, String actionId, String pkgScope) {
        return new InputBindingRule(
                id, true, InputBindingRule.TRIGGER_MOUSE, RIGHT,
                InputBindingRule.META_NONE, actionId, id, pkgScope);
    }

    @Test
    public void legacyJsonWithoutPkgFieldParsesAndSerializesExactlyAsBefore() {
        String legacy = "["
                + "{\"id\":\"default_mouse_back\",\"enabled\":true,\"triggerType\":\"mouse\",\"code\":8,"
                + "\"metaMask\":0,\"actionId\":\"back\",\"label\":\"Mouse Back -> Back\"},"
                + "{\"id\":\"default_mouse_right_back\",\"enabled\":false,\"triggerType\":\"mouse\",\"code\":2,"
                + "\"metaMask\":0,\"actionId\":\"back\",\"label\":\"Mouse Right -> Back\"}"
                + "]";
        List<InputBindingRule> parsed = InputBindingRule.fromJsonList(legacy);
        assertEquals(2, parsed.size());
        for (InputBindingRule r : parsed) {
            assertTrue("absent pkg must mean global", r.isGlobalScope());
            assertEquals("", r.pkgScope);
        }
        assertEquals(InputBindingRule.ACTION_BACK, parsed.get(1).actionId);
        assertFalse(parsed.get(1).enabled);
        // A file that never had a per-app rule is rewritten byte-identically: no "pkg" key appears.
        assertEquals(legacy, InputBindingRule.toJsonList(parsed));
        assertFalse(InputBindingRule.toJsonList(InputBindingRule.defaultRules()).contains("\"pkg\""));
    }

    @Test
    public void jsonRoundTripKeepsPkgScopeAndPassthroughAction() {
        List<InputBindingRule> rules = Arrays.asList(
                rule("app_right", InputBindingRule.ACTION_PASSTHROUGH, PKG),
                rule("clone_right", InputBindingRule.ACTION_CLOSE_WINDOW, CLONE),
                new InputBindingRule("star", true, InputBindingRule.TRIGGER_MOUSE, 0x08,
                        InputBindingRule.META_NONE, InputBindingRule.ACTION_BACK, "Back", "*"));
        String json = InputBindingRule.toJsonList(rules);
        assertTrue(json.contains("\"pkg\":\"" + PKG + "\""));
        assertTrue(json.contains("\"actionId\":\"passthrough\""));
        assertFalse("\"*\" is a spelling of global and must not survive normalization", json.contains("\"pkg\":\"*\""));

        List<InputBindingRule> decoded = InputBindingRule.fromJsonList(json);
        assertEquals(rules.get(0), decoded.get(0));
        assertEquals(rules.get(1), decoded.get(1));
        assertEquals(PKG, decoded.get(0).pkgScope);
        assertEquals(CLONE, decoded.get(1).pkgScope);
        assertEquals(InputBindingRule.ACTION_PASSTHROUGH, decoded.get(0).actionId);
        assertTrue(decoded.get(2).isGlobalScope());
        // A list wrapped in {"rules": ...} is the other accepted shape and must scope the same way.
        assertEquals("mouse", decoded.get(0).triggerType);
        assertEquals(decoded, InputBindingRule.fromJsonList("{\"rules\":" + json + "}"));
    }

    @Test
    public void resolutionPrefersCloneThenPackageThenGlobal() {
        InputBindingEngine engine = new InputBindingEngine(Arrays.asList(
                rule("global", InputBindingRule.ACTION_SPOTLIGHT, ""),
                rule("pkg", InputBindingRule.ACTION_SWITCH_WINDOW, PKG),
                rule("clone", InputBindingRule.ACTION_TOGGLE_MAXIMIZE, CLONE)));

        assertEquals(InputBindingRule.ACTION_TOGGLE_MAXIMIZE,
                engine.onMouseButtonEvent(true, RIGHT, 0, CLONE).actionId);
        assertTrue(engine.onMouseButtonEvent(false, RIGHT, 0, CLONE).consumed);
        assertEquals(InputBindingRule.ACTION_SWITCH_WINDOW,
                engine.onMouseButtonEvent(true, RIGHT, 0, PKG).actionId);
        assertTrue(engine.onMouseButtonEvent(false, RIGHT, 0, PKG).consumed);
        assertEquals(InputBindingRule.ACTION_SPOTLIGHT,
                engine.onMouseButtonEvent(true, RIGHT, 0, OTHER_PKG).actionId);
        assertTrue(engine.onMouseButtonEvent(false, RIGHT, 0, OTHER_PKG).consumed);
    }

    @Test
    public void mostSpecificScopeWinsWithinTheSameApp() {
        InputBindingEngine engine = new InputBindingEngine(Arrays.asList(
                rule("pkg_a", InputBindingRule.ACTION_SNAP_LEFT, PKG),
                rule("clone_a", InputBindingRule.ACTION_SNAP_RIGHT, CLONE),
                rule("pkg_b", InputBindingRule.ACTION_CLOSE_WINDOW, PKG)));

        // The clone tier owns the trigger for the clone even though the package tier also matches,
        // and list order inside one tier keeps deciding (pkg_a over pkg_b).
        assertEquals(InputBindingRule.ACTION_SNAP_RIGHT,
                engine.onMouseButtonEvent(true, RIGHT, 0, CLONE).actionId);
        assertTrue(engine.onMouseButtonEvent(false, RIGHT, 0, CLONE).consumed);
        assertEquals(InputBindingRule.ACTION_SNAP_LEFT,
                engine.onMouseButtonEvent(true, RIGHT, 0, PKG).actionId);
    }

    @Test
    public void perAppDisabledRuleVetoesGlobalForThatAppOnly() {
        InputBindingEngine engine = new InputBindingEngine(Arrays.asList(
                rule("default_mouse_right_back", InputBindingRule.ACTION_BACK, ""),
                new InputBindingRule("off_for_browser", false, InputBindingRule.TRIGGER_MOUSE, RIGHT,
                        InputBindingRule.META_NONE, InputBindingRule.ACTION_BACK, "Browser right-click off", PKG)));

        InputBindingEngine.MatchResult browserDown = engine.onMouseButtonEvent(true, RIGHT, 0, PKG);
        assertFalse("a switched-off per-app rule must not execute the global action", browserDown.consumed);
        assertNull(browserDown.actionId);
        assertFalse(engine.onMouseButtonEvent(false, RIGHT, 0, PKG).consumed);

        // Every other app still inherits the global rule ...
        InputBindingEngine.MatchResult otherDown = engine.onMouseButtonEvent(true, RIGHT, 0, OTHER_PKG);
        assertTrue(otherDown.consumed);
        assertEquals(InputBindingRule.ACTION_BACK, otherDown.actionId);
        assertTrue(engine.onMouseButtonEvent(false, RIGHT, 0, OTHER_PKG).consumed);
        // ... and so does a session with no app identity at all.
        assertTrue(engine.onMouseButtonEvent(true, RIGHT, 0, null).consumed);
    }

    @Test
    public void passthroughIsNotConsumedAndNeverFallsBackToGlobal() {
        InputBindingEngine engine = new InputBindingEngine(Arrays.asList(
                rule("default_mouse_right_back", InputBindingRule.ACTION_BACK, ""),
                rule("browser_native_right", InputBindingRule.ACTION_PASSTHROUGH, PKG)));
        InputBindingEngine.HeldState held = new InputBindingEngine.HeldState();

        InputBindingEngine.MatchResult down = engine.onMouseButtonEvent(held, true, RIGHT, 0, PKG);
        assertFalse("passthrough must leave the right-click to the app", down.consumed);
        assertNull(down.actionId);
        assertNull(down.rule);
        // The release belongs to the app as well: nothing was intercepted on the way down.
        assertFalse(engine.onMouseButtonEvent(held, false, RIGHT, 0, PKG).consumed);

        // A different app on the same engine still gets the global remap.
        assertTrue(engine.onMouseButtonEvent(held, true, RIGHT, 0, OTHER_PKG).consumed);
        assertEquals(InputBindingRule.ACTION_BACK,
                engine.onMouseButtonEvent(held, true, RIGHT, 0, OTHER_PKG).actionId);
    }

    @Test
    public void passthroughAlsoWorksForKeys() {
        int keyCode = 4; // KEYCODE_BACK
        InputBindingEngine engine = new InputBindingEngine(Arrays.asList(
                new InputBindingRule("global_back", true, InputBindingRule.TRIGGER_KEY, keyCode,
                        InputBindingRule.META_ALT, InputBindingRule.ACTION_MINIMIZE_WINDOW, "Alt+Back"),
                new InputBindingRule("app_back_native", true, InputBindingRule.TRIGGER_KEY, keyCode,
                        InputBindingRule.META_ALT, InputBindingRule.ACTION_PASSTHROUGH, "app native", PKG)));
        int meta = 0x10; // ANDROID_META_ALT_LEFT

        assertFalse(engine.onKeyEvent(InputBindingEngine.KEY_ACTION_DOWN, keyCode, meta, 0, PKG).consumed);
        assertEquals(InputBindingRule.ACTION_MINIMIZE_WINDOW,
                engine.onKeyEvent(InputBindingEngine.KEY_ACTION_DOWN, keyCode, meta, 0, OTHER_PKG).actionId);
    }

    @Test
    public void unknownOrNullAppKeyUsesGlobalRulesOnly() {
        InputBindingEngine engine = new InputBindingEngine(Arrays.asList(
                rule("global", InputBindingRule.ACTION_SNAP_LEFT, ""),
                rule("browser", InputBindingRule.ACTION_CLOSE_WINDOW, PKG)));

        for (String key : new String[]{null, "", "com.example.unknown"}) {
            assertEquals(InputBindingRule.ACTION_SNAP_LEFT,
                    engine.onMouseButtonEvent(true, RIGHT, 0, key).actionId);
            assertTrue(engine.onMouseButtonEvent(false, RIGHT, 0, key).consumed);
        }
        assertEquals(InputBindingRule.ACTION_CLOSE_WINDOW,
                engine.onMouseButtonEvent(true, RIGHT, 0, PKG).actionId);
    }

    @Test
    public void defaultsAreUnchangedWithAndWithoutAppKey() {
        InputBindingEngine engine = new InputBindingEngine();
        for (String key : new String[]{null, PKG, CLONE}) {
            assertEquals(InputBindingRule.ACTION_BACK, engine.onMouseButtonEvent(true, 0x08, 0, key).actionId);
            assertTrue(engine.onMouseButtonEvent(false, 0x08, 0, key).consumed);
            assertEquals(InputBindingRule.ACTION_BACK, engine.onMouseButtonEvent(true, RIGHT, 0, key).actionId);
            assertTrue(engine.onMouseButtonEvent(false, RIGHT, 0, key).consumed);
            // Middle/forward stay unmapped, exactly as before per-app rules existed.
            assertFalse(engine.onMouseButtonEvent(true, 0x40, 0, key).consumed);
        }

        // A switched-off global rule still blocks nothing else: the first enabled global rule in
        // list order wins, which is the pre-scoping behavior.
        InputBindingEngine orderEngine = new InputBindingEngine(Arrays.asList(
                new InputBindingRule("off", false, InputBindingRule.TRIGGER_MOUSE, RIGHT,
                        InputBindingRule.META_NONE, InputBindingRule.ACTION_BACK, "off"),
                rule("on", InputBindingRule.ACTION_SPOTLIGHT, "")));
        assertEquals(InputBindingRule.ACTION_SPOTLIGHT,
                orderEngine.onMouseButtonEvent(true, RIGHT, 0, PKG).actionId);
    }

    @Test
    public void scopeRankNormalizesGlobalSpellings() {
        assertEquals(1, rule("g", InputBindingRule.ACTION_BACK, "").scopeRank(PKG));
        assertEquals(1, rule("g", InputBindingRule.ACTION_BACK, "*").scopeRank(PKG));
        assertEquals(1, rule("g", InputBindingRule.ACTION_BACK, "  ").scopeRank(null));
        assertEquals(2, rule("p", InputBindingRule.ACTION_BACK, PKG).scopeRank(CLONE));
        assertEquals(3, rule("p", InputBindingRule.ACTION_BACK, CLONE).scopeRank(CLONE));
        assertEquals(3, rule("p", InputBindingRule.ACTION_BACK, PKG).scopeRank(PKG));
        assertEquals(0, rule("p", InputBindingRule.ACTION_BACK, PKG).scopeRank(OTHER_PKG));
        assertEquals(0, rule("p", InputBindingRule.ACTION_BACK, PKG).scopeRank(null));
        assertEquals(0, rule("p", InputBindingRule.ACTION_BACK, CLONE).scopeRank(PKG));
        assertEquals(PKG, InputBindingRule.packageOf(CLONE));
        assertEquals(PKG, InputBindingRule.packageOf(PKG));
        assertEquals("com.example#uabc", InputBindingRule.packageOf("com.example#uabc"));
    }

    @Test
    public void daemonConfigPersistsPerAppAndPassthroughRulesAcrossReload() throws IOException {
        File confFile = new File(tmpDir.getRoot(), "per_app_bindings.conf");
        List<InputBindingRule> rules = Arrays.asList(
                rule("default_mouse_right_back", InputBindingRule.ACTION_BACK, ""),
                rule("app_right", InputBindingRule.ACTION_PASSTHROUGH, PKG),
                rule("clone_right", InputBindingRule.ACTION_SWITCH_WINDOW, CLONE));
        String json = InputBindingRule.toJsonList(rules);

        DaemonConfig writer = new DaemonConfig(confFile);
        writer.loadAll();
        assertEquals(json, writer.setInputBindingsJson(json));

        File bindingsFile = new File(tmpDir.getRoot(), "opaldesk_input_bindings.json");
        assertTrue("per-app rules must land in opaldesk_input_bindings.json", bindingsFile.isFile());
        String onDisk = new String(Files.readAllBytes(bindingsFile.toPath()), StandardCharsets.UTF_8);
        assertTrue(onDisk.contains("\"pkg\":\"" + PKG + "\""));
        assertTrue(onDisk.contains("\"pkg\":\"" + CLONE + "\""));
        assertTrue(onDisk.contains("\"actionId\":\"passthrough\""));

        DaemonConfig reader = new DaemonConfig(confFile);
        reader.loadAll();
        List<InputBindingRule> reloaded = InputBindingRule.fromJsonList(reader.getInputBindingsJson());
        assertEquals("write -> read must preserve every field, pkg and passthrough included", rules, reloaded);

        // The reloaded rules resolve exactly like the ones that were written.
        InputBindingEngine engine = new InputBindingEngine(reloaded);
        assertFalse(engine.onMouseButtonEvent(true, RIGHT, 0, PKG).consumed);
        assertEquals(InputBindingRule.ACTION_SWITCH_WINDOW,
                engine.onMouseButtonEvent(true, RIGHT, 0, CLONE).actionId);
        assertEquals(InputBindingRule.ACTION_BACK,
                engine.onMouseButtonEvent(true, RIGHT, 0, OTHER_PKG).actionId);
    }

    @Test
    public void daemonConfigLoadingALegacyFileKeepsGlobalSemantics() throws IOException {
        File confFile = new File(tmpDir.getRoot(), "legacy_bindings.conf");
        File bindingsFile = new File(tmpDir.getRoot(), "opaldesk_input_bindings.json");
        String legacy = "[{\"id\":\"default_mouse_right_back\",\"enabled\":true,\"triggerType\":\"mouse\","
                + "\"code\":2,\"metaMask\":0,\"actionId\":\"back\",\"label\":\"Mouse Right -> Back\"}]";
        Files.write(bindingsFile.toPath(), (legacy + "\n").getBytes(StandardCharsets.UTF_8));

        DaemonConfig reader = new DaemonConfig(confFile);
        reader.loadAll();
        List<InputBindingRule> rules = InputBindingRule.fromJsonList(reader.getInputBindingsJson());
        assertEquals(1, rules.size());
        assertTrue(rules.get(0).isGlobalScope());
        assertEquals(legacy, InputBindingRule.toJsonList(rules));

        InputBindingEngine engine = new InputBindingEngine(rules);
        assertEquals(InputBindingRule.ACTION_BACK,
                engine.onMouseButtonEvent(true, RIGHT, 0, PKG).actionId);
        assertFalse("no rule for this button", engine.onMouseButtonEvent(true, 0x08, 0, PKG).consumed);
    }

    @Test
    public void perAppRulesShareTheRuleBudget() {
        assertNotNull(new InputBindingEngine(Collections.singletonList(
                rule("p", InputBindingRule.ACTION_BACK, PKG))).getRules());
        List<InputBindingRule> many = new java.util.ArrayList<>();
        for (int i = 0; i < InputBindingRule.MAX_RULES + 10; i++) {
            many.add(rule("r" + i, InputBindingRule.ACTION_BACK, PKG));
        }
        InputBindingEngine engine = new InputBindingEngine(many);
        assertEquals(InputBindingRule.MAX_RULES, engine.getRules().size());
    }
}
