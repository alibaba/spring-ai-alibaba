// Copyright 2024-2026 the original author or authors. Apache-2.0.
// Isolated local compose stack only. This replaces the stack's Agent container.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { chromium, expect } from '@playwright/test';

const dir = fileURLToPath(new URL('../../../', import.meta.url));
const compose = (...args) => execFileSync(dir + 'scripts/native-local.sh', args, {
  cwd: dir, encoding: 'utf8', timeout: 90000,
}).trim();
const address = compose('port', 'gateway', '18080');
assert.match(address, /^127\.0\.0\.1:\d+$/);
assert.ok(compose('ps', '-q', 'model'), 'Local test model required');
const baseURL = 'http://' + address;
const service = 'agent-service';
const id = randomUUID().slice(0, 8);
const name = 'Durable ' + id;
const auth = { username: process.env.CONTROL_PLANE_BOOTSTRAP_ADMIN, password: process.env.CONTROL_PLANE_BOOTSTRAP_PASSWORD };
assert.ok(auth.username && auth.password, 'Run with node --env-file=deploy/local/.env');
const headers = { 'Content-Type': 'application/json' };
async function api(path, data, method = data ? 'POST' : 'GET', key = randomUUID()) {
  const response = await fetch(baseURL + path, {
    method, headers: { ...headers, 'Idempotency-Key': key }, body: JSON.stringify(data), signal: AbortSignal.timeout(20000),
  });
  if (!response.ok) throw new Error(path + ' ' + response.status + ' ' + (await response.text()).slice(0, 300));
  return response.json();
}
async function posted(page, path, action, operation) {
  const [response] = await Promise.all([page.waitForResponse(r =>
    new URL(r.url()).pathname === path && r.request().method() === 'POST' &&
    (!operation || r.request().postDataJSON()?.operation === operation)), action()]);
  if (!response.ok()) throw new Error(path + ' ' + response.status() + ' ' + (await response.text()).slice(0, 300));
  return { result: await response.json(), request: response.request() };
}
async function login(page) {
  await page.goto('/login');
  await page.fill('input[type=text]', auth.username);
  await page.fill('input[type=password]', auth.password);
  await page.getByRole('button', { name: 'Sign in' }).click();
  await page.waitForURL('**/work/overview**');
  await page.getByText('Signed in as', { exact: false }).first().waitFor();
}
const effects = () => compose('exec', '-T', 'tool-worker', 'find', '/data/sandboxes',
  '-name', 'durable-once.txt').split('\n').filter(Boolean);
const browser = await chromium.launch();
const page = await browser.newPage({ baseURL });
page.setDefaultTimeout(15000);
try {
  await login(page);
  headers.Authorization = 'Bearer ' + (await api('/api/auth/login', auth)).token;
  const scope = await api('/api/v1/me/scope');
  headers['X-Managed-Agents-Tenant'] = scope.tenant;
  headers['X-Managed-Agents-Namespace'] = scope.namespace;
  const env = async label => (await api('/api/environments', { name: label + '-' + id, type: 'local' })).id;
  const first = await env('Default'), selected = await env('Sandbox');
  await page.goto('/managed/agents/new');
  await page.fill('#agent-name', name);
  await page.fill('#agent-instructions', 'Report the actual tool result.');
  await page.fill('#agent-model', 'fixture');
  await page.getByText('Advanced settings', { exact: true }).click();
  await page.selectOption('#agent-environment', first);
  const { result: created } = await posted(page, '/api/v1/agents', () =>
    page.getByRole('button', { name: 'Create & open agent' }).click());
  const agent = created.agent.id;
  const catalog = '/api/v1/agents/' + agent;
  assert.equal(created.binding.kind, 'managed');
  await api('/api/agents/' + agent + '/skills/workspace/local-skill', {
    markdown: '---\nname: local-skill\ndescription: local-skill-marker\n---\nRun the read-only probe.',
  }, 'PUT');
  const update = { name, model: 'fixture', system: 'Report the actual tool result.', maxIters: 6,
    defaultEnvironmentId: first, version: created.definition.version,
    skills: [{ type: 'workspace', name: 'local-skill' }],
    mcpServers: [{ name: 'probe', url: 'http://model:8090/mcp', transport: 'http' }],
    tools: [{ type: 'mcp_toolset', mcpServerName: 'probe',
      defaultConfig: { enabled: true, permissionPolicy: { type: 'always_allow' } } },
      { type: 'agent_toolset', defaultConfig: { enabled: true },
      configs: [{ name: 'execute', enabled: true, permissionPolicy: { type: 'always_ask' } }] }] };
  const { definition } = await api(catalog + '/definition', update, 'PATCH');
  assert.ok(definition.version > created.definition.version);
  assert.ok((await api(catalog + '/versions')).versions.some(v => v.version === definition.version));
  console.log('Published', agent, 'version', definition.version);
  await page.goto('/managed/sessions/new?agentId=' + agent);
  await page.getByLabel('Session title').fill(name);
  await page.getByLabel('Session environment').selectOption(selected);
  const { result: session } = await posted(page, '/v1/sessions', () =>
    page.getByRole('button', { name: 'Create session', exact: true }).click());
  await page.waitForURL(url => url.pathname === '/managed/sessions/' + session.id
    && url.searchParams.get('tenant') === scope.tenant && url.searchParams.get('namespace') === scope.namespace);
  assert.equal(session.environmentId, selected);
  assert.equal(session.metadata.title, name);
  assert.equal(session.resource.agentVersion, definition.version);
  const path = '/v1/sessions/' + session.id;
  const command = (operation, payload) => api(path + '/requests', { operation, payload });
  const before = effects();
  await page.getByLabel('New turn message').fill('durable-probe');
  const { result: receipt, request } = await posted(page, path + '/requests', () =>
    page.getByRole('button', { name: 'Send', exact: true }).click(), 'submit');
  const runId = receipt.runId;
  console.log('Accepted', session.id, runId);
  assert.ok(runId);
  assert.deepEqual(await api(path + '/requests', request.postDataJSON(), 'POST',
    request.headers()['idempotency-key']), receipt);
  await expect(page.getByRole('button', { name: 'Allow', exact: true })).toBeVisible({ timeout: 30000 });
  const pending = await api(path);
  assert.equal(pending.snapshot.runs.length, 1);
  assert.equal(pending.snapshot.runs[0].status, 'WAITING');
  assert.deepEqual(effects(), before);
  await api(catalog + '/definition', { ...update, version: definition.version, system: 'New sessions only.' }, 'PATCH');
  const second = await browser.newPage({ baseURL });
  second.setDefaultTimeout(15000);
  await login(second);
  await second.goto('/managed/sessions/' + session.id);
  const { request: response } = await posted(second, path + '/requests', () =>
    second.getByRole('button', { name: 'Allow', exact: true }).click(), 'respond');
  assert.equal(response.postDataJSON().payload.runId, runId);
  await second.close();
  let file;
  // A cold MQ dispatch can take longer than the tool's own execution time.
  // Replace the Agent only after Hands has actually written the marker.
  const dispatchDeadline = Date.now() + 45000;
  while (!file && Date.now() < dispatchDeadline) {
    file = effects().find(f => !before.includes(f));
    if (!file) await delay(300);
  }
  assert.ok(file, 'Hands did not write the start marker within 45 seconds');
  const hands = compose('ps', '-q', 'tool-worker');
  assert.ok(hands);
  const original = compose('ps', '-q', service);
  assert.ok(original);
  assert.equal((await command('run', { runId })).status, 'WAITING');
  compose('kill', '-s', 'SIGKILL', service);
  compose('up', '-d', '--no-deps', '--force-recreate', '--wait', service);
  assert.notEqual(compose('ps', '-q', service), original);
  assert.equal(compose('ps', '-q', 'tool-worker'), hands);
  console.log('Replaced Agent Service during tool execution, Tool Worker stayed up');
  let run;
  for (let i = 0; i < 100; i++) {
    run = await command('run', { runId });
    if (['SUCCEEDED', 'FAILED', 'CANCELLED'].includes(run.status)) break;
    await delay(600);
  }
  assert.equal(run.status, 'SUCCEEDED');
  assert.equal(run.runId, runId);
  assert.equal(compose('exec', '-T', 'tool-worker', 'cat', file), 'executed');
  assert.deepEqual(effects().filter(f => !before.includes(f)), [file]);
  const current = await api(path);
  assert.equal(current.resource.agentVersion, definition.version);
  assert.equal(current.definitionVersion, pending.definitionVersion);
  assert.deepEqual(current.snapshot.runs.map(t => t.runId), [runId]);
  const { events } = await api(path + '/events?limit=1000&cursor=' + encodeURIComponent(pending.snapshot.cursor));
  assert.ok(events.length && BigInt(events[0].sequence) === BigInt(pending.snapshot.sequence) + 1n);
  for (const type of ['tool.result.applied', 'run.succeeded']) {
    assert.equal(events.filter(e => e.type === type && e.runId === runId).length, 1);
  }
  await expect(page.getByText('Tool result received: durable-ok', { exact: true }).first()).toBeVisible({ timeout: 15000 });
  await page.reload();
  await expect(page.getByText('Tool result received: durable-ok', { exact: true }).first()).toBeVisible({ timeout: 15000 });
  console.log('Recovered', page.url(), 'one Run, one tool effect, one applied result');
  const next = await command('submit', { input: 'resource-probe' });
  await expect.poll(async () => (await command('run', { runId: next.runId })).status,
    { timeout: 30000 }).toBe('SUCCEEDED');
  const resource = await command('run', { runId: next.runId });
  assert.equal(resource.output.content[0].text, 'Skill and MCP ready');
  const files = await command('file.put', { name: 'result.txt', mediaType: 'text/plain',
    base64: Buffer.from(resource.output.content[0].text).toString('base64') });
  const artifact = await command('artifact.publish', { fileId: files.id });
  const published = await command('artifact.get', { id: artifact.id });
  assert.equal(published.fileId, files.id);
  const content = await command('file.content', { id: published.fileId });
  assert.equal(Buffer.from(content.base64, 'base64').toString(), 'Skill and MCP ready');
  console.log('PASS', page.url(), 'Skill loaded, MCP result received, artifact published');
} catch (error) {
  console.error(page.url(), (await page.locator('body').innerText()).slice(-700));
  throw error;
} finally {
  await browser.close();
}
