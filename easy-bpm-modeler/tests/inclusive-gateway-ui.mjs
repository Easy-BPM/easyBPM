// Browser-level Inclusive Gateway author/edit/import/export/deploy flow.
// Run: NODE_PATH=<path containing playwright> node tests/inclusive-gateway-ui.mjs
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {fileURLToPath} from 'node:url';
import path from 'node:path';
import {createServer} from 'vite';

const {chromium} = createRequire(import.meta.url)('playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const server = await createServer({configFile: false, root, server: {host: '127.0.0.1', port: 0}, optimizeDeps: {include: ['react', 'react-dom/client']}});
server.middlewares.stack.unshift({
  route: '/__inclusive_gateway_app.html',
  handle: async (req, res, next) => {
    if (req.url?.split('?')[0] !== '/__inclusive_gateway_app.html') return next();
    res.setHeader('Content-Type', 'text/html');
    const appHtml = `<div id="root"></div><script type="module">import React from "react";import{createRoot}from"react-dom/client";import App from "/App.tsx";createRoot(document.getElementById("root")).render(React.createElement(App));</script>`;
    res.end(await server.transformIndexHtml('/__inclusive_gateway_app.html', appHtml));
  }
});

let browser;
try {
  await server.listen();
  browser = await chromium.launch({headless: true, channel: process.env.FORM_BROWSER_CHANNEL || 'chrome'});
  const page = await browser.newPage({viewport: {width: 1440, height: 1000}, acceptDownloads: true});
  const errors = [];
  const deployed = [];
  await page.addInitScript(() => localStorage.setItem('easybpm_modeler_auth', JSON.stringify({token: 'ui-test-token', username: 'ui-test', groups: [], permissions: ['ACCESS_BPM_MODELER']})));
  page.on('pageerror', error => errors.push(error.message));
  await page.route('**/auth/**', route => route.fulfill({status: 200, contentType: 'application/json', body: JSON.stringify({username: 'ui-test', groups: [], permissions: ['ACCESS_BPM_MODELER']})}));
  await page.route('**/processes', async route => {
    if (route.request().method() !== 'POST') return route.fulfill({status: 200, contentType: 'application/json', body: '[]'});
    deployed.push(route.request().postData() || '');
    return route.fulfill({status: 201, contentType: 'application/json', body: '{}'});
  });
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/__inclusive_gateway_app.html`);
  await page.getByRole('button', {name: 'Create Process', exact: false}).click();
  const canvas = page.locator('.absolute.inset-0.overflow-auto').last();
  await canvas.waitFor();
  const svg = page.locator('svg').last();
  const svgBox = await svg.boundingBox();
  assert.ok(svgBox, 'process canvas is visible');

  const dragNode = async (label, type, x, y) => {
    const item = page.locator(`[draggable="true"][aria-label="${label}"]`);
    assert.ok(await item.boundingBox(), `${label} palette item is visible`);
    await page.evaluate(({type, x, y}) => {
      const paletteLabel = type === 'start' ? 'Start Event' : type === 'inclusive-gateway' ? 'Inclusive Gateway' : 'End Event';
      const item = document.querySelector(`[draggable="true"][aria-label="${paletteLabel}"]`);
      const target = document.querySelector('.absolute.inset-0.overflow-auto:last-of-type');
      const dataTransfer = new DataTransfer(); dataTransfer.setData('application/reactflow', type);
      item?.dispatchEvent(new DragEvent('dragstart', {bubbles: true, dataTransfer}));
      target?.dispatchEvent(new DragEvent('drop', {bubbles: true, dataTransfer, clientX: x, clientY: y}));
    }, {type, x: svgBox.x + x, y: svgBox.y + y});
    await page.waitForTimeout(100);
  };
  const nodePoint = async (label, kind = 'center') => page.evaluate(({label, kind}) => {
    const foreignObject = [...document.querySelectorAll('svg foreignObject')].find(element => element.textContent?.trim() === label);
    const group = foreignObject?.parentElement;
    if (!group) throw new Error(`Could not find Modeler node ${label}`);
    if (kind === 'center') {
      const rect = group.getBoundingClientRect();
      return {x: rect.x + rect.width / 2, y: rect.y + rect.height / 2};
    }
    const circle = [...group.querySelectorAll('circle.cursor-crosshair')].sort((a, b) => {
      const ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
      return kind === 'right' ? rb.x - ra.x : ra.x - rb.x;
    })[0];
    if (!circle) throw new Error(`Could not find a connection handle on ${label}`);
    const rect = circle.getBoundingClientRect();
    return {x: rect.x + rect.width / 2, y: rect.y + rect.height / 2};
  }, {label, kind});
  const connect = async (source, target) => {
    const from = await page.getByText(source, {exact: true}).first().evaluate(element => {
      const group = element.closest('g');
      const circles = [...(group?.querySelectorAll('circle.cursor-crosshair') || [])].sort((a, b) => b.getBoundingClientRect().x - a.getBoundingClientRect().x);
      const circle = circles[0];
      if (!circle) throw new Error('Could not find a connection handle on the source node');
      const rect = circle.getBoundingClientRect();
      circle.dispatchEvent(new MouseEvent('mousedown', {bubbles: true, clientX: rect.x + rect.width / 2, clientY: rect.y + rect.height / 2}));
      return {x: rect.x + rect.width / 2, y: rect.y + rect.height / 2};
    });
    await page.waitForTimeout(30);
    await page.getByText(target, {exact: true}).first().evaluate((element, from) => {
      const group = element.closest('g');
      const rect = group.getBoundingClientRect();
      group.dispatchEvent(new MouseEvent('mouseup', {bubbles: true, clientX: rect.x + rect.width / 2, clientY: rect.y + rect.height / 2}));
    }, from);
    await page.waitForTimeout(100);
  };
  const selectNode = async label => page.getByText(label, {exact: true}).first().evaluate(element => {
    const group = element.closest('g');
    group?.dispatchEvent(new MouseEvent('mousedown', {bubbles: true, clientX: 520, clientY: 300}));
    group?.dispatchEvent(new MouseEvent('mouseup', {bubbles: true, clientX: 520, clientY: 300}));
  });
  await dragNode('Inclusive Gateway', 'inclusive-gateway', 500, 300);
  await dragNode('Start Event', 'start', 260, 300);
  await dragNode('End Event', 'end', 760, 210);
  await dragNode('End Event', 'end', 760, 390);
  await connect('New start', 'New inclusive gateway');
  await connect('New inclusive gateway', 'New end');
  // Give the two UI-created end nodes distinct labels so the default route is clear.
  const endLabels = page.getByPlaceholder('Task Label');
  await selectNode('New end');
  await endLabels.fill('Manual review');
  await selectNode('New end');
  await endLabels.fill('Automatic approval');
  await connect('New inclusive gateway', 'Automatic approval');
  await selectNode('New inclusive gateway');
  await page.getByText('Inclusive Gateway Routing', {exact: true}).waitFor();
  const defaultSelector = page.getByLabel('DEFAULT OUTGOING FLOW');
  const options = await defaultSelector.locator('option').evaluateAll(items => items.map(item => ({value: item.value, label: item.textContent || ''})));
  const defaultOption = options.find(option => option.label.startsWith('Manual review ·'));
  const conditionalOption = options.find(option => option.label.startsWith('Automatic approval ·'));
  assert.ok(defaultOption, 'the UI-created manual review flow is available as a default route');
  assert.ok(conditionalOption, 'the UI-created approval flow is available as a conditional route');
  await defaultSelector.selectOption(defaultOption.value);
  await page.locator('svg title').filter({hasText: conditionalOption.value}).evaluate(element => {
    element.parentElement?.dispatchEvent(new MouseEvent('click', {bubbles: true}));
  });
  const conditionInput = page.getByPlaceholder('${orderTotal} > 100');
  await conditionInput.waitFor();
  await conditionInput.fill('${approved} == true');
  await selectNode('Automatic approval');
  await page.getByPlaceholder('Task Label').fill('Approved');
  await page.getByRole('button', {name: 'XML', exact: true}).click();

  const initialXml = await page.locator('textarea').inputValue();
  assert.match(initialXml, new RegExp(`<bpmn:inclusiveGateway[^>]*default="${defaultOption.value}"`));
  assert.match(initialXml, /<bpmn:conditionExpression[^>]*>\$\{approved\} == true<\/bpmn:conditionExpression>/);

  await page.getByRole('button', {name: 'BPMN', exact: true}).click();
  await selectNode('Approved');
  await page.getByPlaceholder('Task Label').fill('Approved by policy');
  await page.getByRole('button', {name: 'XML', exact: true}).click();
  assert.match(await page.locator('textarea').inputValue(), /Approved by policy/);
  const chosenDefault = defaultOption.value;

  const exportPromise = page.waitForEvent('download');
  await page.getByRole('button', {name: 'Export', exact: true}).click();
  const download = await exportPromise;
  const fs = await import('node:fs/promises');
  const exported = await fs.readFile(await download.path(), 'utf8');
  assert.match(exported, new RegExp(`<bpmn:inclusiveGateway[^>]*default="${chosenDefault}"`));
  await page.getByTitle('Import process from BPMN XML').click();
  await page.locator('input[type="file"]').setInputFiles({name: 'inclusive-roundtrip.bpmn', mimeType: 'application/xml', buffer: Buffer.from(exported)});
  await page.getByRole('button', {name: 'XML', exact: true}).click();
  assert.match(await page.locator('textarea').inputValue(), new RegExp(`<bpmn:inclusiveGateway[^>]*default="${chosenDefault}"`));

  await page.getByRole('button', {name: 'Deploy', exact: true}).click();
  await page.waitForFunction(() => document.body.innerText.includes('Process deployed successfully.'));
  assert.equal(deployed.length, 1);
  assert.match(deployed[0], new RegExp(`<bpmn:inclusiveGateway[^>]*default="${chosenDefault}"`));
  assert.match(deployed[0], /Approved by policy/);
  assert.deepEqual(errors, []);
  console.log('PASS Inclusive Gateway UI author/edit/import/export/deploy flow');
} finally {
  await browser?.close();
  await server.close();
}
