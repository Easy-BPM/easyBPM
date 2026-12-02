// Narrow compatibility coverage: existing Modeler preserves imported JVM runtime config without claiming authoring support.
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { createServer } from 'vite';
const require = createRequire(import.meta.url);
const { chromium } = require('playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const runtimeConfig = {
  extensionInvocation: {
    extensionId: 'org.example.customer', extensionVersion: '1.0.0', actionId: 'transform',
    configuration: { prefix: 'Customer: ', credential: '@secret:DEMO' },
    inputs: [
      { targetName: 'customer', source: 'static', value: { name: 'Ana', nested: [null, false, 0, '', { message: 'ação' }] } },
      { targetName: 'amount', source: 'static', value: 0 },
      { targetName: 'enabled', source: 'variable', value: 'currentEnabled' }
    ],
    outputs: [{ sourceName: 'customer', targetVariable: 'customerResult' }, { sourceName: 'amount', targetVariable: 'amountResult' }, { sourceName: 'enabled', targetVariable: 'enabledResult' }, { sourceName: 'invocation-id', targetVariable: 'invocationId' }],
    timeoutSeconds: 30,
    futureMetadata: { preserve: true, nested: [false, 0, '', null] }
  },
  futureConfig: { preserve: 'unknown additive config' }
};
const legacyConfig = {
  inputs: [{ targetName: 'legacy-value', type: 'string', source: 'static', value: 'original' }],
  outputs: [{ target: 'variable', sourceName: 'legacy-value', type: 'string', value: 'legacyResult' }]
};
const definition = {
  processId: 'extension-runtime-preservation', processName: 'JVM runtime preservation',
  variables: [
    { name: 'currentEnabled', type: 'boolean', initialValue: 'false' },
    { name: 'customerResult', type: 'json', initialValue: '{}' },
    { name: 'amountResult', type: 'number', initialValue: '0' },
    { name: 'enabledResult', type: 'boolean', initialValue: 'false' },
    { name: 'invocationId', type: 'string', initialValue: '' },
    { name: 'legacyResult', type: 'string', initialValue: '' }
  ],
  nodes: [
    { id: 'start', type: 'StartEvent', position: { x: 80, y: 140 }, next: ['jvm-action'] },
    { id: 'jvm-action', name: 'Trusted customer action', type: 'ServiceTask', config: runtimeConfig, position: { x: 180, y: 120 }, next: ['legacy-task'], customNode: { preserve: true } },
    { id: 'legacy-task', name: 'Legacy assignment', type: 'ServiceTask', config: legacyConfig, position: { x: 380, y: 120 }, next: ['end'] },
    { id: 'end', type: 'EndEvent', position: { x: 580, y: 140 } }
  ],
  flows: [{ id: 'start-jvm', from: 'start', to: 'jvm-action' }, { id: 'jvm-legacy', from: 'jvm-action', to: 'legacy-task' }, { id: 'legacy-end', from: 'legacy-task', to: 'end' }]
};
const server = await createServer({ configFile: false, root, server: { host: '127.0.0.1', port: 0 }, optimizeDeps: { include: ['react', 'react-dom/client', 'sonner', 'lucide-react'] } });
server.middlewares.use('/__runtime-preservation.html', async (_req, res) => {
  const html = await server.transformIndexHtml('/__runtime-preservation.html', `<html><body><div id="root"></div><script type="module">
    import React from 'react'; import {createRoot} from 'react-dom/client'; import App from '/App.tsx'; import * as codec from '/utils/bpmnXml.ts';
    window.codec=codec;createRoot(document.getElementById('root')).render(React.createElement(App));
  </script></body></html>`);
  res.setHeader('Content-Type', 'text/html'); res.end(html);
});
server.middlewares.stack.unshift(server.middlewares.stack.pop());
await server.listen();
const browser = await chromium.launch({ headless: true, channel: process.env.EXTENSIONS_BROWSER_CHANNEL || 'chrome' });
const page = await browser.newPage({ viewport: { width: 1500, height: 1100 } });
page.setDefaultTimeout(16000);
const errors = []; page.on('pageerror', error => errors.push(error.message));
await page.addInitScript(() => {
  window.savedFiles = [];
  window.easyBpmDesktop = { config: {}, saveTextFile: async request => { window.savedFiles.push(request.content); return { filePath: 'runtime-preserved.bpmn' }; }, openTextFile: async () => ({ canceled: true }) };
});
await page.route('http://localhost:8080/**', route => route.abort());
async function importXml(xml, label = 'Trusted customer action') {
  await page.locator('input[type=file]').first().setInputFiles({ name: 'extension-jvm-action.bpmn', mimeType: 'application/xml', buffer: Buffer.from(xml) });
  await page.getByText(label, { exact: true }).first().waitFor();
}
async function exported() {
  const before = await page.evaluate(() => window.savedFiles.length);
  await page.getByRole('button', { name: 'Export', exact: true }).click();
  await page.waitForFunction(n => window.savedFiles.length > n, before);
  return page.evaluate(() => ({ xml: window.savedFiles.at(-1), definition: window.codec.bpmnXmlToProcessDefinition(window.savedFiles.at(-1)) }));
}
async function selectNode(label) {
  // Canvas labels are pointer-transparent; click the actual node shape that users select.
  await page.locator('g.cursor-move').filter({ hasText: label }).locator('rect').first().click();
}
try {
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/__runtime-preservation.html`);
  await page.getByRole('button', { name: 'Create Process', exact: true }).click();
  const xml = await page.evaluate(value => window.codec.processDefinitionToBpmnXml(value), definition);
  await importXml(xml);
  await selectNode('Trusted customer action');
  await page.getByRole('region', { name: 'Read-only extension runtime configuration' }).waitFor();
  assert.equal(await page.getByText('Variable Attribution', { exact: true }).count(), 0);
  assert.equal(await page.getByText('Input Mappings', { exact: true }).count(), 0);
  assert.equal(await page.getByRole('button', { name: 'Add Action member', exact: true }).count(), 0);
  await page.getByPlaceholder('Task Label', { exact: true }).fill('Renamed trusted action');
  const saved = await exported();
  const runtime = saved.definition.nodes.find(node => node.id === 'jvm-action');
  assert.deepEqual(runtime.config, runtimeConfig);
  assert.deepEqual(runtime.customNode, { preserve: true });
  assert.equal(runtime.name, 'Renamed trusted action');
  assert.deepEqual(saved.definition.nodes.find(node => node.id === 'legacy-task').config, legacyConfig);
  assert.deepEqual(saved.definition.flows.map(flow => flow.id), ['start-jvm', 'jvm-legacy', 'legacy-end']);
  assert.match(saved.xml, /<bpmn:serviceTask/);
  await importXml(saved.xml, 'Renamed trusted action');
  const reopened = await exported();
  assert.deepEqual(reopened.definition.nodes.find(node => node.id === 'jvm-action').config, runtimeConfig);
  await selectNode('Legacy assignment');
  await page.getByText('Variable Attribution', { exact: true }).waitFor();
  await page.getByText('Input Mappings', { exact: true }).waitFor();
  assert.equal(await page.getByRole('region', { name: 'Read-only extension runtime configuration' }).count(), 0);
  // Preserve even malformed/future runtime metadata for save; backend deployment remains authoritative.
  const future = structuredClone(definition);
  future.nodes[1].config = { extensionInvocation: null, futureFormat: ['retain', false, 0, null] };
  const futureXml = await page.evaluate(value => window.codec.processDefinitionToBpmnXml(value), future);
  await importXml(futureXml);
  await selectNode('Trusted customer action');
  await page.getByRole('region', { name: 'Read-only extension runtime configuration' }).waitFor();
  assert.deepEqual((await exported()).definition.nodes.find(node => node.id === 'jvm-action').config, future.nodes[1].config);
  assert.deepEqual(errors, []);
  console.log('PASS actual Modeler offline JVM config import/save/export/reopen, read-only guidance, label edit, unknown/null runtime config preservation, graph identity and legacy assignment compatibility (phase3 AC6).');
} catch (error) { console.error('Page errors:', errors, 'Rendered:', (await page.locator('body').innerText()).slice(-4000)); throw error; }
finally { await page.close(); await browser.close(); await server.close(); }
