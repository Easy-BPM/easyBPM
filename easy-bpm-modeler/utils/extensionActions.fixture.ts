import type { ExtensionDescriptor, NodeData, ProcessVariable, ExtensionActionMetadata } from '../types';
import { apiTaskProperties, compileExtensionBody, HTTP_ACTION_REFERENCE } from './extensionActions.ts';

export const httpDescriptor: ExtensionDescriptor = { schemaVersion: 1, id: 'net.easybpm.http', version: '1.0.0', name: 'HTTP', actions: [{ id: 'request', name: 'HTTP request', kind: 'http', configuration: [
  { id: 'endpoint', label: 'Endpoint', type: 'string', required: true }, { id: 'method', label: 'Method', type: 'string', required: true },
  { id: 'auth-reference', label: 'Authentication reference', type: 'secret-reference', required: false }, { id: 'body', label: 'Body', type: 'json', required: false }
], inputs: [], outputs: [] }] };
export const actionVariables: ProcessVariable[] = [
  { id: 'current', name: 'current', type: 'string', defaultValue: 'design-default' },
  ...(['responseCount', 'responseEnabled', 'responseEmpty', 'responseNull', 'responseNested', 'responseCurrent'] as const).map((name, i) => ({ id: name, name, type: ['number', 'boolean', 'string', 'json', 'json', 'string'][i] as ProcessVariable['type'], defaultValue: ['0', 'false', '', 'null', '{}', ''][i] }))
];
export const actionMetadata: ExtensionActionMetadata = { ...HTTP_ACTION_REFERENCE, bodyMode: 'members', inputBindings: [
  { id: 'zero', name: 'zero', type: 'number', source: 'static', value: '0' },
  { id: 'off', name: 'off', type: 'boolean', source: 'static', value: 'false' },
  { id: 'empty', name: 'empty', type: 'string', source: 'static', value: '' },
  { id: 'nothing', name: 'nothing', type: 'json', source: 'static', value: 'null' },
  { id: 'nested', name: 'nested', type: 'json', source: 'static', value: '{"items":[0,false,null]}' },
  { id: 'current', name: 'current', type: 'string', source: 'variable', value: 'current' }
] };
export const actionData: NodeData = { label: 'Typed HTTP Action', apiEndpoint: 'http://127.0.0.1:18089/action', method: 'POST', apiAuthType: 'none', apiBodyEncoding: 'json', extensionAction: actionMetadata,
  body: compileExtensionBody(actionMetadata, actionVariables).body,
  outputVariables: ['count', 'enabled', 'empty', 'nothing', 'nested', 'current'].map((name, i) => ({ id: `output-${i}`, name, mappingType: 'variable', value: actionVariables[i + 1].name, type: actionVariables[i + 1].type }))
};
/** Same compiler/properties adapter used by the real App export path. Consumed by worker integration. */
export const actionDefinition = {
  processId: 'extension-http-action-fixture', processName: 'Extension HTTP Action fixture',
  variables: actionVariables.map(v => ({ name: v.name, type: v.type, initialValue: v.defaultValue })),
  nodes: [
    { id: 'start', type: 'StartEvent', next: ['action-http'], position: { x: 80, y: 120 } },
    { id: 'action-http', name: actionData.label, type: 'APITask', next: ['end'], properties: apiTaskProperties(actionData), extensionAction: actionMetadata, position: { x: 220, y: 100 } },
    { id: 'end', type: 'EndEvent', position: { x: 420, y: 120 } }
  ], flows: [{ id: 'flow-start-action', from: 'start', to: 'action-http' }, { id: 'flow-action-end', from: 'action-http', to: 'end' }]
};
