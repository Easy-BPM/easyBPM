// Browser-level palette, canvas, and BPMN export smoke test for the Event-based Gateway.
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import {fileURLToPath} from 'node:url';
import path from 'node:path';
import {createServer} from 'vite';

const {chromium} = createRequire(import.meta.url)('playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const server = await createServer({configFile: false, root, server: {host: '127.0.0.1', port: 0}, optimizeDeps: {include: ['react', 'react-dom/client']}});
server.middlewares.stack.unshift({
  route: '/__event_gateway_app.html',
  handle: async (req, res, next) => {
    if (req.url?.split('?')[0] !== '/__event_gateway_app.html') return next();
    res.setHeader('Content-Type', 'text/html');
    res.end(await server.transformIndexHtml('/__event_gateway_app.html', `<div id="root"></div><script type="module">import React from "react";import{createRoot}from"react-dom/client";import App from "/App.tsx";createRoot(document.getElementById("root")).render(React.createElement(App));</script>`));
  }
});

let browser;
try {
  await server.listen();
  browser = await chromium.launch({headless: true, channel: process.env.FORM_BROWSER_CHANNEL || 'chrome'});
  const page = await browser.newPage({viewport: {width: 1440, height: 1000}});
  await page.addInitScript(() => localStorage.setItem('easybpm_modeler_auth', JSON.stringify({token: 'ui-test-token', username: 'ui-test', groups: [], permissions: ['ACCESS_BPM_MODELER']})));
  await page.route('**/auth/**', route => route.fulfill({status: 200, contentType: 'application/json', body: JSON.stringify({username: 'ui-test', groups: [], permissions: ['ACCESS_BPM_MODELER']})}));
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/__event_gateway_app.html`);
  await page.getByRole('button', {name: 'Create Process', exact: false}).click();
  const item = page.locator('[draggable="true"][aria-label="Event-based Gateway"]');
  await item.waitFor();
  const canvas = page.locator('.absolute.inset-0.overflow-auto').last();
  const rect = await canvas.boundingBox();
  assert.ok(rect, 'Modeler canvas is visible');
  await page.evaluate(({x, y}) => {
    const item = document.querySelector('[draggable="true"][aria-label="Event-based Gateway"]');
    const target = document.querySelector('.absolute.inset-0.overflow-auto:last-of-type');
    const dataTransfer = new DataTransfer(); dataTransfer.setData('application/reactflow', 'event-based-gateway');
    item?.dispatchEvent(new DragEvent('dragstart', {bubbles: true, dataTransfer}));
    target?.dispatchEvent(new DragEvent('drop', {bubbles: true, dataTransfer, clientX: x, clientY: y}));
  }, {x: rect.x + 420, y: rect.y + 300});
  await page.getByRole('button', {name: 'XML', exact: true}).click();
  const xml = await page.locator('textarea').inputValue();
  assert.match(xml, /<bpmn:eventBasedGateway[^>]*eventGatewayType="Exclusive" instantiate="false"/);
  assert.match(xml, /"type":"EventBasedGateway"/);
  console.log('PASS Event-based Gateway palette, canvas, and XML export');
} finally {
  await browser?.close();
  await server.close();
}
