package com.potg.remote;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Locates a local Chromium-based browser executable (Chrome, Edge, or Chromium) for CDP control.
 */
public final class BrowserBinaryFinder {

    private final Predicate<Path> isExecutable;

    public BrowserBinaryFinder() {
        this(p -> Files.isRegularFile(p) && Files.isExecutable(p));
    }

    BrowserBinaryFinder(Predicate<Path> isExecutable) {
        this.isExecutable = isExecutable;
    }

    public Optional<Path> find(String configuredPath) {
        return find(configuredPath, System.getProperty("os.name", ""), System.getenv("PATH"),
                System.getenv("LOCALAPPDATA"), System.getenv("PROGRAMFILES"),
                System.getenv("PROGRAMFILES(X86)"), System.getenv("POTG_REMOTE_BROWSER_PATH"));
    }

    Optional<Path> find(
            String configuredPath,
            String osName,
            String pathEnv,
            String localAppData,
            String programFiles,
            String programFilesX86,
            String envOverride) {

        for (String explicit : List.of(nullToEmpty(configuredPath), nullToEmpty(envOverride))) {
            if (!explicit.isBlank()) {
                Path candidate = Path.of(explicit.trim());
                if (isExecutable.test(candidate)) {
                    return Optional.of(candidate);
                }
            }
        }

        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        List<Path> candidates = new ArrayList<>();

        if (os.contains("win")) {
            addIfNonBlank(candidates, programFilesX86, "Microsoft", "Edge", "Application", "msedge.exe");
            addIfNonBlank(candidates, programFiles, "Microsoft", "Edge", "Application", "msedge.exe");
            addIfNonBlank(candidates, programFiles, "Google", "Chrome", "Application", "chrome.exe");
            addIfNonBlank(candidates, programFilesX86, "Google", "Chrome", "Application", "chrome.exe");
            addIfNonBlank(candidates, localAppData, "Google", "Chrome", "Application", "chrome.exe");
            addIfNonBlank(candidates, localAppData, "Chromium", "Application", "chrome.exe");
            findPlaywrightChromium(localAppData, "win").ifPresent(candidates::add);
            for (String exe : List.of("msedge.exe", "chrome.exe", "chromium.exe")) {
                searchPath(pathEnv, exe).ifPresent(candidates::add);
            }
        } else if (os.contains("mac")) {
            candidates.add(Path.of("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"));
            candidates.add(Path.of("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"));
            candidates.add(Path.of("/Applications/Chromium.app/Contents/MacOS/Chromium"));
        } else {
            for (String fixed : List.of(
                    "/usr/bin/chromium",
                    "/usr/bin/chromium-browser",
                    "/usr/bin/google-chrome",
                    "/usr/bin/google-chrome-stable",
                    "/usr/bin/microsoft-edge")) {
                candidates.add(Path.of(fixed));
            }
            for (String bin : List.of("chromium", "chromium-browser", "google-chrome", "microsoft-edge")) {
                searchPath(pathEnv, bin).ifPresent(candidates::add);
            }
        }

        for (Path candidate : candidates) {
            if (isExecutable.test(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    private static void addIfNonBlank(List<Path> out, String base, String... parts) {
        if (base != null && !base.isBlank()) {
            out.add(Path.of(base, parts));
        }
    }

    private Optional<Path> searchPath(String pathEnv, String executableName) {
        if (pathEnv == null || pathEnv.isBlank()) {
            return Optional.empty();
        }
        String sep = java.io.File.pathSeparator;
        for (String dir : pathEnv.split(java.util.regex.Pattern.quote(sep))) {
            if (dir.isBlank()) {
                continue;
            }
            try {
                Path candidate = Path.of(dir.trim(), executableName);
                if (isExecutable.test(candidate)) {
                    return Optional.of(candidate);
                }
            } catch (RuntimeException ignored) {
                // ignore malformed PATH entries
            }
        }
        return Optional.empty();
    }

    private Optional<Path> findPlaywrightChromium(String localAppData, String platform) {
        if (localAppData == null || localAppData.isBlank() || !"win".equals(platform)) {
            return Optional.empty();
        }
        Path root = Path.of(localAppData, "ms-playwright");
        if (!Files.isDirectory(root)) {
            return Optional.empty();
        }
        try (Stream<Path> dirs = Files.list(root)) {
            return dirs.filter(d -> d.getFileName().toString().startsWith("chromium-"))
                    .map(d -> d.resolve("chrome-win").resolve("chrome.exe"))
                    .filter(isExecutable)
                    .findFirst();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
