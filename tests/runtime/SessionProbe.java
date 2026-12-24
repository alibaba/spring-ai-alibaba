import com.alibaba.agentrt.client.AgentConnection;
import com.alibaba.agentrt.client.ServiceClient;

/** Read a session created by another client without submitting a second Turn. */
public class SessionProbe {
    public static void main(String[] args) throws Exception {
        String endpoint = System.getenv("AGENTRT_URL");
        String token = System.getenv("AGENTRT_TOKEN");
        AgentConnection client = "local".equals(args[0])
                ? AgentConnection.local(endpoint, () -> token)
                : AgentConnection.cloud(ServiceClient.builder(endpoint)
                        .apiToken(token)
                        .tenant(System.getenv("AGENTRT_TENANT"))
                        .namespace(System.getenv("AGENTRT_NAMESPACE"))
                        .build());
        var session = client.open(args[1]);
        if (!args[3].equals(session.findTurn(args[2]))) {
            throw new AssertionError("Java SDK did not recover the original Turn ID");
        }
        var recent = session.snapshot(1);
        if (recent.required("windowSize").asInt() != 1
                || session.historyBefore(null, 1).required("items").isEmpty()) {
            throw new AssertionError("Java SDK did not recover recent history");
        }
        var cursor = recent.required("cursor").asText();
        session.events(cursor, 10);
    }
}
