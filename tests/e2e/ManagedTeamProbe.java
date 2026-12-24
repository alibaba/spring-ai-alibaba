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

public class ManagedTeamProbe {
    public static void main(String[] args) throws Exception {
        var client = ServiceClient.builder(System.getenv("AGENTRT_URL"))
                .apiToken(System.getenv("AGENTRT_TOKEN"))
                .tenant(System.getenv("AGENTRT_TENANT"))
                .namespace(System.getenv("AGENTRT_NAMESPACE"))
                .build().managedSessions();
        var tree=client.taskTree(args[0],args[1]);
        if (tree.required("succeeded").asInt() != 2 || tree.required("pending").asInt() != 0)
            throw new AssertionError("Wrong tree state");
        var decisions = client.teamAudit(args[0]);
        var result = decisions.required(0);
        if (decisions.size() != 1 || !result.path("issueId").asText().equals(args[2])
                || !result.path("rootRunId").asText().equals(args[1])
                || !result.path("state").asText().equals("CONFIRMED"))
            throw new AssertionError("Evidence mismatch");
    }
}
