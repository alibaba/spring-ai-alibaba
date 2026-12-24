package com.alibaba.agentrt;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

@EnabledIfSystemProperty(named = "agentrt.test.cli", matches = ".+")
class RecoveryExampleTest {
    @Test
    void replacesJvmAndResumesApprovedDecision(@TempDir Path home) throws Exception {
        assertEquals(run(home, "submit"), run(home, "resume"));
    }

    private String run(Path home, String phase) throws Exception {
        Path log = home.resolve(phase + ".log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ManagedExample.class.getName(),
                phase, System.getProperty("agentrt.test.cli"), home.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(45, TimeUnit.SECONDS), () -> read(log));
            assertEquals(0, process.exitValue(), () -> read(log));
            return Files.readAllLines(log).stream().filter(line -> line.startsWith("Turn ")).findFirst().orElseThrow();
        } finally {
            if (process.isAlive()) process.destroy();
        }
    }

    private String read(Path log) {
        try { return Files.readString(log); } catch (Exception e) { return e.getMessage(); }
    }
}
