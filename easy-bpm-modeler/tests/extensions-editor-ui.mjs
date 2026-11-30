// Real React/DOM/browser interactions for the extension HTTP Action editor.
// NODE_PATH=<bundled node_modules with playwright> node tests/extensions-editor-ui.mjs
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { fileURLToPath, pathToFileURL } from 'node:url';
import path from 'node:path';
const require = createRequire(import.meta.url);
const { chromium } = require('playwright');
const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const { createServer } = await import(pathToFileURL(path.join(root, 'node_modules/vite/dist/node/index.js')));
const server = await createServer({ configFile: false, root, server: { host: '127.0.0.1', port: 0 }, optimizeDeps: { include: ['react', 'react-dom/client'] } });
server.middlewares.use('/__extension-editor.html', async (_request, response) => {
  const html = await server.transformIndexHtml('/__extension-editor.html', `<html><body><div id="root"></div><script type="module">
    import React from 'react';import {createRoot} from 'react-dom/client';
    import {ExtensionActionEditor} from '/components/ExtensionActionEditor.tsx';
    import {processService} from '/services/processService.ts';
    import * as codec from '/utils/bpmnXml.ts';
    window.codec=codec;window.service=processService;
    const variables=[{id:'id',name:'customerId',type:'string',defaultValue:'design'},{id:'n',name:'amount',type:'number',defaultValue:'999'},{id:'b',name:'approved',type:'boolean',defaultValue:'false'},{id:'j',name:'payload',type:'json',defaultValue:'{}'}];
    function App(){const [node,setNode]=React.useState({uid:'uid-http',id:'http',position:{x:42,y:30},data:{label:'Integration',description:'Keep description',method:'GET',preservedDefinition:{custom:'preserve'}}});
      window.state=()=>node;window.show=data=>setNode(old=>({...old,data}));
      window.roundtrip=()=>{const data=node.data;const definition={processId:'actions',nodes:[{...data.preservedDefinition,id:node.id,type:'APITask',extensionAction:data.extensionAction,properties:{url:data.apiEndpoint,method:data.method,body:data.body,auth:{type:data.apiAuthType,ref:data.apiAuthRef},outputs:data.outputVariables}}],flows:[]};const xml=codec.processDefinitionToBpmnXml(definition);return {xml,decoded:codec.bpmnXmlToProcessDefinition(xml)};};
      return React.createElement(ExtensionActionEditor,{data:node.data,variables,availableCredentials:[{id:'crm',name:'CRM production',reference:'@secret:CRM_TOKEN'}],onChange:patch=>setNode(old=>({...old,data:{...old.data,...patch}}))});
    }createRoot(document.getElementById('root')).render(React.createElement(App));
  </script></body></html>`);
  response.setHeader('Content-Type', 'text/html'); response.end(html);
});
server.middlewares.stack.unshift(server.middlewares.stack.pop());
await server.listen();
const browser = await chromium.launch({ headless: true, channel: process.env.EXTENSION_BROWSER_CHANNEL || 'chrome' });
const page = await browser.newPage();page.setDefaultTimeout(15000);
const pageErrors=[];page.on('pageerror', error=>pageErrors.push(error.message));
const descriptor={schemaVersion:1,id:'net.easybpm.http',version:'1.0.0',name:'HTTP',description:'HTTP actions',actions:[{id:'request',name:'HTTP request',description:'Send an approved HTTP request',kind:'http',configuration:[{id:'endpoint',label:'Endpoint',type:'string',required:true},{id:'method',label:'Method',type:'string',required:true},{id:'auth-reference',label:'Authentication reference',type:'secret-reference',required:false},{id:'body',label:'Body',type:'json',required:false}],inputs:[],outputs:[]}]};
descriptor.actions[0].configuration[0].label='Endpoint <img src=x onerror="window.extensionXss=true">';
descriptor.actions[0].configuration[0].help='<script>window.extensionXss=true</script>';
let mode='online';let requestCount=0;const calls=[];
await page.route('http://localhost:8080/**',async route=>{
  const pathname=new URL(route.request().url()).pathname;calls.push(pathname);requestCount++;
  if(mode==='offline')return route.abort();
  if(mode==='forbidden')return route.fulfill({status:403,json:{message:'SECRET-BODY-MUST-NOT-DISPLAY'}});
  if(mode==='unauthorized')return route.fulfill({status:401,json:{message:'SECRET-BODY-MUST-NOT-DISPLAY'}});
  if(pathname==='/extensions')return route.fulfill({json:{extensions:mode==='empty'?[]:[{id:descriptor.id,version:'1.0.0',name:'HTTP',actionCount:1},{id:descriptor.id,version:'9.0.0',name:'Future HTTP',actionCount:1}]}});
  if(pathname.endsWith('/9.0.0'))return route.fulfill({json:{...descriptor,version:'9.0.0',name:'Future HTTP',actions:[{...descriptor.actions[0],name:'Future request',description:'Future integration'}]}});
  if(mode==='missing')return route.fulfill({status:404,json:{message:'Missing'}});
  if(mode==='missing-action')return route.fulfill({json:{...descriptor,actions:[]}});
  return route.fulfill({json:descriptor});
});
const state=()=>page.evaluate(()=>window.state());
const acceptDialog=()=>page.once('dialog',dialog=>dialog.accept());
const dismissDialog=()=>page.once('dialog',dialog=>dialog.dismiss());
async function refresh(){await page.getByRole('button',{name:'Retry Actions catalog',exact:true}).click();await page.getByRole('button',{name:'HTTP request · HTTP 1.0.0',exact:true}).waitFor();}
try{
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/__extension-editor.html`);
  const supported=page.getByRole('button',{name:'HTTP request · HTTP 1.0.0',exact:true});await supported.waitFor();
  assert.equal(await page.getByRole('button',{name:'Future request · Future HTTP 9.0.0',exact:true}).isDisabled(),true);
  await page.getByLabel('Search Actions').fill('HTTP REQUEST');assert.equal(await supported.count(),1);assert.equal(await page.getByRole('button',{name:'Future request · Future HTTP 9.0.0',exact:true}).count(),0);
  await page.getByLabel('Search Actions').fill('no-such-action');await page.getByText('No Actions match your search.',{exact:true}).waitFor();await page.getByLabel('Search Actions').fill('');
  const before=await state();await supported.focus();await page.keyboard.press('Enter');assert.deepEqual(await state(),before);
  await page.getByRole('button',{name:'Apply Action',exact:true}).click();await page.getByLabel('Action endpoint').waitFor();await page.waitForFunction(()=>!document.querySelector('[aria-label="Action endpoint"]').matches(':disabled'));
  await page.getByText('<script>window.extensionXss=true</script>',{exact:true}).waitFor();assert.equal(await page.locator('img').count(),0);assert.equal(await page.evaluate(()=>window.extensionXss),undefined);
  await page.getByLabel('Action endpoint').fill('https://example.test/customer/{{customerId}}');await page.getByLabel('Action method').selectOption('POST');
  await page.getByLabel('Action JSON body').fill('{"empty":"","zero":0,"false":false,"nested":{"values":[null,"ação",1]}}');
  let node=await state();assert.equal(node.uid,before.uid);assert.deepEqual(node.position,before.position);assert.equal(node.data.description,'Keep description');assert.deepEqual(JSON.parse(node.data.body),{empty:'',zero:0,false:false,nested:{values:[null,'ação',1]}});
  await page.getByRole('button',{name:'Retain current Action values',exact:true}).click();assert.deepEqual(await state(),node);
  dismissDialog();await page.getByLabel('Action body mode').selectOption('members');assert.equal(await page.getByLabel('Action body mode').inputValue(),'json');assert.deepEqual(await state(),node);
  acceptDialog();await page.getByLabel('Action body mode').selectOption('members');
  await page.getByRole('button',{name:'Add Action member',exact:true}).click();await page.getByLabel('Action member 1 name').fill('empty');
  await page.getByRole('button',{name:'Add Action member',exact:true}).click();await page.getByLabel('Action member 2 name').fill('flag');await page.getByLabel('Action member 2 type').selectOption('boolean');await page.getByLabel('Action member 2 value').fill('false');
  await page.getByRole('button',{name:'Add Action member',exact:true}).click();await page.getByLabel('Action member 3 name').fill('amount');await page.getByLabel('Action member 3 type').selectOption('number');await page.getByLabel('Action member 3 source').selectOption('variable');await page.getByLabel('Action member 3 value').selectOption('amount');
  node=await state();assert.deepEqual(JSON.parse(node.data.body),{empty:'',flag:false,amount:'{{amount}}'});
  const previousBody=node.data.body;await page.getByLabel('Action member 2 value').fill('invalid');assert.equal((await state()).data.body,previousBody);assert.equal((await state()).data.extensionAction.inputBindings[1].value,'invalid');assert.match(await page.getByLabel('Action configuration errors').innerText(),/member 2|matching|JSON/i);
  const savedInvalid=await page.evaluate(()=>window.roundtrip());assert.equal(savedInvalid.decoded.nodes[0].extensionAction.inputBindings[1].value,'invalid');assert.equal(savedInvalid.decoded.nodes[0].properties.body,previousBody);assert.match(savedInvalid.xml,/<bpmn:serviceTask/);assert.equal(savedInvalid.decoded.nodes[0].custom,'preserve');
  await page.getByLabel('Action member 2 value').fill('false');
  await page.getByLabel('Action authentication mode').selectOption('bearer');await page.getByLabel('Action credential reference').fill('plain-secret');assert.equal(JSON.stringify(await state()).includes('plain-secret'),false);assert.equal((await state()).data.extensionAction.authRefInvalid,true);assert.match(await page.getByLabel('Action configuration errors').innerText(),/reference|secret/i);await page.getByLabel('Available Action credential').selectOption('@secret:CRM_TOKEN');assert.equal((await state()).data.apiAuthRef,'@secret:CRM_TOKEN');
  await page.getByLabel('Action authentication mode').selectOption('basic');assert.equal(await page.getByLabel('Available Action credential').count(),0);await page.getByText(/^Use \$ENV_PREFIX only/).waitFor();assert.match(await page.getByLabel('Action configuration errors').innerText(),/Basic|prefix|ENV/i);await page.getByLabel('Action credential reference').fill('$CRM');await page.getByLabel('Action authentication mode').selectOption('bearer');await page.getByLabel('Available Action credential').selectOption('@secret:CRM_TOKEN');
  await page.getByRole('button',{name:'Add Action response mapping',exact:true}).click();await page.getByLabel('Action response 1 path').fill('data.amount');await page.getByLabel('Action response 1 type').selectOption('number');await page.getByLabel('Action response 1 variable').selectOption('amount');
  const configured=await state();dismissDialog();await page.getByRole('button',{name:'Reset Action',exact:true}).click();assert.deepEqual(await state(),configured);
  acceptDialog();await page.getByRole('button',{name:'Reset Action',exact:true}).click();assert.equal((await state()).data.apiEndpoint,'');assert.deepEqual((await state()).data.outputVariables,[]);await page.evaluate(data=>window.show(data),configured.data);
  dismissDialog();await page.getByRole('button',{name:'Detach Action',exact:true}).click();assert.deepEqual(await state(),configured);
  acceptDialog();await page.getByRole('button',{name:'Detach Action',exact:true}).click();node=await state();assert.equal(node.data.extensionAction,undefined);assert.equal(node.data.body,configured.data.body);assert.deepEqual(node.data.outputVariables,configured.data.outputVariables);
  await supported.click();dismissDialog();await page.getByRole('button',{name:'Apply Action',exact:true}).click();assert.deepEqual(await state(),node);
  acceptDialog();await page.getByRole('button',{name:'Apply Action',exact:true}).click();await page.waitForFunction(()=>document.querySelector('[aria-label="Action endpoint"]')&&!document.querySelector('[aria-label="Action endpoint"]').matches(':disabled'));assert.equal((await state()).data.apiEndpoint,'');assert.deepEqual((await state()).data.outputVariables,[]);
  await page.getByLabel('Action endpoint').fill('https://example.test');await page.getByLabel('Action JSON body').fill('{"n":0.1000000000000000001}');assert.match(await page.getByLabel('Action configuration errors').innerText(),/round-trip/i);
  await page.getByLabel('Action JSON body').fill('{"token":"{{customerId}}"}');assert.match(await page.getByLabel('Action configuration errors').innerText(),/resolver token|explicit variable/i);
  await page.getByLabel('Action body source').selectOption('variable');await page.getByLabel('Action body variable').selectOption('payload');assert.equal((await state()).data.body,'"{{payload}}"');
  const valid=await state();await page.evaluate(data=>window.show({...data,body:'{"unexpected":true}'}),valid.data);await page.getByText(/materialized|snapshot|conflict/i).first().waitFor();acceptDialog();await page.getByRole('button',{name:'Recompile Action body',exact:true}).click();assert.equal((await state()).data.body,'"{{payload}}"');
  mode='offline';await page.getByRole('button',{name:'Retry Actions catalog',exact:true}).click();await page.waitForFunction(()=>document.querySelector('[aria-label="Action endpoint"]').matches(':disabled'));assert.equal((await state()).data.extensionAction.extensionVersion,'1.0.0');
  const offlineSnapshot=await page.evaluate(()=>window.roundtrip());assert.equal(offlineSnapshot.decoded.nodes[0].extensionAction.extensionVersion,'1.0.0');assert.equal(offlineSnapshot.decoded.nodes[0].properties.body,'"{{payload}}"');
  mode='forbidden';await page.getByRole('button',{name:'Retry Actions catalog',exact:true}).click();await page.getByText(/Actions catalog unavailable or access denied/).waitFor();assert.equal((await page.locator('body').innerText()).includes('SECRET-BODY-MUST-NOT-DISPLAY'),false);
  mode='unauthorized';await page.getByRole('button',{name:'Retry Actions catalog',exact:true}).click();await page.getByText(/Actions catalog unavailable or access denied/).waitFor();assert.equal((await page.locator('body').innerText()).includes('SECRET-BODY-MUST-NOT-DISPLAY'),false);
  mode='missing';await page.getByRole('button',{name:'Retry Actions catalog',exact:true}).click();await page.getByText(/Exact Action version unavailable or access denied/).waitFor();assert.equal((await state()).data.extensionAction.extensionVersion,'1.0.0');
  mode='missing-action';await page.getByRole('button',{name:'Retry Actions catalog',exact:true}).click();await page.getByText(/exact action is missing or ambiguous/i).waitFor();assert.equal((await state()).data.extensionAction.actionId,'request');
  mode='empty';await page.evaluate(()=>window.show({label:'Ordinary API',apiEndpoint:'https://example.test',method:'GET'}));await page.getByRole('button',{name:'Retry Actions catalog',exact:true}).click();await page.getByText('No Actions are installed on this backend.',{exact:true}).waitFor();assert.equal((await state()).data.extensionAction,undefined);
  assert.deepEqual(pageErrors,[]);assert.ok(requestCount>10);assert.ok(calls.every(url=>url.startsWith('/extensions')));
  console.log('PASS Action editor catalog/search/unsupported/keyboard, apply-retain-reset-detach confirmations, typed draft/body/mappings, XML invalid draft retention, offline/401/403/missing/empty states; no external execution');
}catch(error){console.error('Page errors:',pageErrors,'Body:',(await page.locator('body').innerText()).slice(0,4000));throw error;}
finally{await page.close();await browser.close();await server.close();}
