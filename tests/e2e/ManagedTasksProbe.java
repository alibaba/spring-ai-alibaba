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
import com.fasterxml.jackson.databind.ObjectMapper;

public class ManagedTasksProbe {
    public static void main(String[] args) throws Exception {
        var client = ServiceClient.builder(System.getenv("AGENTRT_URL"))
                .apiToken(System.getenv("AGENTRT_TOKEN"))
                .tenant(System.getenv("AGENTRT_TENANT"))
                .namespace(System.getenv("AGENTRT_NAMESPACE"))
                .build().managedSessions();
        var tree=client.taskTree(args[0],args[1]);
        if(tree.required("pending").asInt()!=1 || tree.required("failed").asInt()!=1)
            throw new AssertionError("Wrong task state");
        var page=client.inbox(new ObjectMapper().createObjectNode());
        var query=new ObjectMapper().createObjectNode().put("limit",20);
        if(!client.recent(query).required("items").isArray())throw new AssertionError("Missing directory");
        if(!client.unifiedInbox(query,null).required("business").required("items").isArray())throw new AssertionError("Missing business inbox");
        int matches=0;
        for(var item:page.required("items"))
            if(args[2].equals(item.path("interactionId").asText()) && !item.required("unread").asBoolean()) matches++;
        if(matches!=1)throw new AssertionError("Expected one acknowledged review");
        if (!client.triggers(args[0]).isEmpty()) throw new AssertionError("Unexpected trigger");
    }
}
