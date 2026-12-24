import com.fasterxml.jackson.databind.node.TextNode;
import com.alibaba.agentrt.client.ServiceClient;
import java.time.Duration;
import java.util.UUID;

/** Continue an existing Managed Agents session from another Java process. */
public class PersonalChat {
    public static void main(String[] args) throws Exception {
        var sessions = ServiceClient.builder(System.getenv("AGENTRT_URL"))
                .apiToken(System.getenv("AGENTRT_TOKEN"))
                .tenant(System.getenv("AGENTRT_TENANT"))
                .namespace(System.getenv("AGENTRT_NAMESPACE"))
                .timeout(Duration.ofSeconds(45))
                .build().managedSessions();
        String session = args[0];
        var snapshot = sessions.session(session).required("snapshot");
        String cursor = snapshot.required("cursor").asText();
        var receipt = sessions.submit(session, TextNode.valueOf(args[1]), 10, UUID.randomUUID().toString());
        String turn = receipt.required("runId").asText();
        try (var events = sessions.stream(session, cursor)) {
            for (var event = events.nextEvent(); event != null; event = events.nextEvent()) {
                if (!session.equals(event.required("session").required("sessionId").asText())) {
                    throw new IllegalStateException("Unexpected session");
                }
                if (!turn.equals(event.path("turnId").asText())) continue;
                switch (event.required("type").asText()) {
                    case "run.succeeded", "run.failed", "run.cancelled" -> {
                        System.out.println(sessions.run(session, turn));
                        return;
                    }
                    default -> {}
                }
            }
        }
        throw new IllegalStateException("Stream disconnected. Check the existing task " + turn);
    }
}
