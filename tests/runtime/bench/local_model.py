"""Optional single-request CPU test. Only read local safetensors, never remote code."""
import json
import sys
import time
import uuid
from http.server import HTTPServer, BaseHTTPRequestHandler

import torch
from transformers import AutoModelForCausalLM, AutoTokenizer

torch.set_num_threads(3)
base = sys.argv[1]
tokenizer = AutoTokenizer.from_pretrained(base, local_files_only=True, trust_remote_code=False)
model = AutoModelForCausalLM.from_pretrained(base, local_files_only=True, trust_remote_code=False,
                                            use_safetensors=True).eval()


class Provider(BaseHTTPRequestHandler):
    def do_POST(self):
        if self.path != "/v1/chat/completions":
            self.send_error(404)
            return
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        messages = [{"role": msg["role"], "content": msg["content"]} for msg in body["messages"]]
        tokens = tokenizer.apply_chat_template(messages, add_generation_prompt=True, return_tensors="pt")
        with torch.inference_mode():
            ids = model.generate(tokens, max_new_tokens=48, do_sample=False,
                                 attention_mask=torch.ones_like(tokens), pad_token_id=tokenizer.eos_token_id)
        generated = ids[0, tokens.shape[1]:]
        msg = {"role": "assistant", "content": tokenizer.decode(generated, skip_special_tokens=True)}
        data = json.dumps({"object": "chat.completion", "id": str(uuid.uuid4()), "created": int(time.time()),
                           "model": body["model"], "choices": [{"index": 0, "message": msg, "finish_reason":
                            "stop" if int(generated[-1]) == tokenizer.eos_token_id else "length"}],
                           "usage": {"prompt_tokens": tokens.shape[1], "completion_tokens": len(generated),
                                     "total_tokens": ids.shape[1]}}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


server = HTTPServer(("127.0.0.1", int(sys.argv[2])), Provider)
print("Model ready", flush=True)
server.serve_forever()
