import com.alibaba.agentrt.AgentClient;

import java.util.UUID;

public class Chat {
    public static void main(String[] args) throws Exception {
        var env = System.getenv();
        var client =
                new AgentClient(
                        env.getOrDefault("AGENTRT_URL", "http://127.0.0.1:8100"),
                        () -> env.get("AGENTRT_TOKEN"));
        var session =
                env.containsKey("AGENTRT_SESSION")
                        ? client.open(env.get("AGENTRT_SESSION"))
                        : client.create(UUID.randomUUID().toString(), "default", "Java 示例");
        var turn =
                session.submit(
                        env.getOrDefault("AGENTRT_REQUEST", UUID.randomUUID().toString()),
                        args.length > 0 ? args[0] : "请处理这项任务");
        System.out.println(session.sessionId + " " + turn);
        try (var events =
                session.subscribe(
                        null,
                        event -> System.out.println(event.path("type").asText()),
                        Throwable::printStackTrace)) {
            for (int i = 0; i < 120; i++) {
                var current = session.turn(turn);
                switch (current.path("status").asText()) {
                    case "succeeded" -> {
                        System.out.println(current.get("output"));
                        return;
                    }
                    case "failed", "canceled" ->
                            throw new IllegalStateException(current.toString());
                    default -> Thread.sleep(500);
                }
            }
            System.out.println("观察超时，任务仍可通过原标识查询");
        }
    }
}
