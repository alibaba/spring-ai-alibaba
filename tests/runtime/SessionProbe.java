import io.ma.managed.client.AgentConnection;
import io.ma.managed.client.ServiceClient;

/** Read a session created by another client without submitting a second Turn. */
public class SessionProbe {
    public static void main(String[] args) throws Exception {
        String endpoint = System.getenv("SAA_URL");
        String token = System.getenv("SAA_TOKEN");
        AgentConnection client = "local".equals(args[0])
                ? AgentConnection.local(endpoint, () -> token)
                : AgentConnection.cloud(ServiceClient.builder(endpoint)
                        .apiToken(token)
                        .tenant(System.getenv("SAA_TENANT"))
                        .namespace(System.getenv("SAA_NAMESPACE"))
                        .build());
        var session = client.open(args[1]);
        if (!args[3].equals(session.findTurn(args[2]))) {
            throw new AssertionError("Java SDK did not recover the original Turn ID");
        }
        var cursor = session.snapshot().required("cursor").asText();
        session.events(cursor, 10);
    }
}
