import type { BpmnNode, ExtensionDescriptor, ExtensionSummary, ProcessVariable } from '../types';
import { fetchWithAuth, processService } from './processService';
import { isExtensionMetadata, supportedHttpAction, validateExtensionAction } from '../utils/extensionActions';

let identity = '';
let revision = 0;
/** Opaque context identity: never surface authentication data in UI/errors. No verified descriptor cache. */
export const getExtensionContextKey = (): string => {
  const current = `${processService.getApiBaseUrl()}\0${processService.getSession()?.token || ''}`;
  if (current !== identity) { identity = current; revision++; }
  return `extensions-context-${revision}`;
};
export const subscribeExtensionContext = (listener: () => void): (() => void) => {
  let previous = getExtensionContextKey();
  const changed = () => { const next = getExtensionContextKey(); if (next !== previous) { previous = next; listener(); } };
  window.addEventListener('storage', changed);
  window.addEventListener('easybpm-connection-change', changed);
  // Also covers host/runtime URL changes and session updates outside the connection dialog.
  const timer = window.setInterval(changed, 250);
  return () => { window.clearInterval(timer); window.removeEventListener('storage', changed); window.removeEventListener('easybpm-connection-change', changed); };
};
const request = async (path: string): Promise<unknown> => {
  const context = getExtensionContextKey();
  const base = processService.getApiBaseUrl();
  let response: Response;
  try { response = await fetchWithAuth(`${base}${path}`, { cache: 'no-store' }); }
  catch { throw new Error('Actions catalog is unavailable. Reconnect to the backend and retry, or detach the Action.'); }
  if (getExtensionContextKey() !== context) throw new Error('The backend or session changed. Retry Action verification.');
  if (!response.ok) {
    const reason = response.status === 401 ? 'Sign in again' : response.status === 403 ? 'Modeler or Admin access is required' : response.status === 404 ? 'The exact extension version is unavailable' : 'The catalog request failed';
    throw new Error(`${reason} (${response.status}). Reconnect/retry or explicitly detach the Action.`);
  }
  let payload: unknown;
  try { payload = await response.json(); } catch { throw new Error('The Actions catalog returned invalid data. Retry or detach the Action.'); }
  if (getExtensionContextKey() !== context) throw new Error('The backend or session changed. Retry Action verification.');
  return payload;
};
export const listExtensions = async (): Promise<ExtensionSummary[]> => {
  const payload = await request('/extensions') as { extensions?: ExtensionSummary[] };
  if (!Array.isArray(payload?.extensions) || !payload.extensions.every(e => e && typeof e.id === 'string' && typeof e.version === 'string' && typeof e.name === 'string')) throw new Error('The Actions catalog returned invalid summaries. Retry.');
  return payload.extensions;
};
export const fetchExtensionDescriptor = async (id: string, version: string): Promise<ExtensionDescriptor> => {
  const descriptor = await request(`/extensions/${encodeURIComponent(id)}/versions/${encodeURIComponent(version)}`) as ExtensionDescriptor;
  const text = (value: unknown) => value == null || typeof value === 'string';
  if (!descriptor || descriptor.id !== id || descriptor.version !== version || typeof descriptor.name !== 'string' || !text(descriptor.description) || !Array.isArray(descriptor.actions) || !descriptor.actions.every(a => a && typeof a.id === 'string' && typeof a.name === 'string' && text(a.description))) throw new Error('The exact extension descriptor does not match the requested reference. Retry or detach.');
  return descriptor;
};

/** Called for EVERY deployment attempt; never substitutes list/another version/offline metadata. */
export const verifyExtensionDeployment = async (nodes: BpmnNode[], variables: ProcessVariable[]): Promise<void> => {
  const context = getExtensionContextKey();
  const exact = new Map<string, Promise<ExtensionDescriptor>>();
  for (const node of nodes) {
    if (node.data.extensionAction === undefined) continue;
    if (node.type !== 'api-task') throw new Error(`Node ${node.id}: Action metadata is only supported on API tasks.`);
    const errors = validateExtensionAction(node.data, variables);
    if (errors.length) throw new Error(`Node ${node.id}: ${errors[0]}`);
    const metadata = node.data.extensionAction;
    if (!isExtensionMetadata(metadata)) throw new Error(`Node ${node.id}: unsupported Action metadata.`);
    const key = JSON.stringify([metadata.extensionId, metadata.extensionVersion]);
    if (!exact.has(key)) exact.set(key, fetchExtensionDescriptor(metadata.extensionId, metadata.extensionVersion));
    let descriptor: ExtensionDescriptor;
    try { descriptor = await exact.get(key)!; } catch (error) { throw new Error(`Node ${node.id}: ${error instanceof Error ? error.message : 'Action verification failed.'}`); }
    const unsupported = supportedHttpAction(descriptor, metadata.actionId);
    if (unsupported) throw new Error(`Node ${node.id}: ${unsupported} Reconnect/retry or detach the Action.`);
  }
  if (getExtensionContextKey() !== context) throw new Error('The backend or session changed during Action verification. Deploy again.');
};
