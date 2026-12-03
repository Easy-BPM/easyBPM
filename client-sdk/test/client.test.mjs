import {test} from 'node:test';
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {EasyBpmClient,EasyBpmError} from '../dist/index.js';
const instance={id:1,status:'WAITING',processDefinition:{id:1,key:'demo',processName:null,description:null,version:1,definitionJson:'xml',definitionXml:'xml'},currentNode:['review'],nodeHistory:[],errorMessage:null,errorNodeId:null,createdAt:'2026-01-01',updatedAt:'2026-01-01',parentInstanceId:null,callActivityNodeId:null,completionNodeId:null,nestingLevel:0};
const task={id:2,processInstanceId:1,status:'PENDING',variables:{},title:null,name:'Review',description:null,nodeId:'review',assignee:null,candidateUsers:[],candidateGroups:[],createdAt:'2026-01-01',completedAt:null,formDbId:null,formId:null};
const page=x=>({content:[x],page:{totalElements:1,totalPages:1,number:0,size:20}});
const acceptance={status:'success',message:'accepted',messageId:'event1',messageName:'reply',correlationKey:'case1',correlated:true,duplicate:false};
const response=x=>new Response(JSON.stringify(x),{headers:{'Content-Type':'application/json'}});
function setup(reply=instance,overrides={}) { const calls=[]; let tokens=0; const client=new EasyBpmClient({baseUrl:'https://example.test/context/',bearer:()=>`token${++tokens}`,fetch:async(url,init)=>{calls.push({url,init}); return typeof reply==='function'?reply(url,init):response(reply);},...overrides}); return {client,calls}; }
const fails=async(fn,kind,status)=>{try {await fn();assert.fail('expected error');}catch(e){assert.ok(e instanceof EasyBpmError);assert.equal(e.kind,kind);if(status!==undefined)assert.equal(e.status,status);return e;}};

test('all existing endpoint paths, envelopes, paging and text completion',async()=>{
 const {client,calls}=setup((url)=>response(url.includes('/tasks')?(url.includes('/search')||url.endsWith('/tasks')?page(task):task):url.includes('/variables')?[]:url.includes('/messages')?acceptance:url.includes('instances?')?page(instance):instance));
 await client.startProcess('case/a',{nil:null,array:[false,2,{nested:'ok'}]}); await client.getProcess(1); await client.listProcesses({page:0,size:2,sort:['createdAt,desc','id,asc']});await client.getProcessVariables(1);
 await client.listTasks();await client.getTask(2); await client.searchTasks([{field:'status',value:'PENDING'}]);await client.claimTask(2);await client.unclaimTask(2);await client.saveTaskDraft(2,{approved:true});await client.publishMessage({messageName:'reply',correlationKey:'case1',messageId:'event1'});
 assert.equal(calls[0].url,'https://example.test/context/processes/case%2Fa/start');assert.deepEqual(JSON.parse(calls[0].init.body),{variables:{nil:null,array:[false,2,{nested:'ok'}]}});
 assert.equal(new URL(calls[2].url).searchParams.getAll('sort').length,2);assert.equal(calls[6].init.method,'POST');assert.equal(calls[7].init.body,undefined);assert.equal(calls[10].init.headers.Authorization,'Bearer token11');
 assert.equal(JSON.parse(calls[6].init.body).filters[0].operator,'EQUALS');
 const c=setup(()=>new Response('Task completed successfully')).client;assert.equal(await c.completeTask(2),'Task completed successfully');
 for(const {init} of calls){assert.equal(init.redirect,'error');assert.equal(init.credentials,'omit');assert.equal(init.cache,'no-store');}
});
for(const [status,kind] of [[400,'validation'],[401,'authentication'],[403,'forbidden'],[404,'not_found'],[409,'conflict'],[413,'limit'],[422,'validation'],[429,'limit'],[500,'server'],[302,'http']])test(`safe HTTP ${status}`,async()=>{
 const secret='CANARY-credential-payload';const {client,calls}=setup(()=>new Response(secret,{status}));const e=await fails(()=>client.startProcess('demo'),kind,status);assert.equal(e.outcome,'unknown');assert.equal(calls.length,1);assert.ok(!JSON.stringify(e).includes(secret));assert.ok(!String(e.stack).includes(secret));assert.equal(e.cause,undefined);
});
test('invalid expected JSON, shape or completion text gives protocol error',async()=>{
 for(const reply of [()=>new Response('bad'),()=>response({}),()=>response(null)]) await fails(()=>setup(reply).client.getProcess(1),'protocol');
 await fails(()=>setup(()=>new Response('wrong')).client.completeTask(2),'protocol');
});
test('BUG-SDK-2: nonfinite nested JSON and malformed enums are protocol failures',async()=>{
 const nonfinite='[{"id":1,"processInstanceId":1,"name":"bad","value":{"nested":[1e400]},"createdAt":"now","updatedAt":"now"}]';
 await fails(()=>setup(()=>new Response(nonfinite)).client.getProcessVariables(1),'protocol');
 await fails(()=>setup({...instance,status:{toString:'bad'}}).client.getProcess(1),'protocol');
 await fails(()=>setup(()=>new Response(JSON.stringify(task).replace('"variables":{}','"variables":{"bad":1e400}'))).client.getTask(2),'protocol');
});
test('provider error and transport exceptions are sanitized; no retries',async()=>{
 const {client,calls}=setup(instance,{bearer:()=>{throw Error('SECRET');}});await fails(()=>client.getProcess(1),'configuration');assert.equal(calls.length,0);
 const e=await fails(()=>setup(()=>{throw Error('SECRET');}).client.completeTask(2),'network');assert.equal(e.outcome,'unknown');assert.ok(!e.stack.includes('SECRET'));
});
test('BUG-SDK-1: externally thrown SDK error instances remain untrusted',async()=>{
 const poisoned=new EasyBpmError('server');poisoned.message='SECRET_CANARY';poisoned.cause=Error('SECRET_CANARY');
 for(const overrides of [{bearer:()=>{throw poisoned;}},{fetch:async()=>{throw poisoned;}}]) {
   const c=setup(instance,overrides).client;
   try{await c.getProcess(1);assert.fail('expected error');}catch(e){assert.ok(e instanceof EasyBpmError);assert.notEqual(e,poisoned);assert.ok(!JSON.stringify(e).includes('SECRET_CANARY'));assert.ok(!e.stack.includes('SECRET_CANARY'));assert.equal(e.cause,undefined);}
 }
});
test('deadline covers provider, fetch and body, including uncooperative transports',async()=>{
 const never=()=>new Promise(()=>{});
 for(const overrides of [{bearer:never},{fetch:never},{fetch:async()=>({ok:true,status:200,json:never})}]) {
   const e=await fails(()=>setup(instance,{timeoutMs:15,...overrides}).client.startProcess('demo'),'timeout');assert.equal(e.outcome,overrides.bearer?'not_dispatched':'unknown');
 }
});
test('pre-cancel and post-dispatch cancel settle with safe outcome',async()=>{
 const controller=new AbortController();controller.abort('SECRET');const {client,calls}=setup();await fails(()=>client.getProcess(1,{signal:controller.signal}),'cancelled');assert.equal(calls.length,0);
 const other=new AbortController();const started=setup(()=>new Promise(()=>{})).client.startProcess('demo',{}, {signal:other.signal});setTimeout(()=>other.abort(),10);const e=await fails(()=>started,'cancelled');assert.equal(e.outcome,'unknown');
});
test('late bearer never dispatches after deadline',async()=>{
 let resolve;const {client,calls}=setup(instance,{timeoutMs:5,bearer:()=>new Promise(r=>resolve=r)});await fails(()=>client.startProcess('demo'),'timeout');resolve('late');await new Promise(r=>setTimeout(r,10));assert.equal(calls.length,0);
});
test('invalid URLs, identifiers, pagination and lossy JSON fail before fetch',async()=>{
 for(const baseUrl of ['ftp://host','https://user:pass@host','https://host/?token=x','https://host/#x','https://host/context?','https://host/context#'])assert.throws(()=>setup(instance,{baseUrl}),EasyBpmError);
 const {client,calls}=setup();for(const key of ['', '.', '..','\ud800'])await fails(()=>client.startProcess(key),'configuration');
 for(const id of [-1,0,1.2,Number.MAX_SAFE_INTEGER+1])await fails(()=>client.getTask(id),'configuration');
 for(const bad of [undefined,NaN,Infinity,1n,new Date(),()=>{}])await fails(()=>client.startProcess('demo',{bad}),'configuration');
 const cycle={};cycle.self=cycle;await fails(()=>client.startProcess('demo',cycle),'configuration');await fails(()=>client.listTasks({size:0}),'configuration');assert.equal(calls.length,0);
});
test('input is copied before bearer resolution and token rotation is consumer owned',async()=>{
 let release;const vars={nested:{ok:true}};const {client,calls}=setup(instance,{bearer:()=>new Promise(r=>release=r)});const pending=client.startProcess('demo',vars);vars.nested.ok=false;release('current');await pending;assert.equal(JSON.parse(calls[0].init.body).variables.nested.ok,true);
});
test('real HTTP redirect is refused, destination receives no credential',async()=>{
 let reached=0,originReached=0;const destination=createServer((_,res)=>{reached++;res.end('{}');});await new Promise(r=>destination.listen(0,'127.0.0.1',r));
 const origin=createServer((_,res)=>{originReached++;res.writeHead(302,{Location:`http://127.0.0.1:${destination.address().port}/steal`});res.end();});await new Promise(r=>origin.listen(0,'127.0.0.1',r));
 try{const client=new EasyBpmClient({baseUrl:`http://127.0.0.1:${origin.address().port}`,bearer:()=> 'secret'});await fails(()=>client.getProcess(1),'network');assert.equal(originReached,1);assert.equal(reached,0);}finally{await Promise.all([new Promise(r=>origin.close(r)),new Promise(r=>destination.close(r))]);}
});
test('real HTTP body stall respects deadline',async()=>{
 const server=createServer((_,res)=>{res.writeHead(200,{'Content-Type':'application/json'});res.write('{');});await new Promise(r=>server.listen(0,'127.0.0.1',r));
 try{await fails(()=>new EasyBpmClient({baseUrl:`http://127.0.0.1:${server.address().port}`,bearer:()=> 'secret',timeoutMs:50}).getProcess(1),'timeout');}finally{server.closeAllConnections();await new Promise(r=>server.close(r));}
});
