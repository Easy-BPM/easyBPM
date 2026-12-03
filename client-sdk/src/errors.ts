export type ErrorKind = 'configuration' | 'authentication' | 'forbidden' | 'not_found' |
  'conflict' | 'validation' | 'limit' | 'server' | 'http' | 'network' | 'timeout' | 'cancelled' | 'protocol';
export type Operation = 'startProcess' | 'getProcess' | 'listProcesses' | 'getProcessVariables' |
  'listTasks' | 'getTask' | 'searchTasks' | 'claimTask' | 'unclaimTask' | 'saveTaskDraft' | 'completeTask' | 'publishMessage';
export type Outcome = 'not_dispatched' | 'read_only' | 'unknown';
/** Contains SDK-owned diagnostics only: no raw response, transport cause, URL or credential. */
export class EasyBpmError extends Error {
  readonly kind: ErrorKind;
  readonly operation: Operation | undefined;
  readonly status: number | undefined;
  readonly outcome: Outcome;
  readonly code: 'TASK_COMPLETED_WITH_INCIDENT' | undefined;
  constructor(kind: ErrorKind, operation?: Operation, status?: number, outcome: Outcome = 'not_dispatched', code?: 'TASK_COMPLETED_WITH_INCIDENT') {
    super(`EasyBPM request failed (${kind}).`);
    this.name = 'EasyBpmError'; this.kind = kind; this.operation = operation;
    this.status = status; this.outcome = outcome; this.code = code;
  }
  toJSON(): object {
    return { name: this.name, message: this.message, kind: this.kind, operation: this.operation,
      status: this.status, outcome: this.outcome, code: this.code };
  }
}
export function httpKind(status: number): ErrorKind {
  if (status === 401) return 'authentication';
  if (status === 403) return 'forbidden';
  if (status === 404) return 'not_found';
  if (status === 409) return 'conflict';
  if (status === 400 || status === 422) return 'validation';
  if (status === 413 || status === 429) return 'limit';
  return status >= 500 ? 'server' : 'http';
}
