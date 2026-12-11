package com.potg.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Map;
import org.junit.jupiter.api.Test;

class CdpKeyMapperTest {

    @Test
    void printableCharacterProducesKeyDownWithText() {
        Map<String, Object> p = CdpKeyMapper.toCdpParams("keydown", "a", "KeyA", 0);
        assertEquals("keyDown", p.get("type"));
        assertEquals("a", p.get("text"));
        assertEquals("a", p.get("unmodifiedText"));
        assertEquals(65, p.get("windowsVirtualKeyCode"));
    }

    @Test
    void enterProducesCarriageReturnText() {
        Map<String, Object> p = CdpKeyMapper.toCdpParams("keydown", "Enter", "Enter", 0);
        assertEquals("keyDown", p.get("type"));
        assertEquals("\r", p.get("text"));
        assertEquals(13, p.get("windowsVirtualKeyCode"));
    }

    @Test
    void shortcutWithCtrlUsesRawKeyDownWithoutText() {
        Map<String, Object> p = CdpKeyMapper.toCdpParams("keydown", "a", "KeyA", CdpKeyMapper.MOD_CTRL);
        assertEquals("rawKeyDown", p.get("type"));
        assertFalse(p.containsKey("text"));
        assertEquals(2, p.get("modifiers"));
        assertEquals(65, p.get("windowsVirtualKeyCode"));
    }

    @Test
    void navigationKeysMapVirtualKeyCodes() {
        assertEquals(9, CdpKeyMapper.toCdpParams("keydown", "Tab", "Tab", 0).get("windowsVirtualKeyCode"));
        assertEquals(8, CdpKeyMapper.toCdpParams("keydown", "Backspace", "Backspace", 0).get("windowsVirtualKeyCode"));
        assertEquals(40, CdpKeyMapper.toCdpParams("keydown", "ArrowDown", "ArrowDown", 0).get("windowsVirtualKeyCode"));
    }

    @Test
    void keyupProducesKeyUpWithoutText() {
        Map<String, Object> p = CdpKeyMapper.toCdpParams("keyup", "a", "KeyA", 0);
        assertEquals("keyUp", p.get("type"));
        assertFalse(p.containsKey("text"));
    }

    @Test
    void altGrPrintableCharacterIncludesText() {
        Map<String, Object> p = CdpKeyMapper.toCdpParams(
                "keydown", "@", "KeyQ", CdpKeyMapper.MOD_CTRL | CdpKeyMapper.MOD_ALT);
        assertEquals("keyDown", p.get("type"));
        assertEquals("@", p.get("text"));
    }
}
