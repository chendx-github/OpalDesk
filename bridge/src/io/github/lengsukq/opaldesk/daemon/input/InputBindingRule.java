package io.github.lengsukq.opaldesk.daemon.input;

import io.github.lengsukq.opaldesk.daemon.stream.SimpleJson;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure Java 11 immutable rule model for unified keyboard &amp; mouse input interception/remapping.
 *
 * <p>Supports Android {@code KEYCODE_*} values when {@link #triggerType} is {@link #TRIGGER_KEY}
 * and arbitrary positive integer mouse button bitmasks (e.g. {@code 0x02}, {@code 0x04},
 * {@code 0x08}, {@code 0x10}, {@code 0x20}, {@code 0x40}, {@code 0x80}) when
 * {@link #triggerType} is {@link #TRIGGER_MOUSE}.
 *
 * <p>A rule is either global ({@link #pkgScope} empty, inherited by every app) or scoped to one app
 * key; see {@link #scopeRank(String)} for how an app's own rule outranks the global one.
 */
public final class InputBindingRule {
    public static final String TRIGGER_KEY = "key";
    public static final String TRIGGER_MOUSE = "mouse";

    // Normalized modifier bitmasks
    public static final int META_NONE = 0;
    public static final int META_ALT = 1;
    public static final int META_CTRL = 2;
    public static final int META_SHIFT = 4;
    public static final int META_SUPER = 8;
    public static final int META_ALL_MASK = META_ALT | META_CTRL | META_SHIFT | META_SUPER;

    // Standard mouse button bitmasks (matching OpalCastProtocol & Android MotionEvent)
    public static final int MOUSE_BUTTON_SECONDARY = 0x02;
    public static final int MOUSE_BUTTON_TERTIARY = 0x04;
    public static final int MOUSE_BUTTON_BACK = 0x08;
    public static final int MOUSE_BUTTON_FORWARD = 0x10;

    // Built-in action IDs
    public static final String ACTION_BACK = "back";
    public static final String ACTION_TOGGLE_MAXIMIZE = "toggle_maximize";
    public static final String ACTION_TOGGLE_FULLSCREEN = "toggle_fullscreen";
    public static final String ACTION_SNAP_LEFT = "snap_left";
    public static final String ACTION_SNAP_RIGHT = "snap_right";
    public static final String ACTION_TILE_2_SPLIT = "tile_2_split";
    public static final String ACTION_CLOSE_WINDOW = "close_window";
    public static final String ACTION_MINIMIZE_WINDOW = "minimize_window";
    public static final String ACTION_SWITCH_WINDOW = "switch_window";
    public static final String ACTION_SPOTLIGHT = "spotlight";
    /**
     * Leave the trigger to the app (native right-click / context menu). A rule with this action is a
     * per-app veto: it matches, the event is <em>not</em> consumed, and no global rule may take over.
     */
    public static final String ACTION_PASSTHROUGH = "passthrough";

    public static final int MAX_RULES = 128;

    public final String id;
    public final boolean enabled;
    public final String triggerType;
    public final int code;
    public final int metaMask;
    public final String actionId;
    public final String label;
    /**
     * App key this rule belongs to ({@code com.foo}, {@code com.foo#u999}), or {@code ""} for the
     * global rule every app inherits. A per-app rule of any enabled state outranks the global one.
     */
    public final String pkgScope;

    public InputBindingRule(
            String id,
            boolean enabled,
            String triggerType,
            int code,
            int metaMask,
            String actionId,
            String label) {
        this(id, enabled, triggerType, code, metaMask, actionId, label, "");
    }

    public InputBindingRule(
            String id,
            boolean enabled,
            String triggerType,
            int code,
            int metaMask,
            String actionId,
            String label,
            String pkgScope) {
        this.id = (id != null) ? id.trim() : "";
        this.enabled = enabled;
        this.triggerType = normalizeTriggerType(triggerType);
        this.code = code;
        this.metaMask = metaMask & META_ALL_MASK;
        this.actionId = normalizeActionId(actionId);
        this.label = (label != null) ? label.trim() : "";
        this.pkgScope = normalizePkgScope(pkgScope);
    }

    public boolean isValid() {
        return !triggerType.isEmpty() && code > 0 && !actionId.isEmpty();
    }

    public boolean matches(String eventTriggerType, int eventCode, int normalizedMetaMask) {
        return enabled && hasTrigger(eventTriggerType, eventCode, normalizedMetaMask);
    }

    /**
     * Trigger identity only, ignoring {@link #enabled}: a per-app rule that is switched off still has
     * to be recognised so it can veto the global rule for that app.
     */
    public boolean hasTrigger(String eventTriggerType, int eventCode, int normalizedMetaMask) {
        return code == eventCode
                && metaMask == (normalizedMetaMask & META_ALL_MASK)
                && triggerType.equals(eventTriggerType);
    }

    public boolean isGlobalScope() {
        return pkgScope.isEmpty();
    }

    /**
     * Precedence of this rule for {@code appKey}: {@code 3} exact app ({@code pkg#u<id>}), {@code 2}
     * the app's package, {@code 1} global, {@code 0} not applicable. An unknown or {@code null} key
     * therefore only ever matches global rules.
     */
    public int scopeRank(String appKey) {
        if (isGlobalScope()) return 1;
        if (appKey == null || appKey.isEmpty()) return 0;
        if (pkgScope.equals(appKey)) return 3;
        return pkgScope.equals(packageOf(appKey)) ? 2 : 0;
    }

    /** Package half of an app key ({@code com.foo#u999} to {@code com.foo}). */
    public static String packageOf(String appKey) {
        if (appKey == null) return "";
        String key = appKey.trim();
        int idx = key.lastIndexOf("#u");
        if (idx <= 0 || idx + 2 >= key.length()) return key;
        for (int i = idx + 2; i < key.length(); i++) {
            if (!Character.isDigit(key.charAt(i))) return key;
        }
        return key.substring(0, idx);
    }

    public String toJson() {
        SimpleJson.ObjectBuilder builder = new SimpleJson.ObjectBuilder()
                .put("id", id)
                .put("enabled", enabled)
                .put("triggerType", triggerType)
                .put("code", code)
                .put("metaMask", metaMask)
                .put("actionId", actionId)
                .put("label", label);
        // Omitted for global rules so a rules file without any per-app rule stays byte-identical.
        if (!isGlobalScope()) builder.put("pkg", pkgScope);
        return builder.build();
    }

    public static String toJsonList(List<InputBindingRule> rules) {
        SimpleJson.ArrayBuilder arr = new SimpleJson.ArrayBuilder();
        if (rules != null) {
            for (InputBindingRule rule : rules) {
                if (rule != null && rule.isValid()) {
                    arr.addRaw(rule.toJson());
                }
            }
        }
        return arr.build();
    }

    public static List<InputBindingRule> fromJsonList(String json) {
        if (json == null) return Collections.emptyList();
        String trimmed = json.trim();
        if (trimmed.isEmpty() || "[]".equals(trimmed)) return Collections.emptyList();
        String wrapped = trimmed.startsWith("[") ? ("{\"rules\":" + trimmed + "}") : trimmed;
        SimpleJson.JsonObjectView root = SimpleJson.parseObject(wrapped);
        List<SimpleJson.JsonObjectView> items = root.getObjectList("rules");
        if (items.isEmpty()) return Collections.emptyList();
        List<InputBindingRule> out = new ArrayList<>(Math.min(items.size(), MAX_RULES));
        for (SimpleJson.JsonObjectView item : items) {
            if (out.size() >= MAX_RULES) break;
            if (item == null) continue;
            String id = item.getString("id", "");
            boolean enabled = item.getBoolean("enabled", true);
            String triggerType = item.getString("triggerType", "");
            int code = item.getInt("code", 0);
            int metaMask = item.getInt("metaMask", META_NONE);
            String actionId = item.getString("actionId", "");
            String label = item.getString("label", "");
            String pkgScope = item.getString("pkg", "");
            InputBindingRule rule = new InputBindingRule(
                    id, enabled, triggerType, code, metaMask, actionId, label, pkgScope);
            if (rule.isValid()) {
                out.add(rule);
            }
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Default compatibility rules preserving legacy right-click &amp; mouse-back behavior while
     * allowing users to disable or remap either rule independently.
     */
    public static List<InputBindingRule> defaultRules() {
        List<InputBindingRule> defaults = new ArrayList<>(2);
        defaults.add(new InputBindingRule(
                "default_mouse_back",
                true,
                TRIGGER_MOUSE,
                MOUSE_BUTTON_BACK,
                META_NONE,
                ACTION_BACK,
                "Mouse Back -> Back"));
        defaults.add(new InputBindingRule(
                "default_mouse_right_back",
                true,
                TRIGGER_MOUSE,
                MOUSE_BUTTON_SECONDARY,
                META_NONE,
                ACTION_BACK,
                "Mouse Right -> Back"));
        return Collections.unmodifiableList(defaults);
    }

    public static String normalizeTriggerType(String raw) {
        if (raw == null) return "";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (TRIGGER_KEY.equals(lower) || TRIGGER_MOUSE.equals(lower)) return lower;
        return "";
    }

    public static String normalizeActionId(String raw) {
        if (raw == null) return "";
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    /** Canonical app scope: {@code "*"} is a spelling of global and therefore stored as {@code ""}. */
    public static String normalizePkgScope(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        return "*".equals(trimmed) ? "" : trimmed;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof InputBindingRule)) return false;
        InputBindingRule that = (InputBindingRule) o;
        return enabled == that.enabled
                && code == that.code
                && metaMask == that.metaMask
                && Objects.equals(id, that.id)
                && Objects.equals(triggerType, that.triggerType)
                && Objects.equals(actionId, that.actionId)
                && Objects.equals(label, that.label)
                && Objects.equals(pkgScope, that.pkgScope);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, enabled, triggerType, code, metaMask, actionId, label, pkgScope);
    }

    @Override
    public String toString() {
        return "InputBindingRule{" + triggerType + ":0x" + Integer.toHexString(code)
                + " meta=0x" + Integer.toHexString(metaMask) + " -> " + actionId
                + " enabled=" + enabled
                + (isGlobalScope() ? "" : " pkg=" + pkgScope) + "}";
    }
}
