/** JSON numbers follow JavaScript finite-number precision, not arbitrary precision. */
export type JsonValue = null | boolean | number | string | JsonValue[] | JsonObject;
export interface JsonObject { [key: string]: JsonValue }
export type ProcessStatus = 'ACTIVE' | 'WAITING' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
export interface ProcessDefinition {
  id: number; key: string; processName: string | null; description: string | null;
  version: number; definitionJson: string; definitionXml: string;
}
export interface ProcessInstance {
  id: number; processDefinition: ProcessDefinition; status: ProcessStatus;
  currentNode: string[] | null; nodeHistory: string[];
  errorMessage: string | null; errorNodeId: string | null;
  createdAt: string; updatedAt: string; parentInstanceId: number | null;
  callActivityNodeId: string | null; completionNodeId: string | null; nestingLevel: number;
}
export interface ProcessVariable {
  id: number; processInstanceId: number; name: string; value: JsonValue;
  createdAt: string; updatedAt: string;
}
export type SlaStatus = 'ON_TRACK' | 'AT_RISK' | 'OVERDUE' | 'COMPLETED';
export interface Task {
  id: number; title: string | null; name: string; description: string | null;
  processInstanceId: number; nodeId: string; assignee: string | null;
  candidateUsers: string[]; candidateGroups: string[]; status: 'PENDING' | 'COMPLETED';
  createdAt: string; completedAt: string | null; formDbId: number | null; formId: string | null;
  variables: JsonObject; dueDate?: string | null; slaStatus?: SlaStatus | null;
  slaTimeZone?: string | null; completedWithinSla?: boolean | null;
}
export interface Page<T> {
  content: T[];
  page: {totalElements: number; totalPages: number; number: number; size: number};
}
export interface Pagination { page?: number; size?: number; sort?: readonly string[] }
export interface CallOptions { signal?: AbortSignal; timeoutMs?: number }
export type TaskFilterOperator = 'EQUALS' | 'NOT_EQUALS' | 'IN' | 'NOT_IN' |
  'GREATER_THAN' | 'GREATER_THAN_OR_EQUAL' | 'LESS_THAN' | 'LESS_THAN_OR_EQUAL' |
  'CONTAINS' | 'STARTS_WITH' | 'ENDS_WITH';
export interface TaskFilter {
  field: string; operator?: TaskFilterOperator; value?: JsonValue; values?: JsonValue[] | null;
  scope?: 'TASK' | 'PROCESS' | null; name?: string | null;
}
export interface PublishMessage {
  messageId?: string; messageName: string; correlationKey: string; variables?: JsonObject;
}
export interface MessageAcceptance {
  status: 'success' | 'unmatched' | 'failed' | 'received'; message: string;
  messageId: string; messageName: string; correlationKey: string; correlated: boolean; duplicate: boolean;
}
export interface ClientOptions {
  baseUrl: string;
  /** Evaluated once per call. The application owns storage and rotation. */
  bearer: () => string | Promise<string>;
  timeoutMs?: number;
  /** Must honor redirect:error, signal, credentials:omit and cache:no-store. */
  fetch?: typeof globalThis.fetch;
}
