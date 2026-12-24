package com.alibaba.agentrt;

import static com.alibaba.agentrt.Wire.object;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Own one local Node App Server. Use a private directory per project. Framework Workers
 * stay in this JVM. Codex runs under the App Server's process supervisor.
 */
public final class LocalAppServer implements AutoCloseable {
    private static final Pattern READY = Pattern.compile("Agent App Server · Runtime (http://127[.]0[.]0[.]1:[0-9]+) .*");
    private static final Set<String> PROVIDER_ENV = Set.of("OPENAI_API_KEY", "OPENAI_BASE_URL",
            "AGENTRT_MODEL", "AGENTRT_CODEX_BIN", "CODEX_HOME");

    private final String user = UUID.randomUUID().toString();
    private final String worker = UUID.randomUUID().toString();
    private final String hands = UUID.randomUUID().toString();
    private final FileLock ownership;
    private final Process child;
    private final Thread shutdown;
    private final AtomicBoolean closed = new AtomicBoolean();
    private String endpoint;

    public static LocalAppServer start(Path cli, Path home, ObjectNode definition)
            throws IOException, InterruptedException {
        return start(cli, home, 0, definition, Map.of());
    }

    public static LocalAppServer start(Path cli, Path home, int port, ObjectNode definition,
            Map<String, String> provider) throws IOException, InterruptedException {
        String harness = definition.required("harness").asText();
        if (!Set.of("spring-ai", "agentscope", "agentscope-harness", "codex").contains(harness)
                || port < 0 || port > 65535 || !PROVIDER_ENV.containsAll(provider.keySet()))
            throw new IllegalArgumentException("Unsupported harness, port or provider setting");
        if (!Files.isRegularFile(cli)) throw new IOException("Build or install the Agent Runtime CLI (agentrt) first");
        var directory = Files.createDirectories(home).toRealPath();
        var lock = FileChannel.open(directory.resolve(".java-owner"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        try {
            var ownership = lock.tryLock();
            if (ownership == null) throw new IOException("App Server directory already in use");
            return new LocalAppServer(cli.toRealPath(), directory, port, definition, provider, ownership);
        } catch (Exception ex) {
            lock.close();
            if (ex instanceof OverlappingFileLockException)
                throw new IOException("App Server directory already in use", ex);
            throw ex;
        }
    }

    private LocalAppServer(Path cli, Path home, int port, ObjectNode definition,
            Map<String, String> provider, FileLock ownership) throws IOException, InterruptedException {
        this.ownership = ownership;
        String harness = definition.required("harness").asText();
        String mode = harness.equals("codex") ? "subprocess" : "remote";
        var config = object();
        config.putArray("agents").add(definition);
        var tokens = config.putObject("tokens");
        tokens.putObject(user).put("tenant", "local").put("kind", "user").put("subject", "developer");
        tokens.putObject(worker).put("tenant", "local").put("kind", "worker")
                .put("subject", "app").putArray("harnesses").add(harness);
        tokens.putObject(hands).put("tenant", "local").put("kind", "hands")
                .put("subject", "java").put("target", "java-tools");
        var builder = new ProcessBuilder("node", cli.toString(), "server", "--harness", harness, "--mode", mode)
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        var env = builder.environment();
        env.keySet().retainAll(Set.of("PATH", "HOME", "TMPDIR", "SystemRoot", "TEMP"));
        env.putAll(provider);
        env.put("AGENTRT_LOCAL_PORT", String.valueOf(port));
        env.put("AGENTRT_HOST", "127.0.0.1");
        env.put("AGENTRT_CONFIG_JSON", config.toString());
        env.put("AGENTRT_WORKER_TOKEN", worker);
        env.put("AGENTRT_APP_HOME", home.toString());
        child = builder.start();
        shutdown = new Thread(this::close, "agentrt-local-shutdown");
        try {
            Runtime.getRuntime().addShutdownHook(shutdown);
            var ready = new CompletableFuture<String>();
            var reader = new Thread(() -> {
                try (var output = child.inputReader()) {
                    String line;
                    while ((line = output.readLine()) != null) {
                        var match = READY.matcher(line);
                        if (match.matches()) ready.complete(match.group(1));
                    }
                    ready.completeExceptionally(new IOException("CLI exited before startup"));
                } catch (IOException ex) {
                    ready.completeExceptionally(ex);
                }
            }, "agentrt-local-startup");
            reader.setDaemon(true);
            reader.start();
            endpoint = ready.get(25, TimeUnit.SECONDS);
            if (port != 0 && !endpoint.equals("http://127.0.0.1:" + port))
                throw new IOException("Unexpected App Server port");
            var caps = new AgentClient(endpoint, this::workerToken).invoke("worker/capabilities", object());
            if (!child.isAlive() || !harness.equals(caps.at("/harnesses/0").asText()))
                throw new IOException("App Server failed the Worker identity or protocol check");
        } catch (ExecutionException | TimeoutException ex) {
            close();
            throw new IOException("App Server did not become ready", ex);
        } catch (Exception ex) {
            close();
            throw ex;
        }
    }

    public String endpoint() { return endpoint; }
    public String userToken() { return user; }
    public String workerToken() { return worker; }
    public String handsToken() { return hands; }
    public AgentClient client() { return new AgentClient(endpoint, this::userToken); }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        child.destroy();
        try {
            if (!child.waitFor(8, TimeUnit.SECONDS)) child.destroyForcibly().waitFor();
        } catch (InterruptedException ex) {
            child.destroyForcibly();
            Thread.currentThread().interrupt();
        } finally {
            try {
                ownership.channel().close();
            } catch (IOException ex) {
                throw new IllegalStateException("Cannot release local project directory", ex);
            }
            try {
                Runtime.getRuntime().removeShutdownHook(shutdown);
            } catch (IllegalStateException ignored) {
                // Already shutting down.
            }
        }
    }
}
