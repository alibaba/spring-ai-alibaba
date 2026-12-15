// Deterministic model for the real Codex app-server binary.
export function respond(res, data, answered, name, args, text) {
  res.writeHead(200, { "content-type": "text/event-stream" });
  let sequence_number = 0;
  function event(type, payload) {
    res.write(
      "event: " +
        type +
        "\ndata: " +
        JSON.stringify({
          type,
          sequence_number: sequence_number++,
          ...payload,
        }) +
        "\n\n",
    );
  }
  const response = {
    id: "resp_" + Number(answered) + 1,
    object: "response",
    model: data.model,
    status: "in_progress",
    output: [],
  };
  const item = !answered
    ? {
        id: "fc_1",
        type: "function_call",
        call_id: "call_demo",
        name,
        arguments: args,
        status: "completed",
      }
    : {
        id: "msg_1",
        type: "message",
        role: "assistant",
        content: [
          {
            type: "output_text",
            text: text,
            annotations: [],
          },
        ],
        status: "completed",
      };
  const items =
    answered || !Array.isArray(name)
      ? [item]
      : name.map((n, i) => ({
          ...item,
          id: "fc_" + i,
          name: n,
          call_id: "call_" + i,
        }));
  event("response.created", { response });
  for (const [output_index, item] of items.entries()) {
    event("response.output_item.added", {
      item: {
        ...item,
        status: "in_progress",
        ...(item.type === "message" ? { content: [] } : { arguments: "" }),
      },
      output_index,
    });
    if (item.type === "message")
      event("response.output_text.delta", {
        delta: text,
        item_id: item.id,
        content_index: 0,
        output_index,
      });
    event("response.output_item.done", { item, output_index });
  }
  event("response.completed", {
    response: {
      ...response,
      status: "completed",
      output: items,
      usage: { input_tokens: 13, output_tokens: 9, total_tokens: 22 },
    },
  });
  res.end();
}
