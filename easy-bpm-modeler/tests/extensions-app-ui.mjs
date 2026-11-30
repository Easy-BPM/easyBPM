import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { readFile } from 'node:fs/promises';
import { createServer } from 'vite';
const require = createRequire(import.meta.url);
const { chromium } = require('playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const fixture = await readFile(path.join(root, '../docs/examples/extension-http-action.bpmn'), 'utf8');
const browser = await chromium.launch({ headless: true, channel: process.env.EXTENSIONS_BROWSER_CHANNEL || 'chrome' });
const server = await createServer({ configFile: false, root, server: { host: '127.0.0.1', port: 0 }, optimizeDeps: { include: ['react', 'react-dom/client', 'sonner', 'lucide-react'] } });
server.middlewares.use('/__extensions-app.html', async (_req, res) => {
  const html = await server.transformIndexHtml('/__extensions-app.html', `<html><body><div id="root"></div><script type="module">
    import React from 'react'; import {createRoot} from 'react-dom/client'; import App from '/App.tsx';
    import * as codec from '/utils/bpmnXml.ts'; import * as actions from '/utils/extensionActions.ts'; import * as extensions from '/services/extensionService.ts'; import {processService} from '/services/processService.ts'; import * as fixture from '/utils/extensionActions.fixture.ts';
    window.testApi={codec,actions,extensions,processService,fixture}; createRoot(document.getElementById('root')).render(React.createElement(App));
  </script></body></html>`);
  res.setHeader('Content-Type', 'text/html'); res.end(html);
});
server.middlewares.stack.unshift(server.middlewares.stack.pop());
await server.listen();
const page = await browser.newPage({ viewport: { width: 1500, height: 1100 } });
page.setDefaultTimeout(16000);
const errors = []; page.on('pageerror', e => errors.push(e.message));
let status = 200, descriptors = 0, deployments = 0, delayed = false;
await page.addInitScript(() => {
  localStorage.setItem('easybpm_modeler_auth', JSON.stringify({ token: 'test-token', username: 'author', groups: [], permissions: ['ACCESS_BPM_MODELER'] }));
  window.savedFiles = [];
  window.easyBpmDesktop = { config: {}, saveTextFile: async request => { window.savedFiles.push(request.content); return { filePath: 'test.bpmn' }; }, openTextFile: async () => ({ canceled: true }) };
});
await page.route(/^http:\/\/localhost:808[01]\//, async route => {
  const u = new URL(route.request().url());
  if (u.pathname.startsWith('/extensions/')) {
    descriptors++;
    if (delayed) await new Promise(resolve => setTimeout(resolve, 250));
    if (status !== 200) return route.fulfill({ status, json: { message: 'SENSITIVE-RAW-RESPONSE-MUST-NOT-SHOW' } });
    const descriptor = await page.evaluate(() => window.testApi.fixture.httpDescriptor);
    return route.fulfill({ json: descriptor });
  }
  if (u.pathname === '/extensions') {
    if (status !== 200) return route.fulfill({ status, json: {} });
    return route.fulfill({ json: { extensions: [{ id: 'net.easybpm.http', version: '1.0.0', name: 'HTTP', actionCount: 1 }] } });
  }
  if (u.pathname === '/processes' && route.request().method() === 'POST') { deployments++; return route.fulfill({ json: { id: 1 } }); }
  return route.fulfill({ status: 404, json: {} });
});
async function importXml(xml) {
  await page.locator('input[type=file]').first().setInputFiles({ name: 'extension.bpmn', mimeType: 'application/xml', buffer: Buffer.from(xml) });
  await page.getByText('Typed HTTP Action', { exact: true }).first().waitFor();
}
async function exported() {
  const before = await page.evaluate(() => window.savedFiles.length);
  await page.getByRole('button', { name: 'Export', exact: true }).click();
  await page.waitForFunction(n => window.savedFiles.length > n, before);
  return page.evaluate(() => window.testApi.codec.bpmnXmlToProcessDefinition(window.savedFiles.at(-1)));
}
try {
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/__extensions-app.html`);
  await page.getByRole('button', { name: 'Create Process', exact: true }).click();
  await importXml(fixture);
  const saved = await exported();
  const http = saved.nodes.find(n => n.id === 'action-http');
  assert.equal(http.extensionAction.extensionVersion, '1.0.0');
  assert.deepEqual(http.properties.body, { zero: 0, off: false, empty: '', nothing: null, nested: { items: [0, false, null] }, current: '{{current}}' });
  assert.equal(http.properties.outputs[0].type, 'number');
  assert.deepEqual(saved.flows.map(f => f.id), ['flow-start-action', 'flow-action-end']);

  // Actual App deploy must make a fresh exact lookup on every attempt.
  let before = descriptors;
  await page.getByRole('button', { name: 'Deploy', exact: true }).click();
  await page.waitForFunction(() => [...document.querySelectorAll('[data-sonner-toast]')].some(e => e.textContent.includes('Process deployed successfully')));
  assert.equal(deployments, 1); assert.ok(descriptors > before);
  before = descriptors;
  await page.getByRole('button', { name: 'Deploy', exact: true }).click();
  await page.waitForTimeout(350);
  assert.equal(deployments, 2); assert.ok(descriptors > before);
  for (const unavailable of [401, 403, 404, 503]) {
    status = unavailable;
    await page.getByRole('button', { name: 'Deploy', exact: true }).click();
    await page.waitForTimeout(350);
    assert.equal(deployments, 2);
    assert.equal((await page.locator('body').innerText()).includes('SENSITIVE-RAW-RESPONSE-MUST-NOT-SHOW'), false);
  }
  // Invalid/future drafts remain savable offline and never silently replace executable settings.
  const invalidXml = await page.evaluate(xml => {
    const d = window.testApi.codec.bpmnXmlToProcessDefinition(xml);
    const n = d.nodes.find(n => n.id === 'action-http');
    n.extensionAction = { ...n.extensionAction, bodyMode: 'json', bodyDraft: '{invalid', futureData: { note: 'olá <texto>' } };
    n.properties.customVendorData = { retained: true };
    return window.testApi.codec.processDefinitionToBpmnXml(d);
  }, fixture);
  await importXml(invalidXml);
  const invalidSaved = await exported();
  const invalidNode = invalidSaved.nodes.find(n => n.id === 'action-http');
  assert.equal(invalidNode.extensionAction.bodyDraft, '{invalid'); assert.deepEqual(invalidNode.properties.body, http.properties.body);
  assert.deepEqual(invalidNode.properties.customVendorData, { retained: true });
  await page.getByRole('button', { name: 'Deploy', exact: true }).click(); await page.waitForTimeout(150); assert.equal(deployments, 2);
  const futureXml = await page.evaluate(xml => { const d = window.testApi.codec.bpmnXmlToProcessDefinition(xml); d.nodes[1].extensionAction = { extensionId: 'org.future', extensionVersion: '9.0.0', actionId: 'future', bodyMode: 'future', custom: ['preserve', false] }; return window.testApi.codec.processDefinitionToBpmnXml(d); }, fixture);
  await importXml(futureXml); const futureSaved = await exported(); assert.deepEqual(futureSaved.nodes[1].extensionAction.custom, ['preserve', false]);
  await page.getByRole('button', { name: 'Deploy', exact: true }).click(); await page.waitForTimeout(150); assert.equal(deployments, 2);

  // Actual XML view and apply path, rather than only codec calls.
  await page.getByRole('button', { name: 'XML', exact: true }).click();
  const xmlEditor = page.locator('textarea[spellcheck=false]');
  await xmlEditor.fill(fixture); await page.getByRole('button', { name: 'Apply XML', exact: true }).click();
  await page.getByRole('button', { name: 'BPMN', exact: true }).click();
  const reapplied = await exported(); assert.equal(reapplied.nodes[1].extensionAction.extensionVersion, '1.0.0');

  // Ordinary legacy API tasks deploy with unavailable catalog; no new requirement is imposed.
  const legacyXml = await page.evaluate(xml => { const d = window.testApi.codec.bpmnXmlToProcessDefinition(xml); delete d.nodes[1].extensionAction; return window.testApi.codec.processDefinitionToBpmnXml(d); }, fixture);
  await importXml(legacyXml); await page.getByRole('button', { name: 'Deploy', exact: true }).click(); await page.waitForTimeout(350); assert.equal(deployments, 3);

  // Helper refuses backend/session races and never reuses prior deployment verification.
  status = 200; delayed = true;
  const raced = await page.evaluate(async () => {
    const pending = window.testApi.extensions.fetchExtensionDescriptor('net.easybpm.http', '1.0.0').then(() => false, e => /changed/.test(e.message));
    setTimeout(() => window.testApi.processService.setApiBaseUrl('http://localhost:8081'), 30);
    return pending;
  });
  assert.equal(raced, true); delayed = false;
  const sessionRaced = await page.evaluate(async () => {
    const pending = window.testApi.extensions.fetchExtensionDescriptor('net.easybpm.http', '1.0.0').then(() => false, e => /changed/.test(e.message));
    window.testApi.processService.clearSession(); return pending;
  });
  assert.equal(sessionRaced, true);
  assert.deepEqual(errors, []);
  console.log('PASS actual App import/export/XML apply, offline invalid/future snapshots, fresh exact deploy, 401/403/404/503, legacy deploy and backend/session races (AC2-5).');
} catch (error) { console.error((await page.locator('body').innerText()).slice(-3000)); throw error; }
finally { await page.close(); await browser.close(); await server.close(); }
