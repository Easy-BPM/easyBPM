// Test-only provisioning supplies short-lived credentials through stdin, never command-line arguments.
import assert from 'node:assert/strict';
import {EasyBpmClient,EasyBpmError} from '../dist/index.js';
let input='';for await(const chunk of process.stdin)input+=chunk;
const config=JSON.parse(input);
const client=new EasyBpmClient({baseUrl:config.baseUrl,bearer:()=>config.token});
const other=new EasyBpmClient({baseUrl:config.baseUrl,bearer:()=>config.otherToken});
async function denied(fn,kind){try{await fn();throw Error('Expected denial');}catch(e){if(e instanceof EasyBpmError){if(e.kind!==kind)throw e;}else throw Error('Denial contract mismatch');}}
let stage='start';
try {
 const values={nil:null,enabled:false,count:2,nested:{array:[1,false,null,'text']},caseId:config.key};
 const instance=await client.startProcess(config.key,values);
 assert.equal((await client.getProcess(instance.id)).id,instance.id);
 assert.ok((await client.listProcesses({size:10})).content.length>0);
 stage='variables';const vars=await client.getProcessVariables(instance.id);
 assert.deepEqual(vars.find(v=>v.name==='nested').value,values.nested);
 stage='task-search';const tasks=await client.searchTasks([{field:'processInstanceId',value:instance.id}],{size:10});
 assert.equal(tasks.content.length,1);const id=tasks.content[0].id;
 stage='claim-initial-task';assert.equal((await client.claimTask(id)).assignee,config.principal);
 stage='visibility-denial';await denied(()=>other.getTask(id),'forbidden');
 stage='scope-denial';await denied(()=>other.startProcess(config.key),'forbidden');
 stage='authentication-denial';await denied(()=>new EasyBpmClient({baseUrl:config.baseUrl,bearer:()=> 'invalid'}).getProcess(instance.id),'authentication');
 stage='visible-list';assert.ok(!(await other.listTasks({size:100})).content.some(t=>t.id===id));
 assert.equal((await client.getTask(id)).id,id);
 stage='claim';await client.unclaimTask(id);await client.claimTask(id);
 stage='draft';const draft=await client.saveTaskDraft(id,{approved:false,details:values.nested,nil:null});
 assert.deepEqual(draft.variables.details,values.nested);assert.equal(draft.variables.approved,false);
 stage='complete';assert.equal(await client.completeTask(id,{approved:true}),'Task completed successfully');
 const message={messageId:`${config.key}-event`,messageName:config.key,correlationKey:config.key,variables:{reply:values.nested}};
 stage='message';const accepted=await client.publishMessage(message);assert.equal(accepted.status,'success');assert.equal(accepted.correlated,true);
 assert.equal((await client.publishMessage(message)).duplicate,true);
 assert.equal((await client.getProcess(instance.id)).status,'COMPLETED');
 assert.equal((await client.publishMessage({...message,messageId:`${config.key}-unmatched`,correlationKey:'missing'})).status,'unmatched');
 console.log('SDK_INTEGRATION_PASS');
} catch(e) { console.error(e instanceof EasyBpmError?`SDK_INTEGRATION_FAIL ${e.operation} ${e.kind} ${e.status}`:`SDK_INTEGRATION_ASSERTION_FAILED ${stage}`);process.exitCode=1; }
