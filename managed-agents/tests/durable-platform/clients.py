# Copyright 2024-2026 the original author or authors. Apache-2.0.
import os
import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'control-plane/sdk/python'))
from managed_agents import ServiceClient
base, session, run = sys.argv[1:]
client = ServiceClient(base, api_token=os.environ['MANAGED_AGENTS_TEST_TOKEN'], tenant='tenant', namespace='default').managed_sessions()
assert client.run(session, run)['status'] == 'SUCCEEDED'
page = client.events(session, limit=1)
assert len(page['events']) == 1
stream = client.stream(session, cursor=page['cursor'])
try:
    event = next(stream)
    assert event['session']['sessionId'] == session
    assert int(event['sequence']) > int(page['events'][0]['sequence'])
finally:
    stream.close()
print('Python Durable client: Run and resumed SSE passed')
