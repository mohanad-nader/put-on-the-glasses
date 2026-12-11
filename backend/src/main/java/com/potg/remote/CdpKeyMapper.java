package com.potg.remote;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Translates DOM KeyboardEvent fields into Chrome DevTools Protocol Input.dispatchKeyEvent payloads.
 */
public final class CdpKeyMapper {

    public static final int MOD_ALT = 1;
    public static final int MOD_CTRL = 2;
    public static final int MOD_META = 4;
    public static final int MOD_SHIFT = 8;

    private static final Map<String, Integer> KEY_CODES = Map.ofEntries(
            Map.entry("Backspace", 8),
            Map.entry("Tab", 9),
            Map.entry("Enter", 13),
            Map.entry("Shift", 16),
            Map.entry("Control", 17),
            Map.entry("Alt", 18),
            Map.entry("Pause", 19),
            Map.entry("CapsLock", 20),
            Map.entry("Escape", 27),
            Map.entry(" ", 32),
            Map.entry("Spacebar", 32),
            Map.entry("PageUp", 33),
            Map.entry("PageDown", 34),
            Map.entry("End", 35),
            Map.entry("Home", 36),
            Map.entry("ArrowLeft", 37),
            Map.entry("ArrowUp", 38),
            Map.entry("ArrowRight", 39),
            Map.entry("ArrowDown", 40),
            Map.entry("Insert", 45),
            Map.entry("Delete", 46),
            Map.entry("Meta", 91),
            Map.entry("ContextMenu", 93),
            Map.entry("F1", 112),
            Map.entry("F2", 113),
            Map.entry("F3", 114),
            Map.entry("F4", 115),
            Map.entry("F5", 116),
            Map.entry("F6", 117),
            Map.entry("F7", 118),
            Map.entry("F8", 119),
            Map.entry("F9", 120),
            Map.entry("F10", 121),
            Map.entry("F11", 122),
            Map.entry("F12", 123),
            Map.entry(";", 186),
            Map.entry(":", 186),
            Map.entry("=", 187),
            Map.entry("+", 187),
            Map.entry(",", 188),
            Map.entry("<", 188),
            Map.entry("-", 189),
            Map.entry("_", 189),
            Map.entry(".", 190),
            Map.entry(">", 190),
            Map.entry("/", 191),
            Map.entry("?", 191),
            Map.entry("`", 192),
            Map.entry("~", 192),
            Map.entry("[", 219),
            Map.entry("{", 219),
            Map.entry("\\", 220),
            Map.entry("|", 220),
            Map.entry("]", 221),
            Map.entry("}", 221),
            Map.entry("'", 222),
            Map.entry("\"", 222));

    private static final Map<String, Integer> CODE_CODES = Map.ofEntries(
            Map.entry("Space", 32),
            Map.entry("ShiftLeft", 16),
            Map.entry("ShiftRight", 16),
            Map.entry("ControlLeft", 17),
            Map.entry("ControlRight", 17),
            Map.entry("AltLeft", 18),
            Map.entry("AltRight", 18),
            Map.entry("MetaLeft", 91),
            Map.entry("MetaRight", 92),
            Map.entry("Semicolon", 186),
            Map.entry("Equal", 187),
            Map.entry("Comma", 188),
            Map.entry("Minus", 189),
            Map.entry("Period", 190),
            Map.entry("Slash", 191),
            Map.entry("Backquote", 192),
            Map.entry("BracketLeft", 219),
            Map.entry("Backslash", 220),
            Map.entry("BracketRight", 221),
            Map.entry("Quote", 222));

    private CdpKeyMapper() {
    }

    public static Map<String, Object> toCdpParams(String eventType, String key, String code, int modifiers) {
        String safeKey = key == null ? "" : key;
        String safeCode = code == null ? "" : code;
        int vk = virtualKeyCode(safeKey, safeCode);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("modifiers", modifiers);
        if (!safeKey.isEmpty()) {
            params.put("key", safeKey);
        }
        if (!safeCode.isEmpty()) {
            params.put("code", safeCode);
        }
        if (vk > 0) {
            params.put("windowsVirtualKeyCode", vk);
            params.put("nativeVirtualKeyCode", vk);
        }

        boolean up = "keyup".equalsIgnoreCase(eventType);
        if (up) {
            params.put("type", "keyUp");
            return params;
        }

        boolean hasCtrl = (modifiers & MOD_CTRL) != 0;
        boolean hasAlt = (modifiers & MOD_ALT) != 0;
        boolean hasMeta = (modifiers & MOD_META) != 0;
        // Ctrl+Alt is AltGr on many non-US keyboard layouts (e.g. typing '@' or '€'), not a shortcut.
        boolean shortcutModifier = hasMeta || (hasCtrl ^ hasAlt);
        if ("Enter".equals(safeKey)) {
            params.put("type", "keyDown");
            params.put("text", "\r");
            params.put("unmodifiedText", "\r");
        } else if (!shortcutModifier && safeKey.length() == 1) {
            params.put("type", "keyDown");
            params.put("text", safeKey);
            params.put("unmodifiedText", safeKey);
        } else {
            params.put("type", "rawKeyDown");
        }
        return params;
    }

    static int virtualKeyCode(String key, String code) {
        if (code != null) {
            if (code.length() == 4 && code.startsWith("Key")) {
                char c = Character.toUpperCase(code.charAt(3));
                if (c >= 'A' && c <= 'Z') {
                    return c;
                }
            }
            if (code.length() == 6 && code.startsWith("Digit")) {
                char c = code.charAt(5);
                if (c >= '0' && c <= '9') {
                    return c;
                }
            }
            Integer byCode = CODE_CODES.get(code);
            if (byCode != null) {
                return byCode;
            }
        }
        if (key != null) {
            Integer byKey = KEY_CODES.get(key);
            if (byKey != null) {
                return byKey;
            }
            if (key.length() == 1) {
                char upper = Character.toUpperCase(key.charAt(0));
                if ((upper >= 'A' && upper <= 'Z') || (upper >= '0' && upper <= '9')) {
                    return upper;
                }
            }
        }
        return 0;
    }
}
