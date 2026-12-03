import { EasyBpmError, httpKind, type ErrorKind, type Operation, type Outcome } from './errors.js';
import { jsonCopy } from './json.js';
import type { ClientOptions, CallOptions, Pagination, JsonObject, ProcessInstance, ProcessVariable, Task, TaskFilter, Page, PublishMessage, MessageAcceptance } from './types.js';

const object = (v: unknown): v is Record<string, unknown> => v !== null && typeof v === 'object' && !Array.isArray(v);
const idNumber = (v: unknown) => typeof v === 'number' && Number.isSafeInteger(v) && v > 0;
const strings = (v: unknown) => Array.isArray(v) && v.every(x => typeof x === 'string');
const nullableString = (v: unknown) => v === null || typeof v === 'string';
const nullableId = (v: unknown) => v === null || idNumber(v);
const process = (v: unknown) => {
  if (!object(v) || !idNumber(v.id) || typeof v.status !== 'string' || !['ACTIVE','WAITING','COMPLETED','FAILED','CANCELLED'].includes(v.status) || !object(v.processDefinition)) return false;
  const d = v.processDefinition;
  return idNumber(d.id) && typeof d.key === 'string' && nullableString(d.processName) && nullableString(d.description) && idNumber(d.version) && typeof d.definitionJson === 'string' && typeof d.definitionXml === 'string'
    && (v.currentNode === null || strings(v.currentNode)) && strings(v.nodeHistory) && nullableString(v.errorMessage) && nullableString(v.errorNodeId) && typeof v.createdAt === 'string' && typeof v.updatedAt === 'string'
    && nullableId(v.parentInstanceId) && nullableString(v.callActivityNodeId) && nullableString(v.completionNodeId) && Number.isSafeInteger(v.nestingLevel) && Number(v.nestingLevel) >= 0;
};
const task = (v: unknown) => object(v) && idNumber(v.id) && idNumber(v.processInstanceId) && typeof v.status === 'string' && ['PENDING','COMPLETED'].includes(v.status) && object(v.variables)
  && nullableString(v.title) && typeof v.name === 'string' && nullableString(v.description) && typeof v.nodeId === 'string' && nullableString(v.assignee) && strings(v.candidateUsers) && strings(v.candidateGroups)
  && typeof v.createdAt === 'string' && nullableString(v.completedAt) && nullableId(v.formDbId) && nullableString(v.formId)
  && (v.dueDate === undefined || nullableString(v.dueDate)) && (v.slaTimeZone === undefined || nullableString(v.slaTimeZone))
  && (v.slaStatus === undefined || v.slaStatus === null || (typeof v.slaStatus === 'string' && ['ON_TRACK','AT_RISK','OVERDUE','COMPLETED'].includes(v.slaStatus)))
  && (v.completedWithinSla === undefined || v.completedWithinSla === null || typeof v.completedWithinSla === 'boolean');
const page = (item: (v: unknown) => boolean) => (v: unknown) => object(v) && Array.isArray(v.content) && v.content.every(item) && object(v.page) && ['totalElements','totalPages','number','size'].every(k => Number.isSafeInteger((v.page as Record<string,unknown>)[k]) && Number((v.page as Record<string,unknown>)[k]) >= 0);
const message = (v: unknown) => object(v) && typeof v.status === 'string' && ['success','unmatched','failed','received'].includes(v.status) && ['message','messageId','messageName','correlationKey'].every(k => typeof v[k] === 'string') && typeof v.correlated === 'boolean' && typeof v.duplicate === 'boolean';
const variables = (v: unknown) => Array.isArray(v) && v.every(x => object(x) && idNumber(x.id) && idNumber(x.processInstanceId) && typeof x.name === 'string' && 'value' in x && typeof x.createdAt === 'string' && typeof x.updatedAt === 'string');
function segment(value: string | number): string {
  if (typeof value === 'number') { if (!idNumber(value)) throw new EasyBpmError('configuration'); }
  else if (typeof value !== 'string' || !value.trim() || value === '.' || value === '..') throw new EasyBpmError('configuration');
  try { return encodeURIComponent(String(value)); } catch { throw new EasyBpmError('configuration'); }
}
function query(input: Pagination = {}): string {
  const q = new URLSearchParams();
  for (const key of ['page','size'] as const) {
    const value = input[key];
    if (value !== undefined) {
      if (!Number.isSafeInteger(value) || value < (key === 'size' ? 1 : 0)) throw new EasyBpmError('configuration');
      q.set(key, String(value));
    }
  }
  if (input.sort !== undefined) {
    if (!Array.isArray(input.sort) || input.sort.some(s => typeof s !== 'string' || !s.trim())) throw new EasyBpmError('configuration');
    for (const value of input.sort) q.append('sort', value);
  }
  return q.size ? `?${q}` : '';
}
function jsonObject(value: JsonObject): unknown {
  const copied = jsonCopy(value);
  if (!object(copied)) throw new EasyBpmError('configuration');
  return copied;
}

/** Existing API client. Never retries and never logs credentials or server response bodies. */
export class EasyBpmClient {
  private readonly base: string;
  private readonly transport: typeof fetch;
  private readonly bearer: ClientOptions['bearer'];
  private readonly timeout: number;
  constructor(options: ClientOptions) {
    try {
      const url = new URL(options.baseUrl);
      if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.href.includes('?') || url.href.includes('#') || typeof options.bearer !== 'function') throw 0;
      this.base = url.href.replace(/\/+$/, '');
      this.transport = options.fetch ?? globalThis.fetch.bind(globalThis);
      this.bearer = options.bearer;
      this.timeout = options.timeoutMs ?? 30_000;
      this.checkTimeout(this.timeout);
    } catch { throw new EasyBpmError('configuration'); }
  }
  startProcess(key: string, vars: JsonObject = {}, options?: CallOptions): Promise<ProcessInstance> { return this.request('startProcess', 'POST', `/processes/${segment(key)}/start`, {variables: jsonObject(vars)}, process, options); }
  getProcess(id: number, options?: CallOptions): Promise<ProcessInstance> { return this.request('getProcess', 'GET', `/processes/instances/${segment(id)}`, undefined, process, options); }
  listProcesses(paging?: Pagination, options?: CallOptions): Promise<Page<ProcessInstance>> { return this.request('listProcesses', 'GET', `/processes/instances${query(paging)}`, undefined, page(process), options); }
  getProcessVariables(id: number, options?: CallOptions): Promise<ProcessVariable[]> { return this.request('getProcessVariables', 'GET', `/processes/instances/${segment(id)}/variables`, undefined, variables, options); }
  listTasks(paging?: Pagination, options?: CallOptions): Promise<Page<Task>> { return this.request('listTasks', 'GET', `/tasks${query(paging)}`, undefined, page(task), options); }
  getTask(id: number, options?: CallOptions): Promise<Task> { return this.request('getTask', 'GET', `/tasks/${segment(id)}`, undefined, task, options); }
  searchTasks(filters: TaskFilter[], paging?: Pagination, options?: CallOptions): Promise<Page<Task>> {
    if (!Array.isArray(filters)) throw new EasyBpmError('configuration');
    const copied = jsonCopy(filters) as Record<string,unknown>[];
    for (const filter of copied) {
      if (!object(filter) || typeof filter.field !== 'string' || !filter.field.trim()) throw new EasyBpmError('configuration');
      if (filter.operator === undefined) filter.operator = 'EQUALS';
      if (typeof filter.operator !== 'string' || !['EQUALS','NOT_EQUALS','IN','NOT_IN','GREATER_THAN','GREATER_THAN_OR_EQUAL','LESS_THAN','LESS_THAN_OR_EQUAL','CONTAINS','STARTS_WITH','ENDS_WITH'].includes(filter.operator)) throw new EasyBpmError('configuration');
    }
    return this.request('searchTasks', 'POST', `/tasks/search${query(paging)}`, {filters:copied}, page(task), options);
  }
  claimTask(id: number, options?: CallOptions): Promise<Task> { return this.request('claimTask','POST',`/tasks/${segment(id)}/claim`, undefined, task, options); }
  unclaimTask(id: number, options?: CallOptions): Promise<Task> { return this.request('unclaimTask','POST',`/tasks/${segment(id)}/unclaim`, undefined, task, options); }
  saveTaskDraft(id: number, vars: JsonObject, options?: CallOptions): Promise<Task> { return this.request('saveTaskDraft','POST',`/tasks/${segment(id)}/draft`, {variables: jsonObject(vars)}, task, options); }
  completeTask(id: number, vars: JsonObject = {}, options?: CallOptions): Promise<string> { return this.request('completeTask','POST',`/tasks/${segment(id)}/complete`, {variables: jsonObject(vars)}, v => v === 'Task completed successfully', options, true); }
  publishMessage(input: PublishMessage, options?: CallOptions): Promise<MessageAcceptance> {
    if (!input || typeof input.messageName !== 'string' || !input.messageName.trim() || typeof input.correlationKey !== 'string' || !input.correlationKey.trim() || (input.messageId !== undefined && (typeof input.messageId !== 'string' || !input.messageId.trim()))) throw new EasyBpmError('configuration');
    const body: Record<string,unknown> = {messageName:input.messageName, correlationKey:input.correlationKey};
    if (input.messageId !== undefined) body.messageId = input.messageId;
    if (input.variables !== undefined) body.variables = jsonObject(input.variables);
    return this.request('publishMessage','POST','/processes/messages',body,message,options);
  }
  private checkTimeout(value: number): void { if (!Number.isSafeInteger(value) || value <= 0 || value > 2_147_483_647) throw new EasyBpmError('configuration'); }
  private async request<T>(operation: Operation, method: string, path: string, body: unknown, validate: (v: unknown) => boolean, options: CallOptions = {}, text = false): Promise<T> {
    const timeout = options.timeoutMs ?? this.timeout;
    this.checkTimeout(timeout);
    const read = method === 'GET' || operation === 'searchTasks';
    const trusted = new Set<EasyBpmError>();
    let dispatched = false;
    const outcome = (): Outcome => dispatched ? (read ? 'read_only' : 'unknown') : 'not_dispatched';
    const failure = (kind: ErrorKind, status?: number) => {
      const error = new EasyBpmError(kind,operation,status,outcome());
      trusted.add(error); return error;
    };
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout> | undefined;
    let rejectStop: (error: EasyBpmError) => void = () => {};
    let stopped: EasyBpmError | undefined;
    const stop = (kind: 'timeout' | 'cancelled') => {
      if (stopped) return;
      stopped = failure(kind);
      rejectStop(stopped); controller.abort();
    };
    const onAbort = () => stop('cancelled');
    const interrupted = new Promise<never>((_, reject) => { rejectStop = reject; });
    // The handler is attached before a pre-aborted signal can reject.
    const run = async (): Promise<T> => {
      if (options.signal?.aborted) throw failure('cancelled');
      let credential: string;
      try { credential = await this.bearer(); }
      catch { throw failure('configuration'); }
      if (stopped) throw stopped;
      if (typeof credential !== 'string' || !credential || /[\s\x00-\x1f\x7f]/.test(credential)) throw failure('configuration');
      const headers: Record<string,string> = {Authorization:`Bearer ${credential}`,Accept:text ? 'text/plain' : 'application/json'};
      if (body !== undefined) headers['Content-Type'] = 'application/json';
      dispatched = true;
      let response: Response;
      try { response = await this.transport(this.base + path,{method,headers,signal:controller.signal,redirect:'error',credentials:'omit',cache:'no-store',...(body !== undefined ? {body:JSON.stringify(body)} : {})}); }
      catch { throw failure('network'); }
      if (stopped) { void response.body?.cancel().catch(() => {}); throw stopped; }
      if (!response.ok) {
        // Do not consume arbitrary unsafe error bodies. Status is the existing API contract.
        void response.body?.cancel().catch(() => {});
        throw failure(httpKind(response.status),response.status);
      }
      let value: unknown;
      try {
        value = text ? await response.text() : await response.json();
        if (!text) jsonCopy(value); // Validate JSON without changing ordinary response-object prototypes.
        if (!validate(value)) throw 0;
      } catch { throw failure('protocol',response.status); }
      return value as T;
    };
    try {
      options.signal?.addEventListener('abort',onAbort,{once:true});
      timer = setTimeout(() => stop('timeout'),timeout);
      return await Promise.race([run(),interrupted]);
    } catch (error) {
      if (stopped) throw stopped;
      if (error instanceof EasyBpmError && trusted.has(error)) throw error;
      throw new EasyBpmError(dispatched ? 'network' : 'configuration',operation,undefined,outcome());
    } finally {
      clearTimeout(timer); options.signal?.removeEventListener('abort',onAbort);
    }
  }
}
