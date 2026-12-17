import assert from 'node:assert/strict';
import test from 'node:test';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const { DOMParser: XmldomParser, XMLSerializer } = require('@xmldom/xmldom');
class TestDOMParser extends XmldomParser {
  parseFromString(...args: Parameters<typeof XmldomParser.prototype.parseFromString>) {
    const document = super.parseFromString(...args);
    const elementPrototype = Object.getPrototypeOf(document.documentElement);
    if (!Object.prototype.hasOwnProperty.call(elementPrototype, 'children')) {
      Object.defineProperty(elementPrototype, 'children', { configurable: true, get(this: { childNodes: ArrayLike<{ nodeType: number }> }) { return Array.from(this.childNodes).filter((node: { nodeType: number }) => node.nodeType === 1); } });
    }
    return document;
  }
}
globalThis.DOMParser = TestDOMParser;
globalThis.XMLSerializer = XMLSerializer;

const { bpmnXmlToProcessDefinition, processDefinitionToBpmnXml } = await import('./bpmnXml.ts');
const { validateInclusiveGatewayRouting } = await import('./inclusiveGatewayValidation.ts');
const fixture = await readFile(new URL('../qa-processes/processes/qa-inclusive-gateway-default.bpmn', import.meta.url), 'utf8');

test('Inclusive Gateway serializes its native default sequence-flow reference and flow conditions', () => {
  const xml = processDefinitionToBpmnXml({
    processId: 'inclusive_process',
    processName: 'Inclusive Process',
    nodes: [
      { id: 'route', name: 'Route', type: 'InclusiveGateway', defaultFlowId: 'flow_default' },
      { id: 'matched', name: 'Matched', type: 'EndEvent' },
      { id: 'fallback', name: 'Fallback', type: 'EndEvent' }
    ],
    flows: [
      { id: 'flow_match', from: 'route', to: 'matched', condition: '${approved} == true' },
      { id: 'flow_default', from: 'route', to: 'fallback' }
    ]
  });

  assert.match(xml, /<bpmn:inclusiveGateway[^>]*default="flow_default"/);
  assert.match(xml, /<bpmn:sequenceFlow id="flow_match"[^>]*>[\s\S]*?<bpmn:conditionExpression[^>]*>\$\{approved\} == true<\/bpmn:conditionExpression>/);
  assert.match(xml, /<bpmn:sequenceFlow id="flow_default" sourceRef="route" targetRef="fallback"\/>/);
});

test('Inclusive Gateway default reference is escaped as an XML attribute', () => {
  const xml = processDefinitionToBpmnXml({
    processId: 'inclusive_process',
    nodes: [{ id: 'route', type: 'InclusiveGateway', defaultFlowId: 'flow&default' }],
    flows: []
  });
  assert.match(xml, /default="flow&amp;default"/);
});

test('Inclusive Gateway import, name/layout edits, and export preserve flow identity and conditions', () => {
  const imported: any = bpmnXmlToProcessDefinition(fixture);
  const gateway = imported.nodes.find((node: any) => node.id === 'route');
  assert.equal(gateway.defaultFlowId, 'flow_default');
  assert.equal(imported.flows.find((flow: any) => flow.id === 'flow_match').condition, '${approved} == true');

  gateway.name = 'Updated route';
  gateway.position = { x: 420, y: 180 };
  const roundTrip: any = bpmnXmlToProcessDefinition(processDefinitionToBpmnXml(imported));
  const exportedGateway = roundTrip.nodes.find((node: any) => node.id === 'route');
  assert.equal(exportedGateway.name, 'Updated route');
  assert.deepEqual(exportedGateway.position, { x: 420, y: 180 });
  assert.equal(exportedGateway.defaultFlowId, 'flow_default');
  assert.equal(roundTrip.flows.find((flow: any) => flow.id === 'flow_match').condition, '${approved} == true');
});

test('Event-based Gateway uses native BPMN XML attributes and preserves event catch targets', () => {
  const definition = {
    processId: 'event_race', processName: 'Event race',
    nodes: [
      { id: 'start', type: 'StartEvent' },
      { id: 'race', type: 'EventBasedGateway', eventGatewayType: 'Exclusive', instantiate: false },
      { id: 'mail', type: 'MessageIntermediateCatchEvent', message: { name: 'invoice', correlationKeys: ['${invoiceId}'] } },
      { id: 'delay', type: 'TimerEvent', properties: { timeoutSeconds: 30 } },
      { id: 'mail_done', type: 'EndEvent' }, { id: 'timer_done', type: 'EndEvent' }
    ],
    flows: [
      { id: 'in', from: 'start', to: 'race' }, { id: 'message_wins', from: 'race', to: 'mail' },
      { id: 'timer_wins', from: 'race', to: 'delay' }, { id: 'mail_next', from: 'mail', to: 'mail_done' },
      { id: 'timer_next', from: 'delay', to: 'timer_done' }
    ]
  };
  const xml = processDefinitionToBpmnXml(definition);
  assert.match(xml, /<bpmn:eventBasedGateway[^>]*eventGatewayType="Exclusive" instantiate="false"/);
  const roundTrip = bpmnXmlToProcessDefinition(xml);
  const gateway = roundTrip.nodes.find((node: any) => node.id === 'race');
  assert.equal(gateway.type, 'EventBasedGateway');
  assert.equal(gateway.eventGatewayType, 'Exclusive');
  assert.equal(gateway.instantiate, false);
  assert.deepEqual(roundTrip.flows.map((flow: any) => flow.id), definition.flows.map((flow: any) => flow.id));
  assert.equal(roundTrip.nodes.find((node: any) => node.id === 'mail').message.name, 'invoice');
  assert.equal(roundTrip.nodes.find((node: any) => node.id === 'delay').properties.timeoutSeconds, 30);
});

test('Imported default conditions remain invalid until explicitly removed', () => {
  const imported: any = bpmnXmlToProcessDefinition(fixture);
  const gateway = imported.nodes.find((node: any) => node.id === 'route');
  const defaultFlow = imported.flows.find((flow: any) => flow.id === gateway.defaultFlowId);
  defaultFlow.condition = '${fallback} == true';

  assert.match(validateInclusiveGatewayRouting(gateway.id, gateway.defaultFlowId, [defaultFlow])[0].message, /cannot have a condition expression/);
  defaultFlow.condition = null;
  assert.deepEqual(validateInclusiveGatewayRouting(gateway.id, gateway.defaultFlowId, [defaultFlow]), []);
  assert.match(validateInclusiveGatewayRouting(gateway.id, 'missing-flow', [defaultFlow])[0].message, /must reference one of its outgoing/);
  assert.match(validateInclusiveGatewayRouting(gateway.id, undefined, [{ id: 'flow-bad', condition: '${}' }])[0].message, /malformed/);
});
