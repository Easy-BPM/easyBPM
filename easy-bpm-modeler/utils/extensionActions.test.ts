import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { actionData, actionMetadata, actionVariables, actionDefinition, httpDescriptor } from './extensionActions.fixture.ts';
import { apiTaskProperties, compileExtensionBody, isExtensionMetadata, parseActionLiteral, restoreApiTaskData, supportedHttpAction, validateExtensionAction } from './extensionActions.ts';
import { processDefinitionToBpmnXml } from './bpmnXml.ts';

test('only the exact explicit HTTP adapter is supported, including inherited-key required fields', () => {
  assert.equal(supportedHttpAction(httpDescriptor, 'request'), null);
  for (const patch of [{ id: 'org.example.crm' }, { version: '2.0.0' }, { schemaVersion: 2 }]) assert.ok(supportedHttpAction({ ...httpDescriptor, ...patch }, 'request'));
  assert.ok(supportedHttpAction(httpDescriptor, 'missing'));
  for (const action of [ { ...httpDescriptor.actions[0], kind: 'script' }, { ...httpDescriptor.actions[0], configuration: [...httpDescriptor.actions[0].configuration, { id: 'constructor', label: 'Required', type: 'string', required: true }] }, { ...httpDescriptor.actions[0], inputs: [{ id: 'new', label: 'New', type: 'string', required: false }] } ]) assert.ok(supportedHttpAction({ ...httpDescriptor, actions: [action] }, 'request'));
  assert.equal(supportedHttpAction({ ...httpDescriptor, actions: [{ ...httpDescriptor.actions[0], configuration: httpDescriptor.actions[0].configuration.map(f => ({ ...f, help: '<script>plain text</script>' })) }] }, 'request'), null);
});
test('compiler preserves typed false zero empty null nested and exact runtime variable tokens', () => {
  assert.deepEqual(JSON.parse(compileExtensionBody(actionMetadata, actionVariables).body!), { zero: 0, off: false, empty: '', nothing: null, nested: { items: [0, false, null] }, current: '{{current}}' });
  assert.deepEqual(validateExtensionAction(actionData, actionVariables), []);
  const whole = { ...actionMetadata, bodyMode: 'json', bodySource: 'variable', bodyVariable: 'current' };
  assert.equal(JSON.parse(compileExtensionBody(whole, actionVariables).body!), '{{current}}');
  assert.equal(parseActionLiteral('"0.1000000000000000001"', 'json').value, '0.1000000000000000001');
});
test('static precision resolver token type and malformed metadata guards', () => {
  for (const [text, type] of [['0.1000000000000000001', 'number'], ['9007199254740993', 'number'], ['1e999', 'number'], ['{"rate":0.1000000000000000001}', 'json'], ['{"nested":["{{current}}"]}', 'json'], ['hello ${current}', 'string'], ['"false"', 'boolean'], ['null', 'number'], ['{', 'json']]) assert.ok(parseActionLiteral(text, type).error, text);
  assert.equal(parseActionLiteral('false', 'boolean').value, false);
  for (const metadata of [null, {}, { ...actionMetadata, bodyMode: 'future' }, { ...actionMetadata, inputBindings: [{ source: 'broken' }] }]) {
    assert.equal(isExtensionMetadata(metadata), false);
    assert.ok(compileExtensionBody(metadata, actionVariables).errors.length);
  }
});
test('request members require unique names exact variables and compatible types without partial body', () => {
  for (const row of [{ id: 'bad', name: '', type: 'string', source: 'static', value: '' }, { id: 'bad', name: 'zero', type: 'string', source: 'static', value: '' }, { id: 'bad', name: 'bad', type: 'number', source: 'variable', value: 'current' }, { id: 'bad', name: 'bad', type: 'json', source: 'variable', value: 'missing.path' }]) {
    const result = compileExtensionBody({ ...actionMetadata, inputBindings: [...actionMetadata.inputBindings!, row] }, actionVariables);
    assert.ok(result.errors.length); assert.equal(result.body, undefined);
  }
});
test('deployment validation guards endpoint authority methods auth mapping and snapshot conflicts', () => {
  for (const patch of [{ apiEndpoint: 'https://{{current}}/api' }, { apiEndpoint: '{{current}}://host/path' }, { apiEndpoint: '/relative' }, { apiEndpoint: 'ftp://host/a' }, { apiEndpoint: 'https://user:password@host/' }, { method: 'PATCH' }, { apiAuthType: 'bearer', apiAuthRef: 'literal-secret' }, { apiAuthType: 'basic', apiAuthRef: '{{current}}' }, { apiAuthType: 'apikey', apiAuthRef: '$API_KEY', apiAuthKey: '' }, { body: '{}' }]) assert.ok(validateExtensionAction({ ...actionData, ...patch } as typeof actionData, actionVariables).length);
  for (const reference of ['@secret:CRM_AUTH', '$CRM_AUTH']) assert.deepEqual(validateExtensionAction({ ...actionData, apiAuthType: 'bearer', apiAuthRef: reference, apiEndpoint: 'https://example.org/customers/{{current}}' }, actionVariables), []);
  assert.ok(validateExtensionAction({ ...actionData, outputVariables: [...actionData.outputVariables!, actionData.outputVariables![0]] }, actionVariables).some(e => e.includes('duplicate target')));
  assert.ok(validateExtensionAction(actionData, actionVariables.filter(v => v.name !== 'responseCount')).length);
  assert.deepEqual(validateExtensionAction({ label: 'Legacy', apiEndpoint: '/legacy' }, []), []);
});
test('materialized properties and metadata preserve falsy primitive body unknown properties and exact fixture', () => {
  for (const value of [null, false, 0, '', { nested: [false, null] }, '{{current}}']) {
    const properties = { ...apiTaskProperties(actionData), body: value, customVendorData: { retain: true } };
    const restored = restoreApiTaskData({ properties, extensionAction: actionMetadata });
    assert.deepEqual(apiTaskProperties({ ...actionData, ...restored, preservedDefinition: { properties } }), properties);
  }
  assert.equal(readFileSync(new URL('../../docs/examples/extension-http-action.bpmn', import.meta.url), 'utf8'), processDefinitionToBpmnXml(actionDefinition));
});

test('detached marked JSON primitives survive reopen without Action metadata', () => {
  for (const value of [null, false, 0, '', 'plain string', [0, false, null]]) {
    const properties = { bodyEncoding: 'json', body: value, method: 'POST' };
    const restored = restoreApiTaskData({ properties });
    const exported = apiTaskProperties({ label: 'Detached', ...restored });
    assert.deepEqual(exported.body, value);
    assert.equal(exported.bodyEncoding, 'json');
  }
});

test('invalid credential draft and missing transport marker block deployment without changing saved snapshot', () => {
  const invalid = { ...actionData, apiAuthType: 'bearer' as const, apiAuthRef: '@secret:CRM_AUTH', extensionAction: { ...actionMetadata, authRefInvalid: true } };
  assert.ok(validateExtensionAction(invalid, actionVariables).some(error => error.includes('draft')));
  assert.equal((apiTaskProperties(invalid).auth as { ref: string }).ref, '@secret:CRM_AUTH');
  const imported = { ...actionData, apiBodyEncoding: undefined };
  assert.ok(validateExtensionAction(imported, actionVariables).some(error => error.includes('encoding')));
  assert.equal(apiTaskProperties(imported).bodyEncoding, undefined);
});
