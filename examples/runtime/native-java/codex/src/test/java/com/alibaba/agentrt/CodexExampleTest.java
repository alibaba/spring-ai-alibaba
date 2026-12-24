package com.alibaba.agentrt;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@EnabledIfSystemProperty(named = "agentrt.test.codex", matches = ".+")
class CodexExampleTest {
    @Test
    void nativeCodexReceivesJvmResult(@TempDir Path home) throws Exception {
        var cli = Path.of(System.getProperty("agentrt.test.cli"));
        var fixture = cli.getParent().resolve("../../../tests/runtime/e2e/fixture.mjs").normalize();
        var builder = new ProcessBuilder("node", fixture.toString()).redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.environment().put("PORT", "0");
        builder.environment().put("FIXTURE_HOST", "127.0.0.1");
        var backend = builder.start();
        try {
            String base = backend.inputReader().readLine();
            assertTrue(base.startsWith("http://127.0.0.1:"));
            var provider = Map.of("OPENAI_BASE_URL", base + "/v1", "OPENAI_API_KEY", "fixture",
                    "AGENTRT_MODEL", "gpt-5.4", "AGENTRT_CODEX_BIN", System.getProperty("agentrt.test.codex"));
            assertEquals("Completed artifact-demo", CodexExample.run(cli, home, provider));
        } finally {
            backend.destroy();
            if (!backend.waitFor(3, TimeUnit.SECONDS)) backend.destroyForcibly();
        }
    }
}
