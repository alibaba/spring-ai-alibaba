/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import com.alibaba.agentrt.client.ServiceClient;
import java.util.UUID;

/** Follow the owner from the CLI into the Java SDK and leave an approver for the Web client. */
public class ManagedSharingProbe {
    private static String id() {
        return UUID.randomUUID().toString();
    }

    public static void main(String[] args) throws Exception {
        var client = ServiceClient.builder(System.getenv("AGENTRT_URL"))
                .apiToken(System.getenv("AGENTRT_TOKEN"))
                .tenant(System.getenv("AGENTRT_TENANT"))
                .namespace(System.getenv("AGENTRT_NAMESPACE"))
                .build().managedSessions();
        String session = args[0], username = args[1], user = args[2];
        long expiry = System.currentTimeMillis() + 3_600_000;
        var invited = client.invite(session, username, "viewer", expiry, id());
        if (!user.equals(invited.required("user").asText()))
            throw new AssertionError("Unexpected account");
        client.revoke(session, user, id());
        if (client.members(session).required("members").size() != 2)
            throw new AssertionError("Member was not revoked");
        client.invite(session, username, "approver", expiry, id());
        var binding = client.connectChannel(session, "inbox", "owner", expiry, id());
        var visible = client.members(session);
        if (visible.required("channels").size() != 1 || visible.toString().contains(binding.required("token").asText()))
            throw new AssertionError("Channel listing must show a binding without its credential");
        client.disconnectChannel(session, binding.required("id").asText(), id());
        if (!client.members(session).required("channels").isEmpty())
            throw new AssertionError("Channel binding was not revoked");
    }
}
