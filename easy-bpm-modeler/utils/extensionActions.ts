import type { ExtensionActionMetadata, ExtensionDescriptor, NodeData, ProcessVariable } from '../types';

const object = (v: unknown): v is Record<string, unknown> => !!v && typeof v === 'object' && !Array.isArray(v);
const valueTypes = ['string', 'number', 'boolean', 'json'];
const token = /\{\{([^{}]+)}}|\$\{([^{}]+)}/g;
const hasToken = (s: string) => /\{\{[^{}]+}}|\$\{[^{}]+}/.test(s);
export const HTTP_ACTION_REFERENCE = { extensionId: 'net.easybpm.http', extensionVersion: '1.0.0', actionId: 'request' };

export const isExtensionMetadata = (value: unknown): value is ExtensionActionMetadata => {
  if (!object(value) || !['extensionId', 'extensionVersion', 'actionId'].every(k => typeof value[k] === 'string')) return false;
  if (value.bodyMode !== 'json' && value.bodyMode !== 'members') return false;
  if (value.bodySource !== undefined && value.bodySource !== 'static' && value.bodySource !== 'variable') return false;
  if (value.authRefInvalid !== undefined && typeof value.authRefInvalid !== 'boolean') return false;
  if (value.bodyDraft !== undefined && typeof value.bodyDraft !== 'string' || value.bodyVariable !== undefined && typeof value.bodyVariable !== 'string') return false;
  return value.inputBindings === undefined || Array.isArray(value.inputBindings) && value.inputBindings.every(row => object(row) && ['id', 'name', 'type', 'source', 'value'].every(k => typeof row[k] === 'string') && valueTypes.includes(row.type as string) && ['static', 'variable'].includes(row.source as string));
};

export const supportedHttpAction = (descriptor: ExtensionDescriptor, actionId: string): string | null => {
  if (!object(descriptor) || descriptor.schemaVersion !== 1 || descriptor.id !== HTTP_ACTION_REFERENCE.extensionId || descriptor.version !== HTTP_ACTION_REFERENCE.extensionVersion || actionId !== HTTP_ACTION_REFERENCE.actionId) return 'This exact extension/action version has no supported Modeler adapter.';
  if (!Array.isArray(descriptor.actions)) return 'The descriptor action list is invalid.';
  const actions = descriptor.actions.filter(action => action?.id === actionId);
  if (actions.length !== 1) return 'The exact action is missing or ambiguous.';
  const action = actions[0];
  if (action.kind !== 'http' || !Array.isArray(action.configuration) || !Array.isArray(action.inputs) || !Array.isArray(action.outputs) || action.inputs.length || action.outputs.length) return 'The HTTP adapter requires the supported v1 field contract.';
  const expected: Record<string, [string, boolean]> = { endpoint: ['string', true], method: ['string', true], 'auth-reference': ['secret-reference', false], body: ['json', false] };
  if (new Set(action.configuration.map(f => f?.id)).size !== action.configuration.length) return 'The descriptor contains duplicate configuration fields.';
  for (const [id, [type, required]] of Object.entries(expected)) {
    const field = action.configuration.find(f => f?.id === id);
    if (!field || field.type !== type || field.required !== required) return 'The HTTP adapter field contract is incompatible.';
  }
  if (action.configuration.some(f => !object(f) || typeof f.label !== 'string' || typeof f.required !== 'boolean' || f.help != null && typeof f.help !== 'string' || !Object.hasOwn(expected, f.id) && f.required)) return 'The descriptor has unsupported required configuration.';
  return null;
};

const decimalIdentity = (value: string): string => {
  const match = value.match(/^(-?)(\d+)(?:\.(\d+))?(?:[eE]([+-]?\d+))?$/);
  if (!match) return value;
  let digits = (match[2] + (match[3] || '')).replace(/^0+/, '');
  if (!digits) return '0';
  let power = BigInt(match[4] || '0') - BigInt((match[3] || '').length);
  while (digits.endsWith('0')) { digits = digits.slice(0, -1); power++; }
  return `${match[1]}${digits}e${power}`;
};
const containsLiteralToken = (value: unknown): boolean => typeof value === 'string' ? hasToken(value) : Array.isArray(value) ? value.some(containsLiteralToken) : object(value) ? Object.entries(value).some(([key, child]) => hasToken(key) || containsLiteralToken(child)) : false;

export const parseActionLiteral = (text: string, type: string): { value?: unknown; error?: string } => {
  try {
    const value = type === 'string' ? text : JSON.parse(text);
    if (type !== 'json' && typeof value !== type) return { error: 'Enter a literal matching the selected type.' };
    if (type !== 'string') {
      const tokens = text.match(/"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g) || [];
      if (tokens.some(n => !n.startsWith('"') && (!Number.isFinite(Number(n)) || decimalIdentity(n) !== decimalIdentity(String(Number(n)))))) return { error: 'Numbers must round-trip exactly; bind a process variable for higher precision.' };
    }
    if (containsLiteralToken(value)) return { error: 'Literal resolver tokens are unsupported; use an explicit variable binding or adjust the content.' };
    return { value };
  } catch { return { error: 'Enter valid JSON matching the selected type.' }; }
};
const variableError = (name: string, type: string, variables: ProcessVariable[]): string | undefined => {
  const matches = variables.filter(v => v.name === name);
  if (!name || matches.length !== 1 || hasToken(name) || /[{}]/.test(name)) return 'Select one existing exact process-variable name.';
  if (type !== 'json' && matches[0].type !== type) return 'The selected process-variable type is incompatible.';
};

export const compileExtensionBody = (metadata: unknown, variables: ProcessVariable[]): { body?: string; errors: string[] } => {
  const errors: string[] = [];
  if (!isExtensionMetadata(metadata)) return { errors: ['Action metadata is malformed or unsupported; detach or reapply a supported action.'] };
  if (metadata.bodyMode === 'json') {
    if (metadata.bodySource === 'variable') {
      const error = variableError(metadata.bodyVariable || '', 'json', variables);
      return error ? { errors: [`Body: ${error}`] } : { body: JSON.stringify(`{{${metadata.bodyVariable}}}`), errors };
    }
    const text = metadata.bodyDraft || '';
    if (!text.trim()) return { errors };
    const parsed = parseActionLiteral(text, 'json');
    return parsed.error ? { errors: [`Body: ${parsed.error}`] } : { body: JSON.stringify(parsed.value), errors };
  }
  const result: Record<string, unknown> = Object.create(null);
  const seen = new Set<string>();
  for (const [index, row] of (metadata.inputBindings || []).entries()) {
    const label = `Request member ${index + 1}`;
    if (!row.name.trim() || seen.has(row.name) || hasToken(row.name)) errors.push(`${label}: enter a unique nonblank member name without resolver tokens.`);
    seen.add(row.name);
    if (row.source === 'variable') {
      const error = variableError(row.value, row.type, variables);
      if (error) errors.push(`${label}: ${error}`);
      else result[row.name] = `{{${row.value}}}`;
    } else {
      const parsed = parseActionLiteral(row.value, row.type);
      if (parsed.error) errors.push(`${label}: ${parsed.error}`);
      else result[row.name] = parsed.value;
    }
  }
  return errors.length ? { errors } : { body: JSON.stringify(result), errors };
};

const comparable = (value: unknown): unknown => Array.isArray(value) ? value.map(comparable) : object(value) ? Object.fromEntries(Object.keys(value).sort().map(k => [k, comparable(value[k])])) : value;
const bodyValue = (body: string | undefined): unknown => { if (!body) return undefined; try { return JSON.parse(body); } catch { return body; } };
export const validateExtensionAction = (data: NodeData, variables: ProcessVariable[]): string[] => {
  if (data.extensionAction === undefined) return [];
  if (!isExtensionMetadata(data.extensionAction)) return ['Action metadata is malformed or unsupported; save is available, but deployment requires reapply or detach.'];
  const metadata = data.extensionAction;
  const errors: string[] = [];
  if (data.apiBodyEncoding !== 'json') errors.push('Body encoding snapshot conflicts with the Action adapter. Explicitly recompile, reapply or detach before deployment.');
  if (metadata.extensionId !== HTTP_ACTION_REFERENCE.extensionId || metadata.extensionVersion !== HTTP_ACTION_REFERENCE.extensionVersion || metadata.actionId !== HTTP_ACTION_REFERENCE.actionId) errors.push('The exact action reference has no supported Modeler adapter; detach or select a supported action.');
  const url = data.apiEndpoint || '';
  try {
    if (!/^https?:\/\/[^/\s?#]+/i.test(url)) throw Error();
    const authority = url.match(/^https?:\/\/([^/\s?#]+)/i)?.[1] || '';
    if (hasToken(authority) || authority.includes('@')) throw Error();
    const parsed = new URL(url.replace(token, 'variable'));
    if (!['http:', 'https:'].includes(parsed.protocol)) throw Error();
    for (const match of url.matchAll(token)) {
      if (variableError(match[1] || match[2], 'json', variables)) errors.push('Endpoint: bind an existing exact process variable.');
    }
  } catch { errors.push('Endpoint: enter an absolute HTTP/HTTPS URL; variable tokens are allowed only after the host.'); }
  if (!['GET', 'POST', 'PUT', 'DELETE'].includes(data.method || '')) errors.push('Method: select GET, POST, PUT or DELETE.');
  const auth = data.apiAuthType || 'none';
  if (auth !== 'none' && metadata.authRefInvalid) errors.push('Authentication: the reference draft is invalid and was not saved. Enter a valid reference before deployment.');
  if (!['none', 'bearer', 'basic', 'apikey'].includes(auth)) errors.push('Authentication: select a supported mode.');
  if (auth !== 'none' && !/^(@secret:[A-Za-z][A-Za-z0-9_-]{1,99}|\$[A-Za-z_][A-Za-z0-9_]*)$/.test(data.apiAuthRef || '')) errors.push('Authentication: use a valid workspace @secret:NAME or $ENV_NAME reference; literal credentials and interpolation are not allowed.');
  if (auth === 'basic' && !/^\$[A-Za-z_][A-Za-z0-9_]*$/.test(data.apiAuthRef || '')) errors.push('Authentication: Basic requires $ENV_PREFIX, resolved as ENV_PREFIX_USERNAME and ENV_PREFIX_PASSWORD; stored secrets are unsupported for Basic.');
  if (auth === 'apikey' && (!['header', 'query'].includes(data.apiAuthIn || 'header') || !(data.apiAuthKey || '').trim())) errors.push('Authentication: API-key location and key name are required.');
  const compiled = compileExtensionBody(metadata, variables);
  errors.push(...compiled.errors);
  if (!compiled.errors.length && JSON.stringify(comparable(bodyValue(compiled.body))) !== JSON.stringify(comparable(bodyValue(data.body)))) errors.push('Body snapshot conflicts with the Action draft. Explicitly recompile, reapply or detach before deployment.');
  const targets = new Set<string>();
  for (const [i, output] of (data.outputVariables || []).entries()) {
    if (!output.name.trim()) errors.push(`Response mapping ${i + 1}: a source JSON path is required.`);
    if (output.mappingType !== 'variable' || !valueTypes.includes(output.type) || variableError(output.value, 'json', variables)) errors.push(`Response mapping ${i + 1}: select an existing target variable and supported type.`);
    const target = variables.find(v => v.name === output.value);
    if (target && target.type !== 'json' && target.type !== output.type) errors.push(`Response mapping ${i + 1}: the target variable type is incompatible.`);
    if (targets.has(output.value)) errors.push(`Response mapping ${i + 1}: duplicate target variable.`);
    targets.add(output.value);
  }
  return errors;
};

export const applyHttpAction = (_data: NodeData): Partial<NodeData> => ({
  extensionAction: { ...HTTP_ACTION_REFERENCE, bodyMode: 'json', bodySource: 'static', bodyDraft: '', inputBindings: [] },
  apiEndpoint: '', method: 'GET', body: '', apiBodyEncoding: 'json', apiAuthType: 'none', apiAuthRef: '', apiAuthIn: undefined, apiAuthKey: undefined, outputVariables: []
});

/** Existing materialized properties remain authoritative, including for invalid/offline authoring drafts. */
export const apiTaskProperties = (data: NodeData): Record<string, unknown> => {
  const previous = data.preservedDefinition?.properties;
  const properties: Record<string, unknown> = { ...(object(previous) ? previous : {}), url: data.apiEndpoint, method: data.method || 'GET', outputs: (data.outputVariables || []).map(v => ({ target: 'variable', sourceName: v.name, type: v.type, value: v.value })) };
  delete properties.bodyEncoding;
  if (data.apiBodyEncoding !== undefined) properties.bodyEncoding = data.apiBodyEncoding;
  delete properties.auth; delete properties.body;
  if (data.body) properties.body = bodyValue(data.body);
  if (data.apiAuthType && data.apiAuthType !== 'none' && data.apiAuthRef?.trim()) properties.auth = { type: data.apiAuthType, ref: data.apiAuthRef.trim(), ...(data.apiAuthType === 'apikey' ? { in: data.apiAuthIn || 'header', key: data.apiAuthKey?.trim() || 'X-API-Key' } : {}) };
  return properties;
};

export const restoreApiTaskData = (node: Record<string, any>): Partial<NodeData> => {
  const p = node.properties || node.service || {};
  const action = node.extensionAction;
  return { extensionAction: action, apiEndpoint: p.url, method: p.method, apiBodyEncoding: p.bodyEncoding,
    body: (action !== undefined || p.bodyEncoding === 'json') && p.body !== undefined ? JSON.stringify(p.body, null, 2) : typeof p.body === 'object' ? JSON.stringify(p.body, null, 2) : p.body,
    apiAuthType: p.auth?.type || 'none', apiAuthRef: p.auth?.ref || '', apiAuthIn: p.auth?.in, apiAuthKey: p.auth?.key,
    outputVariables: (p.outputs || []).map((o: any, i: number) => ({ id: `response-${i}`, name: String(o.sourceValue || o.sourceName || ''), type: o.type, mappingType: 'variable', value: o.targetVariable || o.value })) };
};
