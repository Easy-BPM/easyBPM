import { writeFile } from 'node:fs/promises';
import { actionDefinition } from '../utils/extensionActions.fixture.ts';
import { processDefinitionToBpmnXml } from '../utils/bpmnXml.ts';
await writeFile(new URL('../../docs/examples/extension-http-action.bpmn', import.meta.url), processDefinitionToBpmnXml(actionDefinition));
console.log('Generated BPMN fixture from the Modeler Action compiler and XML exporter.');
