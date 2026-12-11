package com.potg.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BrowserBinaryFinderTest {

    @Test
    void prefersExplicitConfiguredPathWhenExecutable() {
        Path expected = Path.of("C:\\custom\\chrome.exe");
        BrowserBinaryFinder finder = new BrowserBinaryFinder(p -> p.equals(expected));

        assertEquals(expected, finder.find(expected.toString(), "Windows 11", "", "", "", "", "").orElseThrow());
    }

    @Test
    void detectsWindowsEdgeWhenPresent() {
        Path edge = Path.of("C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe");
        BrowserBinaryFinder finder = new BrowserBinaryFinder(p -> p.equals(edge));

        assertEquals(edge, finder.find("", "Windows 11", "", "", "C:\\Program Files", "C:\\Program Files (x86)", "").orElseThrow());
    }

    @Test
    void detectsLinuxChromiumFromStandardLocations() {
        Path chromium = Path.of("/usr/bin/chromium");
        BrowserBinaryFinder finder = new BrowserBinaryFinder(p -> p.equals(chromium));

        assertEquals(chromium, finder.find("", "Linux", "", "", "", "", "").orElseThrow());
    }

    @Test
    void fallsBackToPathSearch() {
        Path onPath = Path.of("/opt/bin/google-chrome");
        BrowserBinaryFinder finder = new BrowserBinaryFinder(Set.of(onPath)::contains);

        assertEquals(onPath, finder.find("", "Linux", "/usr/local/bin" + java.io.File.pathSeparator + "/opt/bin", "", "", "", "").orElseThrow());
    }

    @Test
    void returnsEmptyWhenNoBrowserExists() {
        BrowserBinaryFinder finder = new BrowserBinaryFinder(p -> false);
        assertTrue(finder.find("", "Linux", "", "", "", "", "").isEmpty());
    }
}
