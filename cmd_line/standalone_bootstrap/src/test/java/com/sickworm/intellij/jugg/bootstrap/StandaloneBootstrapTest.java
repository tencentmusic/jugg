package com.sickworm.intellij.jugg.bootstrap;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Collectors;
import javax.tools.ToolProvider;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertTrue;

public class StandaloneBootstrapTest {
    @Test
    public void startupFailureKeepsActiveManifest() throws Exception {
        Path root = Files.createTempDirectory("jugg-bootstrap-failure");
        Path hotUpdate = Files.createDirectories(root.resolve("hot_update"));
        Files.writeString(hotUpdate.resolve("standalone_load_manifest.json"), manifest("broken-build"));
        String previousRoot = System.getProperty("jugg.root.dir");
        try {
            System.setProperty("jugg.root.dir", root.toString());
            StandaloneBootstrap.main(new String[0]);
            fail("Expected startup failure");
        } catch (IllegalStateException expected) {
        } finally {
            if (previousRoot == null) System.clearProperty("jugg.root.dir");
            else System.setProperty("jugg.root.dir", previousRoot);
        }
        assertTrue(Files.readString(hotUpdate.resolve("standalone_load_manifest.json")).contains("broken-build"));
    }

    @Test
    public void stopAllOnlyStopsStandaloneDaemonsFromTheSameRoot() throws Exception {
        Path temp = Files.createTempDirectory("jugg-bootstrap-stop");
        Path root = Files.createDirectories(temp.resolve("root"));
        Path foreignRoot = Files.createDirectories(temp.resolve("foreign-root"));
        Path targetProject = Files.createDirectories(temp.resolve("target-project"));
        Path otherProject = Files.createDirectories(temp.resolve("other-project"));
        Path classes = compileFakeStandaloneBootstrap(temp);
        List<Process> processes = new ArrayList<>();
        try {
            Process splitArgument = startFakeStandaloneDaemon(classes, root, targetProject, false, temp.resolve("split.ready"));
            Process equalsArgument = startFakeStandaloneDaemon(classes, root, targetProject, true, temp.resolve("equals.ready"));
            Process otherProjectProcess = startFakeStandaloneDaemon(classes, root, otherProject, false, temp.resolve("other.ready"));
            Process foreignRootProcess = startFakeStandaloneDaemon(classes, foreignRoot, targetProject, false, temp.resolve("foreign.ready"));
            Process unrelatedProcess = startFakeUnrelatedProcess(classes, root, targetProject, temp.resolve("unrelated.ready"));
            Process verifyProcess = startFakeStandaloneControl(classes, root, "--verify", temp.resolve("verify.ready"));
            Process stopProcess = startFakeStandaloneControl(classes, root, "--stop-all", temp.resolve("stop.ready"));
            processes.add(splitArgument);
            processes.add(equalsArgument);
            processes.add(otherProjectProcess);
            processes.add(foreignRootProcess);
            processes.add(unrelatedProcess);
            processes.add(verifyProcess);
            processes.add(stopProcess);

            List<Long> stopped = StandaloneBootstrap.stopAllDaemons(root.toFile(), 2_000L);

            assertEquals(
                    List.of(splitArgument.pid(), equalsArgument.pid(), otherProjectProcess.pid())
                            .stream()
                            .sorted()
                            .collect(Collectors.toList()),
                    stopped.stream().sorted().collect(Collectors.toList())
            );
            assertTrue(splitArgument.waitFor(2, TimeUnit.SECONDS));
            assertTrue(equalsArgument.waitFor(2, TimeUnit.SECONDS));
            assertTrue(otherProjectProcess.waitFor(2, TimeUnit.SECONDS));
            assertFalse(foreignRootProcess.waitFor(200, TimeUnit.MILLISECONDS));
            assertFalse(unrelatedProcess.waitFor(200, TimeUnit.MILLISECONDS));
            assertFalse(verifyProcess.waitFor(200, TimeUnit.MILLISECONDS));
            assertFalse(stopProcess.waitFor(200, TimeUnit.MILLISECONDS));
        } finally {
            processes.forEach(Process::destroyForcibly);
        }
    }

    @Test
    public void stopAllStopsZeroProjectStandaloneDaemons() throws Exception {
        Path temp = Files.createTempDirectory("jugg-bootstrap-stop-zero-project");
        Path root = Files.createDirectories(temp.resolve("root"));
        Path foreignRoot = Files.createDirectories(temp.resolve("foreign-root"));
        Path classes = compileFakeStandaloneBootstrap(temp);
        List<Process> processes = new ArrayList<>();
        try {
            Process zeroProjectDaemon = startFakeJavaProcess(
                    classes,
                    root,
                    temp.resolve("zero.ready"),
                    "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
                    null,
                    List.of()
            );
            Process foreignZeroProjectDaemon = startFakeJavaProcess(
                    classes,
                    foreignRoot,
                    temp.resolve("foreign-zero.ready"),
                    "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
                    null,
                    List.of()
            );
            Process verifyProcess = startFakeStandaloneControl(classes, root, "--verify", temp.resolve("verify.ready"));
            Process stopProcess = startFakeStandaloneControl(classes, root, "--stop-all", temp.resolve("stop.ready"));
            processes.add(zeroProjectDaemon);
            processes.add(foreignZeroProjectDaemon);
            processes.add(verifyProcess);
            processes.add(stopProcess);

            List<Long> stopped = StandaloneBootstrap.stopAllDaemons(root.toFile(), 2_000L);

            assertEquals(List.of(zeroProjectDaemon.pid()), stopped);
            assertTrue(zeroProjectDaemon.waitFor(2, TimeUnit.SECONDS));
            assertFalse(foreignZeroProjectDaemon.waitFor(200, TimeUnit.MILLISECONDS));
            assertFalse(verifyProcess.waitFor(200, TimeUnit.MILLISECONDS));
            assertFalse(stopProcess.waitFor(200, TimeUnit.MILLISECONDS));
        } finally {
            processes.forEach(Process::destroyForcibly);
        }
    }

    @Test
    public void stopAllStopsLeaseBackedDaemonsWithoutBootstrapArguments() throws Exception {
        Path temp = Files.createTempDirectory("jugg-bootstrap-stop-lease");
        Path isolatedHome = Files.createDirectories(temp.resolve("home"));
        Path leaseDir = Files.createDirectories(isolatedHome.resolve(".jugg-instances"));
        Path root = Files.createDirectories(temp.resolve("root"));
        Path foreignRoot = Files.createDirectories(temp.resolve("foreign-root"));
        Path classes = compileFakeLeaseHolder(temp);
        List<Process> processes = new ArrayList<>();
        try {
            Process targetLeaseDaemon = startFakeLeaseProcess(
                    classes, leaseDir, "standalone", root, temp.resolve("target.ready"));
            Process foreignLeaseDaemon = startFakeLeaseProcess(
                    classes, leaseDir, "standalone", foreignRoot, temp.resolve("foreign.ready"));
            Process ideaLeaseProcess = startFakeLeaseProcess(
                    classes, leaseDir, "idea", root, temp.resolve("idea.ready"));
            processes.add(targetLeaseDaemon);
            processes.add(foreignLeaseDaemon);
            processes.add(ideaLeaseProcess);

            // An unlocked stale lease file referencing a live process must not be treated as active.
            Path staleLock = leaseDir.resolve(ideaLeaseProcess.pid() + "-stale.lock");
            byte[] staleMetadata = ("standalone\n" + ideaLeaseProcess.pid() + "\n" + root.toFile().getCanonicalPath())
                    .getBytes(StandardCharsets.UTF_8);
            byte[] staleBytes = new byte[staleMetadata.length + 1];
            System.arraycopy(staleMetadata, 0, staleBytes, 1, staleMetadata.length);
            Files.write(staleLock, staleBytes);

            File javaBin = new File(System.getProperty("java.home"), "bin/java");
            Process stopCommand = new ProcessBuilder(
                    javaBin.getPath(),
                    "-Duser.home=" + isolatedHome,
                    "-Djugg.root.dir=" + root,
                    "-cp",
                    System.getProperty("java.class.path"),
                    "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
                    "--stop-all"
            ).redirectErrorStream(true).start();
            assertTrue("StandaloneBootstrap --stop-all timed out", stopCommand.waitFor(15, TimeUnit.SECONDS));
            String output = new String(stopCommand.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

            assertEquals("StandaloneBootstrap --stop-all failed: " + output, 0, stopCommand.exitValue());
            assertTrue("Expected stopped PID in output, got: " + output,
                    output.contains("PID: " + targetLeaseDaemon.pid()));
            assertTrue(targetLeaseDaemon.waitFor(2, TimeUnit.SECONDS));
            assertFalse(foreignLeaseDaemon.waitFor(200, TimeUnit.MILLISECONDS));
            assertFalse(ideaLeaseProcess.waitFor(200, TimeUnit.MILLISECONDS));
        } finally {
            processes.forEach(Process::destroyForcibly);
        }
    }

    @Test
    public void stopAllForcesDaemonThatBlocksNormalShutdown() throws Exception {
        Path temp = Files.createTempDirectory("jugg-bootstrap-force-stop");
        Path root = Files.createDirectories(temp.resolve("root"));
        Path project = Files.createDirectories(temp.resolve("project"));
        Path classes = compileFakeStandaloneBootstrap(temp);
        Path shutdownStarted = temp.resolve("shutdown.started");
        Process process = startFakeJavaProcess(
                classes,
                root,
                temp.resolve("blocking.ready"),
                "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
                shutdownStarted,
                List.of("--project-dir", project.toString())
        );
        try {
            boolean supportsNormalTermination = process.toHandle().supportsNormalTermination();
            assertEquals(List.of(process.pid()), StandaloneBootstrap.stopAllDaemons(root.toFile(), 200L));
            assertTrue(process.waitFor(2, TimeUnit.SECONDS));
            assertEquals("Unexpected shutdown hook behavior", supportsNormalTermination, shutdownStarted.toFile().isFile());
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    public void stopAllIsIdempotentWhenNoDaemonMatches() throws Exception {
        Path temp = Files.createTempDirectory("jugg-bootstrap-stop-empty");

        assertTrue(StandaloneBootstrap.stopAllDaemons(temp.resolve("root").toFile(), 100L).isEmpty());
    }

    @Test
    public void stopAllCommandDoesNotRequireAnInstalledRuntimeManifest() throws Exception {
        Path temp = Files.createTempDirectory("jugg-bootstrap-stop-without-manifest");
        String previousRoot = System.getProperty("jugg.root.dir");
        try {
            System.setProperty("jugg.root.dir", temp.resolve("root").toString());
            StandaloneBootstrap.main(new String[]{"--stop-all"});
        } finally {
            if (previousRoot == null) System.clearProperty("jugg.root.dir");
            else System.setProperty("jugg.root.dir", previousRoot);
        }
    }

    @Test
    public void launchKeepsRuntimeClassLoaderOpenForShutdownHooksOnExit() throws Exception {
        Path temp = Files.createTempDirectory("jugg-bootstrap-shutdown-hook");
        Path root = Files.createDirectories(temp.resolve("root"));
        Path hotUpdate = Files.createDirectories(root.resolve("hot_update"));
        Path jarsDir = Files.createDirectories(hotUpdate.resolve("jars"));
        Path runtimeJar = buildShutdownHookRuntimeJar(temp, jarsDir.resolve("runtime.jar"));
        Files.writeString(hotUpdate.resolve("standalone_load_manifest.json"), manifest("shutdown-hook-build"));
        Path markerFile = temp.resolve("shutdown.marker");

        File java = new File(System.getProperty("java.home"), "bin/java");
        Process process = new ProcessBuilder(
                java.getPath(),
                "-Djugg.root.dir=" + root,
                "-Dfake.shutdown.marker=" + markerFile,
                "-cp",
                System.getProperty("java.class.path"),
                "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap"
        ).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertTrue("Bootstrap child process did not exit in time: " + output, process.waitFor(10, TimeUnit.SECONDS));
        assertTrue(
                "Shutdown hook must still load classes from runtime JAR " + runtimeJar + "; output: " + output,
                markerFile.toFile().isFile() && "shutdown-hook-loaded-class".equals(Files.readString(markerFile))
        );
    }

    @Test
    public void verifyFallsBackToInstallDirWhenRootDirHasNoManifest() throws Exception {
        Path temp = Files.createTempDirectory("jugg-bootstrap-install-dir-fallback");
        Path emptyIsolatedRoot = Files.createDirectories(temp.resolve("isolated-root"));
        Path installedRoot = Files.createDirectories(temp.resolve("installed-root"));
        Path hotUpdate = Files.createDirectories(installedRoot.resolve("hot_update"));
        Path jarsDir = Files.createDirectories(hotUpdate.resolve("jars"));
        buildShutdownHookRuntimeJar(temp, jarsDir.resolve("runtime.jar"));
        Files.writeString(hotUpdate.resolve("standalone_load_manifest.json"), manifest("isolated-verify-build"));

        File java = new File(System.getProperty("java.home"), "bin/java");
        Process process = new ProcessBuilder(
                java.getPath(),
                "-Djugg.root.dir=" + emptyIsolatedRoot,
                "-Djugg.install.dir=" + installedRoot,
                "-cp",
                System.getProperty("java.class.path"),
                "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
                "--verify"
        ).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue("Bootstrap --verify timed out: " + output, process.waitFor(10, TimeUnit.SECONDS));
        assertEquals("Bootstrap --verify should fall back to -Djugg.install.dir: " + output, 0, process.exitValue());
        assertTrue("Expected verified build output, got: " + output,
                output.contains("Jugg standalone verified: isolated-verify-build"));
    }

    @Test
    public void stopAllSparesJuggDaemonWithoutRootPropertyForConfiguredRoot() throws Exception {
        Path temp = Files.createTempDirectory("jugg-bootstrap-spare-env-daemon");
        Path isolatedHome = Files.createDirectories(temp.resolve("home"));
        Path configuredRoot = isolatedHome.resolve(".jugg");
        Path isolatedRoot = Files.createDirectories(temp.resolve("isolated-root"));
        Path daemonSrc = temp.resolve("daemon-src/com/sickworm/intellij/jugg/cmdline/standalone/JuggDaemonKt.java");
        Path daemonClasses = Files.createDirectories(temp.resolve("daemon-classes"));
        Files.createDirectories(daemonSrc.getParent());
        Files.writeString(daemonSrc,
                "package com.sickworm.intellij.jugg.cmdline.standalone;\n" +
                "public final class JuggDaemonKt {\n" +
                "    public static void main(String[] args) throws Exception {\n" +
                "        java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty(\"fake.ready\")), \"ready\");\n" +
                "        Thread.sleep(Long.MAX_VALUE);\n" +
                "    }\n" +
                "}\n");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(
                null, null, null, "-d", daemonClasses.toString(), daemonSrc.toString()));

        Path readyFile = temp.resolve("env-daemon.ready");
        File java = new File(System.getProperty("java.home"), "bin/java");
        ProcessBuilder daemonBuilder = new ProcessBuilder(
                java.getPath(),
                "-Dfake.ready=" + readyFile,
                "-cp",
                daemonClasses.toString(),
                "com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt"
        );
        daemonBuilder.environment().put("JUGG_ROOT_DIR", isolatedRoot.toString());
        Process envOnlyDaemon = daemonBuilder.start();
        try {
            for (int attempt = 0; attempt < 100 && !readyFile.toFile().isFile(); attempt++) {
                Thread.sleep(20L);
            }
            assertTrue("Fake JuggDaemonKt did not start", readyFile.toFile().isFile());

            Process stopCommand = new ProcessBuilder(
                    java.getPath(),
                    "-Duser.home=" + isolatedHome,
                    "-Djugg.root.dir=" + configuredRoot,
                    "-cp",
                    System.getProperty("java.class.path"),
                    "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
                    "--stop-all"
            ).redirectErrorStream(true).start();
            assertTrue("StandaloneBootstrap --stop-all timed out", stopCommand.waitFor(15, TimeUnit.SECONDS));
            String output = new String(stopCommand.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals("StandaloneBootstrap --stop-all failed: " + output, 0, stopCommand.exitValue());
            assertFalse("Isolated JuggDaemonKt without -Djugg.root.dir must not be stopped by configured root",
                    envOnlyDaemon.waitFor(200, TimeUnit.MILLISECONDS));
        } finally {
            envOnlyDaemon.destroyForcibly();
            envOnlyDaemon.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private Path buildShutdownHookRuntimeJar(Path temp, Path targetJar) throws Exception {
        Path srcDir = temp.resolve("runtime-src");
        Path classesDir = Files.createDirectories(temp.resolve("runtime-classes"));
        Path helperSource = srcDir.resolve("com/sickworm/intellij/jugg/cmdline/standalone/ShutdownHookAction.java");
        Path daemonSource = srcDir.resolve("com/sickworm/intellij/jugg/cmdline/standalone/JuggDaemonKt.java");
        Files.createDirectories(daemonSource.getParent());
        Files.writeString(helperSource,
                "package com.sickworm.intellij.jugg.cmdline.standalone;\n" +
                "import java.nio.file.Files;\n" +
                "import java.nio.file.Path;\n" +
                "public final class ShutdownHookAction {\n" +
                "    public static void mark(Path marker) throws Exception {\n" +
                "        Files.writeString(marker, \"shutdown-hook-loaded-class\");\n" +
                "    }\n" +
                "}\n");
        Files.writeString(daemonSource,
                "package com.sickworm.intellij.jugg.cmdline.standalone;\n" +
                "import java.nio.file.Path;\n" +
                "public final class JuggDaemonKt {\n" +
                "    public static void main(String[] args) {\n" +
                "        Path marker = Path.of(System.getProperty(\"fake.shutdown.marker\"));\n" +
                "        Runtime.getRuntime().addShutdownHook(new Thread(() -> {\n" +
                "            try {\n" +
                "                ShutdownHookAction.mark(marker);\n" +
                "            } catch (Throwable error) {\n" +
                "                error.printStackTrace();\n" +
                "            }\n" +
                "        }));\n" +
                "        throw new RuntimeException(\"simulated startup failure\");\n" +
                "    }\n" +
                "}\n");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(
                null, null, null, "-d", classesDir.toString(), helperSource.toString(), daemonSource.toString()));
        try (JarOutputStream jar = new JarOutputStream(new FileOutputStream(targetJar.toFile()))) {
            for (String entryName : List.of(
                    "com/sickworm/intellij/jugg/cmdline/standalone/ShutdownHookAction.class",
                    "com/sickworm/intellij/jugg/cmdline/standalone/JuggDaemonKt.class"
            )) {
                jar.putNextEntry(new JarEntry(entryName));
                jar.write(Files.readAllBytes(classesDir.resolve(entryName)));
                jar.closeEntry();
            }
        }
        return targetJar;
    }

    private Path compileFakeStandaloneBootstrap(Path temp) throws Exception {
        Path source = temp.resolve("src/com/sickworm/intellij/jugg/bootstrap/StandaloneBootstrap.java");
        Path unrelatedSource = temp.resolve("src/example/UnrelatedJavaProcess.java");
        Path classes = Files.createDirectories(temp.resolve("classes"));
        Files.createDirectories(source.getParent());
        Files.createDirectories(unrelatedSource.getParent());
        Files.writeString(source,
                "package com.sickworm.intellij.jugg.bootstrap;\n" +
                "public final class StandaloneBootstrap {\n" +
                "    public static void main(String[] args) throws Exception {\n" +
                "        java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty(\"fake.ready\")), \"ready\");\n" +
                "        String shutdownFile = System.getProperty(\"fake.shutdown\");\n" +
                "        if (shutdownFile != null) {\n" +
                "            Runtime.getRuntime().addShutdownHook(new Thread(() -> {\n" +
                "                try {\n" +
                "                    java.nio.file.Files.writeString(java.nio.file.Path.of(shutdownFile), \"started\");\n" +
                "                    Thread.sleep(Long.MAX_VALUE);\n" +
                "                } catch (Exception ignored) {}\n" +
                "            }));\n" +
                "        }\n" +
                "        Thread.sleep(Long.MAX_VALUE);\n" +
                "    }\n" +
                "}\n");
        Files.writeString(unrelatedSource,
                "package example;\n" +
                "public final class UnrelatedJavaProcess {\n" +
                "    public static void main(String[] args) throws Exception {\n" +
                "        java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty(\"fake.ready\")), \"ready\");\n" +
                "        Thread.sleep(Long.MAX_VALUE);\n" +
                "    }\n" +
                "}\n");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(
                null, null, null, "-d", classes.toString(), source.toString(), unrelatedSource.toString()));
        return classes;
    }

    private Process startFakeStandaloneDaemon(
            Path classes,
            Path root,
            Path project,
            boolean equalsArgument,
            Path readyFile
    ) throws Exception {
        List<String> arguments = equalsArgument
                ? List.of("--project-dir=" + project)
                : List.of("--project-dir", project.toString());
        return startFakeJavaProcess(
                classes,
                root,
                readyFile,
                "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
                null,
                arguments
        );
    }

    private Process startFakeUnrelatedProcess(Path classes, Path root, Path project, Path readyFile) throws Exception {
        return startFakeJavaProcess(
                classes,
                root,
                readyFile,
                "example.UnrelatedJavaProcess",
                null,
                List.of("--project-dir", project.toString())
        );
    }

    private Process startFakeStandaloneControl(Path classes, Path root, String argument, Path readyFile) throws Exception {
        return startFakeJavaProcess(
                classes,
                root,
                readyFile,
                "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
                null,
                List.of(argument)
        );
    }

    private Process startFakeJavaProcess(
            Path classes,
            Path root,
            Path readyFile,
            String mainClass,
            Path shutdownFile,
            List<String> arguments
    ) throws Exception {
        File java = new File(System.getProperty("java.home"), "bin/java");
        List<String> command = new ArrayList<>(List.of(
                java.getPath(),
                "-Djugg.root.dir=" + root,
                "-Dfake.ready=" + readyFile,
                "-cp",
                classes.toString(),
                mainClass
        ));
        if (shutdownFile != null) command.add(3, "-Dfake.shutdown=" + shutdownFile);
        command.addAll(arguments);
        Process process = new ProcessBuilder(command).start();
        for (int attempt = 0; attempt < 100 && !readyFile.toFile().isFile(); attempt++) {
            Thread.sleep(20L);
        }
        assertTrue("Fake standalone daemon did not start", readyFile.toFile().isFile());
        return process;
    }

    private Path compileFakeLeaseHolder(Path temp) throws Exception {
        Path source = temp.resolve("lease-src/example/LeaseOnlyDaemon.java");
        Path classes = Files.createDirectories(temp.resolve("lease-classes"));
        Files.createDirectories(source.getParent());
        Files.writeString(source,
                "package example;\n" +
                "import java.io.File;\n" +
                "import java.io.RandomAccessFile;\n" +
                "import java.nio.charset.StandardCharsets;\n" +
                "import java.nio.file.Files;\n" +
                "import java.nio.file.Path;\n" +
                "import java.util.UUID;\n" +
                "public final class LeaseOnlyDaemon {\n" +
                "    public static void main(String[] args) throws Exception {\n" +
                "        File leaseDir = new File(args[0]);\n" +
                "        String type = args[1];\n" +
                "        File root = new File(args[2]);\n" +
                "        Path readyFile = Path.of(args[3]);\n" +
                "        long pid = ProcessHandle.current().pid();\n" +
                "        File lockFile = new File(leaseDir, pid + \"-\" + UUID.randomUUID() + \".lock\");\n" +
                "        try (RandomAccessFile handle = new RandomAccessFile(lockFile, \"rw\")) {\n" +
                "            var lock = handle.getChannel().lock(0L, 1L, false);\n" +
                "            handle.seek(1L);\n" +
                "            handle.write((type + \"\\n\" + pid + \"\\n\" + root.getCanonicalPath()).getBytes(StandardCharsets.UTF_8));\n" +
                "            Files.writeString(readyFile, \"ready\");\n" +
                "            try {\n" +
                "                Thread.sleep(Long.MAX_VALUE);\n" +
                "            } finally {\n" +
                "                lock.release();\n" +
                "            }\n" +
                "        }\n" +
                "    }\n" +
                "}\n");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(
                null, null, null, "-d", classes.toString(), source.toString()));
        return classes;
    }

    private Process startFakeLeaseProcess(
            Path classes,
            Path leaseDir,
            String type,
            Path root,
            Path readyFile
    ) throws Exception {
        File java = new File(System.getProperty("java.home"), "bin/java");
        Process process = new ProcessBuilder(
                java.getPath(),
                "-cp",
                classes.toString(),
                "example.LeaseOnlyDaemon",
                leaseDir.toString(),
                type,
                root.toString(),
                readyFile.toString()
        ).start();
        for (int attempt = 0; attempt < 100 && !readyFile.toFile().isFile(); attempt++) {
            Thread.sleep(20L);
        }
        assertTrue("Fake lease process did not start", readyFile.toFile().isFile());
        return process;
    }

    private String manifest(String buildId) {
        return "{\"releaseBuildId\":\"" + buildId + "\",\"jarFileNames\":[\"runtime.jar\"]}";
    }
}
