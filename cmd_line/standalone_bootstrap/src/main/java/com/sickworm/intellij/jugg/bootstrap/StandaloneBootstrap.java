package com.sickworm.intellij.jugg.bootstrap;

import com.google.gson.Gson;
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Loads exactly the ordered standalone runtime snapshot selected by its active manifest. */
public final class StandaloneBootstrap {
    private static final Gson GSON = new Gson();
    private static final String MAIN_CLASS = "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap";
    private static final String DAEMON_MAIN_CLASS = "com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt";
    private static final String STOP_ALL_ARGUMENT = "--stop-all";
    private static final String VERIFY_ARGUMENT = "--verify";
    private static final String ROOT_ARGUMENT = "-Djugg.root.dir=";
    private static final String INSTALL_DIR_PROPERTY = "jugg.install.dir";
    private static final String STANDALONE_LEASE_TYPE = "standalone";
    private static final long MAX_LEASE_METADATA_BYTES = 64 * 1024L;
    private static final long STOP_TIMEOUT_MILLIS = 5_000L;

    private StandaloneBootstrap() {}

    public static void main(String[] args) throws Exception {
        File root = JuggGlobalPathManager.resolveRootDir();
        if (isStopAll(args)) {
            List<Long> stopped = stopAllDaemons(root, STOP_TIMEOUT_MILLIS);
            if (stopped.isEmpty()) {
                System.out.println("No Jugg standalone Runtime is running.");
            } else {
                System.out.println("Stopped all Jugg standalone Runtimes" +
                        " (PID: " + stopped.stream().map(String::valueOf).collect(Collectors.joining(", ")) + ").");
            }
            return;
        }
        File hotUpdate = resolveHotUpdateDir(root);
        Manifest manifest = read(new File(hotUpdate, "standalone_load_manifest.json"), Manifest.class);
        if (manifest == null || manifest.jarFileNames == null || manifest.jarFileNames.isEmpty()) {
            throw new IllegalStateException("Jugg standalone is not installed");
        }
        if (args.length == 1 && "--verify".equals(args[0])) {
            verify(new File(hotUpdate, "jars"), manifest);
            System.out.println("Jugg standalone verified: " + manifest.releaseBuildId);
            return;
        }
        launch(new File(hotUpdate, "jars"), manifest, args);
    }

    /** Stops every standalone daemon process launched from the same Jugg root. */
    static List<Long> stopAllDaemons(File root, long timeoutMillis) throws Exception {
        long currentPid = ProcessHandle.current().pid();
        String rootKey = pathKey(root);
        Map<Long, ProcessHandle> discovered = new LinkedHashMap<>();
        // Primary cross-platform discovery via active process leases (works on Windows where ProcessHandle arguments are empty).
        for (long pid : liveStandaloneLeasePids(rootKey, currentPid)) {
            ProcessHandle.of(pid)
                    .filter(ProcessHandle::isAlive)
                    .ifPresent(handle -> discovered.put(pid, handle));
        }
        // Fallback scan for standalone daemons without an active process lease.
        try (Stream<ProcessHandle> processes = ProcessHandle.allProcesses()) {
            processes
                    .filter(process -> process.pid() != currentPid)
                    .filter(process -> isStandaloneDaemon(process, rootKey))
                    .forEach(process -> discovered.putIfAbsent(process.pid(), process));
        }
        List<ProcessHandle> daemons = discovered.values().stream()
                .sorted(Comparator.comparingLong(ProcessHandle::pid))
                .collect(Collectors.toList());
        if (daemons.isEmpty()) return List.of();

        List<ProcessHandle> graceful = daemons.stream()
                .filter(ProcessHandle::supportsNormalTermination)
                .collect(Collectors.toList());
        graceful.forEach(ProcessHandle::destroy);
        waitForExit(graceful, timeoutMillis);
        List<ProcessHandle> survivors = daemons.stream().filter(ProcessHandle::isAlive).collect(Collectors.toList());
        survivors.forEach(ProcessHandle::destroyForcibly);
        waitForExit(survivors, timeoutMillis);
        List<Long> alive = survivors.stream().filter(ProcessHandle::isAlive).map(ProcessHandle::pid).collect(Collectors.toList());
        if (!alive.isEmpty()) throw new IllegalStateException("Failed to stop standalone Runtime processes: " + alive);
        return daemons.stream().map(ProcessHandle::pid).collect(Collectors.toList());
    }

    private static Set<Long> liveStandaloneLeasePids(String rootKey, long currentPid) {
        File leaseDir = JuggGlobalPathManager.INSTANCE.getProcessLeaseDir();
        File[] files = leaseDir.listFiles();
        if (files == null || files.length == 0) return Set.of();
        String selfPrefix = currentPid + "-";
        Set<Long> pids = new LinkedHashSet<>();
        for (File file : files) {
            String name = file.getName();
            if (!name.endsWith(".lock") || name.startsWith(selfPrefix) || !file.isFile()) continue;
            Long pid = readLiveStandaloneLeasePid(file, rootKey, currentPid);
            if (pid != null) pids.add(pid);
        }
        return pids;
    }

    private static Long readLiveStandaloneLeasePid(File file, String rootKey, long currentPid) {
        try (FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            FileLock probe;
            try {
                probe = channel.tryLock(0L, 1L, false);
            } catch (OverlappingFileLockException ignored) {
                return null;
            }
            if (probe != null) {
                probe.release();
                return null;
            }
            long size = channel.size() - 1L;
            if (size <= 0L || size > MAX_LEASE_METADATA_BYTES) return null;
            ByteBuffer buffer = ByteBuffer.allocate((int) size);
            long position = 1L;
            while (buffer.hasRemaining()) {
                int read = channel.read(buffer, position);
                if (read <= 0) break;
                position += read;
            }
            String content = new String(buffer.array(), 0, buffer.position(), StandardCharsets.UTF_8);
            String[] lines = content.split("\n", -1);
            if (lines.length < 3) return null;
            String type = stripTrailingCarriageReturn(lines[0]);
            String pidText = stripTrailingCarriageReturn(lines[1]);
            String leaseRoot = stripTrailingCarriageReturn(lines[2]);
            if (!STANDALONE_LEASE_TYPE.equals(type) || leaseRoot.isEmpty()) return null;
            if (!rootKey.equals(pathKey(leaseRoot))) return null;
            long pid = Long.parseLong(pidText);
            return pid == currentPid ? null : pid;
        } catch (IOException | NumberFormatException ignored) {
            return null;
        }
    }

    private static String stripTrailingCarriageReturn(String value) {
        return value.endsWith("\r") ? value.substring(0, value.length() - 1) : value;
    }

    private static boolean isStopAll(String[] args) {
        if (args.length == 1 && STOP_ALL_ARGUMENT.equals(args[0])) return true;
        for (String argument : args) {
            if (STOP_ALL_ARGUMENT.equals(argument)) {
                throw new IllegalArgumentException("--stop-all does not accept other arguments");
            }
        }
        return false;
    }

    static File resolveHotUpdateDir(File root) {
        File hotUpdate = new File(root, "hot_update");
        if (new File(hotUpdate, "standalone_load_manifest.json").isFile()) {
            return hotUpdate;
        }
        String installDir = System.getProperty(INSTALL_DIR_PROPERTY);
        if (installDir != null && !installDir.isBlank()) {
            return new File(installDir.trim(), "hot_update");
        }
        return hotUpdate;
    }

    static boolean isStandaloneDaemon(ProcessHandle process, String rootKey) {
        List<String> arguments = extractArguments(process.info());
        boolean isBootstrap = arguments.contains(MAIN_CLASS);
        boolean isDaemon = arguments.contains(DAEMON_MAIN_CLASS);
        if (!isBootstrap && !isDaemon) return false;
        if (isControlInvocation(arguments)) return false;
        // Isolated JuggDaemonKt processes configured via JUGG_ROOT_DIR are discovered strictly via JuggProcessLease;
        // only StandaloneBootstrap may fall back to configuredRootDir when -Djugg.root.dir= is omitted.
        String processRootKey = processRootKey(arguments, isBootstrap);
        return processRootKey != null && rootKey.equals(processRootKey);
    }

    private static boolean isControlInvocation(List<String> arguments) {
        return arguments.contains(STOP_ALL_ARGUMENT) || arguments.contains(VERIFY_ARGUMENT);
    }

    private static String processRootKey(List<String> arguments, boolean allowConfiguredFallback) {
        for (String argument : arguments) {
            if (argument.startsWith(ROOT_ARGUMENT)) {
                String value = stripSurroundingQuotes(argument.substring(ROOT_ARGUMENT.length()));
                if (!value.isBlank()) return pathKey(value);
            }
        }
        return allowConfiguredFallback ? pathKey(JuggGlobalPathManager.INSTANCE.getConfiguredRootDir()) : null;
    }

    private static List<String> extractArguments(ProcessHandle.Info info) {
        String[] rawArguments = info.arguments().orElse(null);
        if (rawArguments != null && rawArguments.length > 0) {
            return Arrays.asList(rawArguments);
        }
        return tokenizeCommandLine(info.commandLine().orElse(null));
    }

    private static List<String> tokenizeCommandLine(String commandLine) {
        if (commandLine == null || commandLine.isBlank()) return List.of();
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean hasToken = false;
        for (int index = 0; index < commandLine.length(); index++) {
            char ch = commandLine.charAt(index);
            if (ch == '"') {
                inQuotes = !inQuotes;
                hasToken = true;
            } else if (Character.isWhitespace(ch) && !inQuotes) {
                if (hasToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    hasToken = false;
                }
            } else {
                current.append(ch);
                hasToken = true;
            }
        }
        if (hasToken) tokens.add(current.toString());
        return tokens;
    }

    private static String stripSurroundingQuotes(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && value.charAt(start) == '"') start++;
        while (end > start && value.charAt(end - 1) == '"') end--;
        return value.substring(start, end);
    }

    private static String pathKey(String path) {
        return pathKey(new File(path));
    }

    private static String pathKey(File path) {
        String canonical = canonicalPath(path);
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return osName.contains("mac") || osName.contains("win") ? canonical.toLowerCase(Locale.ROOT) : canonical;
    }

    private static String canonicalPath(File path) {
        try {
            return path.getCanonicalPath();
        } catch (Exception ignored) {
            return path.getAbsolutePath();
        }
    }

    private static void waitForExit(List<ProcessHandle> processes, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (processes.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
    }

    private static void launch(File storageDir, Manifest manifest, String[] args) throws Exception {
        URL[] urls = runtimeUrls(storageDir, manifest);
        // Keep the runtime class loader open until JVM exit so shutdown hooks can load cleanup classes.
        URLClassLoader loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
        ClassLoader previousContextClassLoader = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(loader);
        try {
            Class<?> entry = Class.forName("com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt", true, loader);
            Method main = entry.getMethod("main", String[].class);
            try {
                main.invoke(null, (Object) args);
            } catch (InvocationTargetException error) {
                throw rethrow(error.getCause());
            }
        } finally {
            Thread.currentThread().setContextClassLoader(previousContextClassLoader);
        }
    }

    private static void verify(File storageDir, Manifest manifest) throws Exception {
        try (URLClassLoader loader = new URLClassLoader(runtimeUrls(storageDir, manifest), ClassLoader.getPlatformClassLoader())) {
            Class.forName("com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt", true, loader);
        }
    }

    private static URL[] runtimeUrls(File storageDir, Manifest manifest) throws Exception {
        URL[] urls = new URL[manifest.jarFileNames.size()];
        for (int i = 0; i < urls.length; i++) {
            File jar = new File(storageDir, manifest.jarFileNames.get(i));
            if (!jar.isFile()) throw new IllegalStateException("Standalone runtime JAR is missing: " + jar.getName());
            urls[i] = jar.toURI().toURL();
        }
        return urls;
    }

    private static <T> T read(File file, Class<T> type) throws Exception {
        if (!file.isFile()) return null;
        return GSON.fromJson(Files.readString(file.toPath()), type);
    }

    private static Exception rethrow(Throwable error) {
        return error instanceof Exception ? (Exception) error : new RuntimeException(error);
    }

    private static final class Manifest {
        String releaseBuildId;
        List<String> jarFileNames;
        Map<String, String> jarSha256;
    }

}
