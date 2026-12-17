import React, { useState, useCallback, useEffect, useMemo } from 'react';
import {
  AlertTriangle,
  Download,
  FilePlus2,
  User,
  Lock,
  Loader2,
  PanelRightClose,
  PanelRightOpen
} from 'lucide-react';
import { Palette } from './components/Palette';
import { Canvas } from './components/Canvas';
import { PropertiesPanel } from './components/PropertiesPanel';
import { FormModeler } from './components/FormModeler';
import { FormLibrary } from './components/FormLibrary';
import { DecisionModeler } from './components/DecisionModeler';
import { decisionService } from './services/decisionService';
import type { DecisionDefinition } from './decisionTypes';
import { decisionMappingErrors } from './components/BusinessRuleTaskEditor';
import { WelcomeScreen, WorkspaceResource, ProcessTemplateDefinition } from './components/WelcomeScreen';
import { AgentBoardModeler } from './components/AgentBoardModeler';
import { ModelerNavbar } from './components/ModelerNavbar';
import { EasyBpmLogoMark } from './components/EasyBpmLogoMark';
import { ThemeMode, ThemeToggle } from './components/ThemeToggle';
import { BpmnNode, BpmnEdge, ProcessVariable, NodeType, AppView, ValidationIssue, ValidationSummary, FormDefinition, Position } from './types';
import { generateId, snapToGrid } from './utils/geometry';
import { validateSla } from './utils/sla';
import { validateId } from './utils/validation';
import { validateInclusiveGatewayRouting } from './utils/inclusiveGatewayValidation';
import { Toaster, toast } from 'sonner';
import { AgentProcessDefinitionSummary, AvailableCredential, isAuthRequiredError, processService, fetchWithAuth } from './services/processService';
import { formService } from './services/formService';
import { importForm, generateJsonSchema } from './utils/formUtils';
import { bpmnXmlToProcessDefinition, isBpmnXml, processDefinitionToBpmnXml } from './utils/bpmnXml';
import { featureFlags } from './config/featureFlags';
import { getModelerApiBaseUrl, isDesktopModeler } from './config/runtimeConfig';
import { saveTextFile } from './services/desktopBridge';
import { apiTaskProperties, restoreApiTaskData, validateExtensionAction } from './utils/extensionActions';
import { verifyExtensionDeployment } from './services/extensionService';

const BOUNDARY_TYPES: NodeType[] = ['error-boundary', 'message-boundary', 'timer-boundary'];
const START_TYPES: NodeType[] = ['start', 'message-start'];
const END_TYPES: NodeType[] = ['end'];
const TASK_TYPES: NodeType[] = ['user-task', 'service-task', 'business-rule-task', 'api-task', 'code-task', 'ai-task', 'agent-process-call'];
const CONTAINER_TYPES: NodeType[] = ['pool'];
const VISUAL_NODE_TYPES: NodeType[] = ['pool', 'documentation'];
const FORM_KEY_PATTERN = /^[A-Za-z][A-Za-z0-9_-]*$/;

// Helper to safely convert values to strings, preventing "[object Object]"
const safeString = (value: any): string => {
  if (typeof value === 'string') return value;
  if (value === null || value === undefined) return '';
  if (typeof value === 'object') return '';
  return String(value);
};

type EditorMode = 'welcome' | 'process-editor' | 'form-editor' | 'agent-process-editor' | 'decision-editor';

const App: React.FC = () => {
   const isDesktop = isDesktopModeler();
   const [theme, setTheme] = useState<ThemeMode>(() => {
     const storedTheme = localStorage.getItem('easyBpmModelerTheme');
     if (storedTheme === 'light' || storedTheme === 'dark') return storedTheme;
     return window.matchMedia?.('(prefers-color-scheme: light)').matches ? 'light' : 'dark';
   });

   // Navigation state
   const [editorMode, setEditorMode] = useState<EditorMode>('welcome');
   const [workspaceResources, setWorkspaceResources] = useState<WorkspaceResource[]>([]);
   const [availableCredentials, setAvailableCredentials] = useState<AvailableCredential[]>([]);
   const [isLoadingWorkspaceResources, setIsLoadingWorkspaceResources] = useState(false);
   const [workspaceResourceError, setWorkspaceResourceError] = useState<string | null>(null);
   const [initialAgentDefinition, setInitialAgentDefinition] = useState<unknown | undefined>(undefined);
   const [initialDecisionDefinition, setInitialDecisionDefinition] = useState<DecisionDefinition | undefined>(undefined);

   // Process editor state
   const [nodes, setNodes] = useState<BpmnNode[]>([]);
   const [edges, setEdges] = useState<BpmnEdge[]>([]);
   const [variablesRaw, setVariablesRaw] = useState<ProcessVariable[]>([]);
   const [processId, setProcessId] = useState<string>(`process_${Date.now()}`);
   const [processName, setProcessName] = useState<string>('');
   const [preservedProcess, setPreservedProcess] = useState<Record<string, any>>({});
   const [selectedNodeUids, setSelectedNodeUids] = useState<string[]>([]);
   const [selectedEdgeId, setSelectedEdgeId] = useState<string | null>(null);
   const [isDeployingProcess, setIsDeployingProcess] = useState(false);
   const [isPropertiesPanelVisible, setIsPropertiesPanelVisible] = useState(true);
   const [processView, setProcessView] = useState<AppView>('bpmn');
   const [isNewProcessDialogOpen, setIsNewProcessDialogOpen] = useState(false);
   const [processXmlDraft, setProcessXmlDraft] = useState('');
   const [isProcessXmlDirty, setIsProcessXmlDirty] = useState(false);
   const [processXmlError, setProcessXmlError] = useState<string | null>(null);

   // Form editor state
   const [formLibrary, setFormLibrary] = useState<Map<string, FormDefinition>>(new Map());
   const [selectedFormKey, setSelectedFormKey] = useState<string | null>(null);
   const [currentEditingForm, setCurrentEditingForm] = useState<FormDefinition | null>(null);
   const [isDeployingForm, setIsDeployingForm] = useState(false);

   // Auth state
   const [currentUser, setCurrentUser] = useState<string | null>(null);
   const [permissions, setPermissions] = useState<string[]>([]);
   const [authLoading, setAuthLoading] = useState(true);
   const [isConnectionDialogOpen, setIsConnectionDialogOpen] = useState(false);

   useEffect(() => {
     localStorage.setItem('easyBpmModelerTheme', theme);
     document.documentElement.dataset.modelerTheme = theme;
   }, [theme]);

   const toggleTheme = () => setTheme(current => current === 'dark' ? 'light' : 'dark');

   useEffect(() => {
     const loadSession = async () => {
       if (isDesktop) {
         const session = processService.getSession();
         setCurrentUser(session?.username || 'Desktop');
         setPermissions(['ACCESS_BPM_MODELER']);
         setAuthLoading(false);
         return;
       }

       try {
         const oidcSession = await processService.completeOidcLoginIfPresent();
         const session = oidcSession ?? processService.getSession();
         if (!session) {
           if (await processService.shouldAutoStartOidcLogin()) {
             await processService.startOidcLogin();
           }
           return;
         }

         setCurrentUser(session.username);
         setPermissions(session.permissions);
         const me = await processService.me();
         setPermissions(me.permissions);
       } catch {
         processService.clearSession();
         setCurrentUser(null);
         setPermissions([]);
       } finally {
         setAuthLoading(false);
       }
     };

     void loadSession();
   }, [isDesktop]);

   const parseAgentDefinition = (definition: AgentProcessDefinitionSummary): unknown => {
     if (typeof definition.definitionJson === 'string') {
       try {
         return JSON.parse(definition.definitionJson);
       } catch {
         return {};
       }
     }
     return definition.definitionJson;
   };

   const loadWorkspaceResources = useCallback(async () => {
     if (isDesktop) {
       setWorkspaceResources([]);
       setAvailableCredentials([]);
       setWorkspaceResourceError(null);
       return;
     }
     setIsLoadingWorkspaceResources(true);
     setWorkspaceResourceError(null);
     try {
       const [processesResult, formsResult, agentsResult, credentialsResult, decisionsResult] = await Promise.allSettled([
         processService.listLatestProcesses(),
         formService.listLatest(),
         featureFlags.agenticOrchestration ? processService.listAgentProcesses() : Promise.resolve([]),
         processService.listAvailableCredentials(),
         decisionService.list()
       ]);
      const loadResults = [
        { label: 'processes', result: processesResult },
        { label: 'forms', result: formsResult },
        { label: 'agents', result: agentsResult },
        { label: 'secrets', result: credentialsResult },
        { label: 'decisions', result: decisionsResult }
      ];
      const loadErrors = loadResults
        .filter((item): item is { label: string; result: PromiseRejectedResult } => item.result.status === 'rejected')
        .map(item => {
          if (isAuthRequiredError(item.result.reason)) {
            return `Could not load ${item.label}. Please refresh after signing in again if this keeps happening.`;
          }
          return item.result.reason instanceof Error ? item.result.reason.message : `Could not load ${item.label}.`;
        });

       const processes = processesResult.status === 'fulfilled' ? processesResult.value : [];
       const forms = formsResult.status === 'fulfilled' ? formsResult.value : [];
       const agents = agentsResult.status === 'fulfilled' ? agentsResult.value : [];
       const credentials = credentialsResult.status === 'fulfilled' ? credentialsResult.value : [];

       const processResources: WorkspaceResource[] = processes.map(process => ({
         id: String(process.id),
         kind: 'process',
         name: process.processName || process.key || `Process ${process.id}`,
         key: process.key || String(process.id),
         version: process.version,
         description: process.description
       }));

       const formResources: WorkspaceResource[] = forms.map(form => ({
         id: String(form.id),
         kind: 'form',
         name: form.name || form.formId,
         key: form.formId,
         version: form.version,
         updatedAt: form.createdAt,
         payload: form
       }));

       const agentResources: WorkspaceResource[] = agents.map(agent => ({
         id: String(agent.id),
         kind: 'agent',
         name: agent.processName || agent.key || `Agent ${agent.id}`,
         key: agent.key || String(agent.id),
         version: agent.version,
         updatedAt: agent.createdAt,
         description: agent.description,
         payload: parseAgentDefinition(agent)
       }));

       const decisionResources: WorkspaceResource[] = (decisionsResult.status === 'fulfilled' ? decisionsResult.value : []).map(decision => ({
         id: String(decision.id), kind: 'decision', name: decision.name, key: decision.key,
         version: decision.version, updatedAt: decision.createdAt, payload: decision
       }));
       setWorkspaceResources([...processResources, ...formResources, ...agentResources, ...decisionResources]);
       setAvailableCredentials(credentials);
       if (loadErrors.length > 0) {
         setWorkspaceResourceError(loadErrors.join(' '));
       }
     } catch (error) {
       const message = error instanceof Error ? error.message : 'Could not load workspace resources.';
       setWorkspaceResourceError(message);
     } finally {
       setIsLoadingWorkspaceResources(false);
     }
   }, [isDesktop]);

   useEffect(() => {
     if (!authLoading && currentUser && !isDesktop && (editorMode === 'welcome' || editorMode === 'process-editor')) {
       loadWorkspaceResources();
     }
   }, [authLoading, currentUser, editorMode, isDesktop, loadWorkspaceResources]);

   const deployedFormOptions = useMemo(() => (
     workspaceResources
       .filter(resource => resource.kind === 'form')
       .map(resource => {
         const payload = resource.payload as { schema?: Record<string, unknown> } | undefined;
         return {
           id: resource.id,
           formId: resource.key,
           name: resource.name,
           version: resource.version,
           schema: payload?.schema
         };
       })
   ), [workspaceResources]);

   // Wrapper for setVariables that ALWAYS sanitizes before storing
   const setVariables = (vars: ProcessVariable[] | ((prev: ProcessVariable[]) => ProcessVariable[])) => {
     setVariablesRaw(prev => {
       const newVars = typeof vars === 'function' ? vars(prev) : vars;
       return newVars.map(v => ({
         ...v,
         name: typeof v.name === 'string' ? v.name : '',
         defaultValue: typeof v.defaultValue === 'string' ? v.defaultValue : ''
       }));
     });
   };

   // Always-clean getter for variables
   const variables = useMemo(() =>
     variablesRaw.map(v => ({
       ...v,
       name: typeof v.name === 'string' ? v.name : '',
       defaultValue: typeof v.defaultValue === 'string' ? v.defaultValue : ''
     })),
     [variablesRaw]
   );

  // Validation Logic
  const validationState = useMemo<ValidationSummary>(() => {
    const issues: ValidationIssue[] = [];
    const seenIssueKeys = new Set<string>();
    let issueCounter = 0;

    const addIssue = (severity: 'error' | 'warning', message: string, target?: { nodeUid?: string; edgeId?: string; nodeId?: string }) => {
      const dedupeKey = `${severity}:${message}:${target?.nodeUid || ''}:${target?.edgeId || ''}`;
      if (seenIssueKeys.has(dedupeKey)) return;
      seenIssueKeys.add(dedupeKey);
      issues.push({
        id: `issue_${issueCounter += 1}`,
        severity,
        message,
        nodeUid: target?.nodeUid,
        edgeId: target?.edgeId,
        nodeId: target?.nodeId
      });
    };

    nodes.forEach(node => validateSla(node.data.sla, node.type).forEach(message =>
      addIssue('error', `Node ${node.id}: ${message}`, { nodeUid: node.uid, nodeId: node.id })));
    nodes.forEach(node => {
      if (node.data.extensionAction !== undefined) {
        const errors = node.type === 'api-task' ? validateExtensionAction(node.data, variables) : ['Action metadata is only supported on API tasks.'];
        errors.forEach(message => addIssue('warning', `Deployment blocked — Node ${node.id}: ${message}`, { nodeUid: node.uid, nodeId: node.id }));
      }
    });
    const executableNodes = nodes.filter(node => !VISUAL_NODE_TYPES.includes(node.type));

    if (executableNodes.length === 0) {
      addIssue('error', 'Process must contain at least one node.');
    }

    const nodeIds = executableNodes.map(n => n.id.trim());
    const duplicateNodeIds = nodeIds.filter((id, index) => nodeIds.indexOf(id) !== index);
    Array.from(new Set(duplicateNodeIds)).forEach(duplicateId => {
      executableNodes.filter(node => node.id.trim() === duplicateId).forEach(node => {
        addIssue('error', `Duplicate node ID found: ${duplicateId}`, { nodeUid: node.uid, nodeId: node.id });
      });
    });

    executableNodes.filter(n => n.id.trim() === '').forEach(node => {
       addIssue('error', 'All nodes must have a non-empty element ID.', { nodeUid: node.uid, nodeId: node.id });
     });

      const globalVarNames = variables.map(v => safeString(v.name).trim()).filter(n => n !== '');
      const duplicateGlobalVars = globalVarNames.filter((name, index) => globalVarNames.indexOf(name) !== index);
      if (duplicateGlobalVars.length > 0) {
        addIssue('error', `Duplicate global variables found: ${Array.from(new Set(duplicateGlobalVars)).join(', ')}`);
      }
      if (variables.some(v => safeString(v.name).trim() === '')) {
        addIssue('error', 'Global variables cannot have empty names.');
      }

    const processIdError = validateId(processId);
    if (processIdError) {
      addIssue('error', `Process ID error: ${processIdError}`);
    }

     let hasTaskVarDuplicates = false;
     nodes.forEach(node => {
       // Action authoring drafts can be saved offline; their strict mapping checks run at deploy.
       if (node.data.extensionAction !== undefined) return;
       if (node.data.inputVariables) {
          const names = node.data.inputVariables.map(v => safeString(v.name).trim()).filter(n => n !== '');
          if (new Set(names).size !== names.length) {
            hasTaskVarDuplicates = true;
            addIssue('error', `Task input variables have duplicate names in node ${node.id}.`, { nodeUid: node.uid, nodeId: node.id });
          }
          if (node.data.inputVariables.some(v => safeString(v.name).trim() === '')) {
            addIssue('error', `Task input variables cannot have empty names in node ${node.id}.`, { nodeUid: node.uid, nodeId: node.id });
          }
        }
        if (node.data.outputVariables) {
          const names = node.data.outputVariables.map(v => safeString(v.name).trim()).filter(n => n !== '');
          if (new Set(names).size !== names.length) {
            hasTaskVarDuplicates = true;
            addIssue('error', `Task output variables have duplicate names in node ${node.id}.`, { nodeUid: node.uid, nodeId: node.id });
          }
          if (node.data.outputVariables.some(v => safeString(v.name).trim() === '')) {
            addIssue('error', `Task output variables cannot have empty names in node ${node.id}.`, { nodeUid: node.uid, nodeId: node.id });
          }
       }
     });

    const nodesByUid = new Map<string, BpmnNode>(nodes.map(node => [node.uid, node]));
    const incomingByUid = new Map<string, number>();
    const outgoingByUid = new Map<string, number>();
    const adjacency = new Map<string, string[]>();
    const duplicateEdgeKeys = new Set<string>();
    const seenEdgeKeys = new Set<string>();
    const seenEdgeIds = new Set<string>();

    nodes.forEach(node => {
      incomingByUid.set(node.uid, 0);
      outgoingByUid.set(node.uid, 0);
      adjacency.set(node.uid, []);
    });

    edges.forEach(edge => {
      if (!edge.id.trim()) addIssue('error', 'Sequence flow ID cannot be blank.', { edgeId: edge.id });
      else if (seenEdgeIds.has(edge.id)) addIssue('error', `Duplicate sequence flow ID ${edge.id}.`, { edgeId: edge.id });
      seenEdgeIds.add(edge.id);
      const edgeKey = `${edge.source}->${edge.target}`;
      if (seenEdgeKeys.has(edgeKey)) duplicateEdgeKeys.add(edgeKey);
      seenEdgeKeys.add(edgeKey);

      if (!nodesByUid.has(edge.source)) {
        addIssue('error', `Flow ${edge.id} source node does not exist.`, { edgeId: edge.id });
        return;
      }
      if (!nodesByUid.has(edge.target)) {
        addIssue('error', `Flow ${edge.id} target node does not exist.`, { edgeId: edge.id });
        return;
      }
      const sourceNode = nodesByUid.get(edge.source);
      const targetNode = nodesByUid.get(edge.target);
      const isDocumentationAssociation = sourceNode?.type === 'documentation' || targetNode?.type === 'documentation';
      if (isDocumentationAssociation) {
        return;
      }
      if (sourceNode?.type === 'pool' || targetNode?.type === 'pool') {
        addIssue('error', `Flow ${edge.id} cannot connect to a pool/participant.`, { edgeId: edge.id });
        return;
      }

      outgoingByUid.set(edge.source, (outgoingByUid.get(edge.source) || 0) + 1);
      incomingByUid.set(edge.target, (incomingByUid.get(edge.target) || 0) + 1);
      adjacency.set(edge.source, [...(adjacency.get(edge.source) || []), edge.target]);
    });

    if (duplicateEdgeKeys.size > 0) {
      Array.from(duplicateEdgeKeys).forEach(edgeKey => {
        const [sourceUid, targetUid] = edgeKey.split('->');
        edges.filter(edge => edge.source === sourceUid && edge.target === targetUid).forEach(edge => {
          addIssue('warning', `Duplicate flow found between connected nodes (${edge.id}).`, { edgeId: edge.id });
        });
      });
    }

    const startNodes = executableNodes.filter(node => START_TYPES.includes(node.type));
    const endNodes = executableNodes.filter(node => END_TYPES.includes(node.type));

    if (startNodes.length === 0) addIssue('error', 'Process must have at least one start event.');
    if (endNodes.length === 0) addIssue('error', 'Process must have at least one end event.');

    nodes.forEach(node => {
      const incoming = incomingByUid.get(node.uid) || 0;
      const outgoing = outgoingByUid.get(node.uid) || 0;

      if (VISUAL_NODE_TYPES.includes(node.type)) {
        if (incoming > 0 || outgoing > 0) {
          addIssue('error', `${node.type === 'pool' ? 'Pool' : 'Documentation note'} ${node.id} is visual documentation and cannot have sequence flows.`, { nodeUid: node.uid, nodeId: node.id });
        }
        return;
      }

      if (START_TYPES.includes(node.type)) {
        if (incoming > 0) addIssue('error', `Start node ${node.id} cannot have incoming flows.`, { nodeUid: node.uid, nodeId: node.id });
        if (outgoing < 1) addIssue('error', `Start node ${node.id} must have at least one outgoing flow.`, { nodeUid: node.uid, nodeId: node.id });
      }

      if (END_TYPES.includes(node.type)) {
        if (incoming < 1) addIssue('error', `End node ${node.id} must have at least one incoming flow.`, { nodeUid: node.uid, nodeId: node.id });
        if (outgoing > 0) addIssue('error', `End node ${node.id} cannot have outgoing flows.`, { nodeUid: node.uid, nodeId: node.id });
      }

      if (TASK_TYPES.includes(node.type) || node.type === 'timer-event') {
        if (incoming < 1) addIssue('error', `Task node ${node.id} must have at least one incoming flow.`, { nodeUid: node.uid, nodeId: node.id });
        if (outgoing < 1) addIssue('error', `Task node ${node.id} must have at least one outgoing flow.`, { nodeUid: node.uid, nodeId: node.id });
      }

      if (TASK_TYPES.includes(node.type) && outgoing > 1) {
        addIssue('error', `Task node ${node.id} can have only one outgoing flow. Use a gateway to split the process.`, { nodeUid: node.uid, nodeId: node.id });
      }

      if (node.type === 'business-rule-task') {
        for (const message of decisionMappingErrors(node.data)) addIssue('error', `Business rule task ${node.id}: ${message}`, { nodeUid: node.uid, nodeId: node.id });
      }
      if (node.type === 'timer-event') {
        const timeout = Number(node.data.timeoutSeconds);
        if (!Number.isFinite(timeout) || timeout <= 0) {
          addIssue('error', `Timer event ${node.id} must define timeoutSeconds > 0.`, { nodeUid: node.uid, nodeId: node.id });
        }
      }

      if (node.type === 'user-task') {
        const configuredFormKey = node.data.formId?.trim();
        if (configuredFormKey && !FORM_KEY_PATTERN.test(configuredFormKey)) {
          addIssue('error', `Human task ${node.id} has an invalid form key. Use letters, numbers, hyphens, or underscores, starting with a letter.`, { nodeUid: node.uid, nodeId: node.id });
        }
      }

      if (node.type === 'gateway') {
        if (incoming < 1 || outgoing < 1) {
          addIssue('error', `Exclusive gateway ${node.id} must have at least one incoming and one outgoing flow.`, { nodeUid: node.uid, nodeId: node.id });
        }
        if (outgoing > 1) {
          const outgoingEdges = edges.filter(edge => edge.source === node.uid);
          const hasAnyCondition = outgoingEdges.some(edge => (edge.condition || '').trim() !== '');
          if (!hasAnyCondition) {
            addIssue('warning', `Exclusive gateway ${node.id} has multiple outgoing flows without conditions.`, { nodeUid: node.uid, nodeId: node.id });
          }
        }
      }

      if (node.type === 'parallel-gateway') {
        const isFork = incoming === 1 && outgoing >= 2;
        const isJoin = incoming >= 2 && outgoing === 1;
        if (!isFork && !isJoin) {
          addIssue('error', `Parallel gateway ${node.id} must be either fork (1 in, 2+ out) or join (2+ in, 1 out).`, { nodeUid: node.uid, nodeId: node.id });
        }
        const outgoingEdges = edges.filter(edge => edge.source === node.uid);
        const hasConditionalFlow = outgoingEdges.some(edge => (edge.condition || '').trim() !== '');
        if (hasConditionalFlow) {
          addIssue('warning', `Parallel gateway ${node.id} has conditional flow(s); parallel branches should typically be unconditional.`, { nodeUid: node.uid, nodeId: node.id });
        }
      }

      if (node.type === 'inclusive-gateway') {
        if (incoming < 1 || outgoing < 1) {
          addIssue('error', `Inclusive gateway ${node.id} must have at least one incoming and one outgoing flow.`, { nodeUid: node.uid, nodeId: node.id });
        }
        const outgoingEdges = edges.filter(edge => edge.source === node.uid);
        validateInclusiveGatewayRouting(node.id, node.data.defaultFlowId, outgoingEdges).forEach(issue => {
          addIssue('error', issue.message, { edgeId: issue.flowId, nodeUid: node.uid, nodeId: node.id });
        });
      }

      if (node.type === 'event-based-gateway') {
        const outgoingEdges = edges.filter(edge => edge.source === node.uid);
        if (incoming !== 1 || outgoingEdges.length < 2) addIssue('error', `Event-based gateway ${node.id} requires exactly one incoming and at least two outgoing flows.`, { nodeUid: node.uid, nodeId: node.id });
        if (node.data.defaultFlowId) addIssue('error', `Event-based gateway ${node.id} cannot define a default flow.`, { nodeUid: node.uid, nodeId: node.id });
        const targets = new Set<string>();
        outgoingEdges.forEach(edge => {
          if ((edge.condition || '').trim()) addIssue('error', `Event-based gateway ${node.id} outgoing flows cannot have conditions.`, { edgeId: edge.id, nodeUid: node.uid, nodeId: node.id });
          if (targets.has(edge.target)) addIssue('error', `Event-based gateway ${node.id} cannot target the same catch event twice.`, { edgeId: edge.id, nodeUid: node.uid, nodeId: node.id });
          targets.add(edge.target);
          const target = nodesByUid.get(edge.target) || nodes.find(candidate => candidate.id === edge.target);
          if (!target || !['message-intermediate-catch', 'timer-event'].includes(target.type)) {
            addIssue('error', `Event-based gateway ${node.id} must target message or timer intermediate catch events.`, { edgeId: edge.id, nodeUid: node.uid, nodeId: node.id });
            return;
          }
          if (edges.filter(candidate => candidate.target === target.uid).length !== 1 || edges.filter(candidate => candidate.source === target.uid).length !== 1) {
            addIssue('error', `Event catch ${target.id} must have only this incoming flow and exactly one outgoing flow.`, { edgeId: edge.id, nodeUid: node.uid, nodeId: node.id });
          }
          if (target.type === 'timer-event' && (!Number.isInteger(Number(target.data.timeoutSeconds)) || Number(target.data.timeoutSeconds) <= 0)) {
            addIssue('error', `Timer catch ${target.id} requires timeoutSeconds > 0.`, { nodeUid: target.uid, nodeId: target.id });
          }
          if (target.type === 'message-intermediate-catch' && (!target.data.messageName?.trim() || !target.data.correlationKeys?.split(',')[0]?.trim())) {
            addIssue('error', `Message catch ${target.id} requires a message name and first correlation key.`, { nodeUid: target.uid, nodeId: target.id });
          }
        });
      }

      if (BOUNDARY_TYPES.includes(node.type)) {
        const parent = node.attachedTo
          ? (nodesByUid.get(node.attachedTo) || nodes.find(candidate => candidate.id === node.attachedTo))
          : undefined;
        if (!parent || !TASK_TYPES.includes(parent.type)) {
          addIssue('error', `Boundary event ${node.id} must be attached to a valid task node.`, { nodeUid: node.uid, nodeId: node.id });
        }
        if (incoming > 0) {
          addIssue('error', `Boundary event ${node.id} cannot have incoming flows.`, { nodeUid: node.uid, nodeId: node.id });
        }
        if (outgoing < 1) {
          addIssue('error', `Boundary event ${node.id} must have at least one outgoing flow.`, { nodeUid: node.uid, nodeId: node.id });
        }
        if (node.type === 'timer-boundary') {
          const timeout = Number(node.data.timeoutSeconds);
          if (!Number.isFinite(timeout) || timeout <= 0) {
            addIssue('error', `Timer boundary ${node.id} must define timeoutSeconds > 0.`, { nodeUid: node.uid, nodeId: node.id });
          }
        }
      }
    });

    if (startNodes.length > 0) {
      const queue = [...startNodes.map(node => node.uid)];
      const visited = new Set(queue);
      while (queue.length > 0) {
        const current = queue.shift()!;
        const next = adjacency.get(current) || [];
        next.forEach(target => {
          if (!visited.has(target)) {
            visited.add(target);
            queue.push(target);
          }
        });

        // Boundary branches become reachable when their attached parent task is reachable.
        nodes
          .filter(node => BOUNDARY_TYPES.includes(node.type))
          .forEach(boundaryNode => {
            const parent = boundaryNode.attachedTo
              ? (nodesByUid.get(boundaryNode.attachedTo) || nodes.find(candidate => candidate.id === boundaryNode.attachedTo))
              : undefined;
            if (parent?.uid === current && !visited.has(boundaryNode.uid)) {
              visited.add(boundaryNode.uid);
              queue.push(boundaryNode.uid);
            }
          });
      }

      const unreachable = nodes.filter(node => !visited.has(node.uid) && !BOUNDARY_TYPES.includes(node.type) && !VISUAL_NODE_TYPES.includes(node.type));
      unreachable.forEach(node => {
        addIssue('warning', `Unreachable node detected: ${node.id}`, { nodeUid: node.uid, nodeId: node.id });
      });
    }

    const errors = issues.filter(issue => issue.severity === 'error').map(issue => issue.message);
    const warnings = issues.filter(issue => issue.severity === 'warning').map(issue => issue.message);

    return {
      isValid: errors.length === 0,
      duplicateNodeIds,
      duplicateGlobalVars,
      hasTaskVarDuplicates,
      errors,
      warnings,
      issues
    };
  }, [nodes, variables, processId]);

  const invalidNodeUids = useMemo(
    () => Array.from(new Set(validationState.issues.filter(issue => issue.severity === 'error' && issue.nodeUid).map(issue => issue.nodeUid!))),
    [validationState.issues]
  );

  const warningNodeUids = useMemo(
    () => Array.from(new Set(validationState.issues.filter(issue => issue.severity === 'warning' && issue.nodeUid).map(issue => issue.nodeUid!))),
    [validationState.issues]
  );

  const invalidEdgeIds = useMemo(
    () => Array.from(new Set(validationState.issues.filter(issue => issue.severity === 'error' && issue.edgeId).map(issue => issue.edgeId!))),
    [validationState.issues]
  );

  const warningEdgeIds = useMemo(
    () => Array.from(new Set(validationState.issues.filter(issue => issue.severity === 'warning' && issue.edgeId).map(issue => issue.edgeId!))),
    [validationState.issues]
  );

  const handleFocusValidationIssue = useCallback((issue: ValidationIssue) => {
    if (issue.nodeUid) {
      setSelectedNodeUids([issue.nodeUid]);
      setSelectedEdgeId(null);
      return;
    }
    if (issue.edgeId) {
      setSelectedEdgeId(issue.edgeId);
      setSelectedNodeUids([]);
    }
  }, []);

  const handleDrop = (e: React.DragEvent, canvasPoint?: { x: number; y: number }) => {
    e.preventDefault();
    const type = e.dataTransfer.getData('application/reactflow') as NodeType;
    if (!type) return;

    const rect = (e.currentTarget as HTMLElement).getBoundingClientRect();
    const x = canvasPoint?.x ?? e.clientX - rect.left;
    const y = canvasPoint?.y ?? e.clientY - rect.top;

    let width = 120; 
    let height = 60;
    if (type === 'pool') {
      width = 640; height = 260;
    } else if (type === 'documentation') {
      width = 180; height = 100;
    } else if (['start', 'end', 'gateway', 'parallel-gateway', 'inclusive-gateway', 'event-based-gateway', 'timer-event', 'message-start', 'message-intermediate-throw', 'error-boundary', 'message-boundary', 'timer-boundary'].includes(type)) {
      width = 40; height = 40;
    } else {
      width = 120; height = 60;
    }
    if (type === 'error-boundary' || type === 'message-boundary' || type === 'timer-boundary') {
      width = 30; height = 30;
    }

    const initialId = generateId(type);
    let attachedTo: string | undefined = undefined;
    let finalPosition = { x: snapToGrid(x - width/2), y: snapToGrid(y - height/2) };

    if (type === 'error-boundary' || type === 'message-boundary' || type === 'timer-boundary') {
      const parent = nodes.find(n => 
        (n.type === 'user-task' || n.type === 'service-task' || n.type === 'api-task' || n.type === 'code-task' || n.type === 'ai-task' || n.type === 'agent-process-call' || n.type === 'call-activity') &&
        x > n.position.x && x < n.position.x + n.width &&
        y > n.position.y && y < n.position.y + n.height
      );
      if (!parent) return; // Cannot be alone
      attachedTo = parent.uid;
      // Snap to bottom right by default on drop
      finalPosition = { 
        x: parent.position.x + parent.width - width/2, 
        y: parent.position.y + parent.height - height/2 
      };
    }

    const newNode: BpmnNode = {
      uid: Math.random().toString(36).substr(2, 12), // Truly unique internal ID
      id: initialId,
      type,
      position: finalPosition,
      width,
      height,
      attachedTo,
      data: {
        label: type === 'pool' ? 'Participant' : type === 'documentation' ? 'Documentation' : `New ${type.replace('-', ' ')}`,
        description: type === 'documentation' ? 'Add notes, requirements, or context for this area of the process.' : undefined,
        inputVariables: [],
        outputVariables: [],
      }
    };
    if (type === 'agent-process-call') {
      newNode.data.agentWaitForCompletion = true;
      newNode.data.agentTimeoutValue = 5;
      newNode.data.agentTimeoutUnit = 'MINUTES';
    }
    setNodes(nds => [...nds, newNode]);
    setSelectedNodeUids([newNode.uid]);
    setSelectedEdgeId(null);
  };

  const buildExportObject = () => {
    const typeMapping: Partial<Record<NodeType, string>> = {
      'start': 'StartEvent', 
      'end': 'EndEvent', 
      'user-task': 'HumanTask',
      'service-task': 'ServiceTask',
      'business-rule-task': 'BusinessRuleTask',
      'api-task': 'APITask',
      'ai-task': 'AiTask',
      'agent-process-call': 'AgentProcessCall',
      'code-task': 'CodeTask',
      'call-activity': 'CallActivity',
      'gateway': 'ExclusiveGateway', 
      'parallel-gateway': 'ParallelGateway',
      'inclusive-gateway': 'InclusiveGateway',
      'event-based-gateway': 'EventBasedGateway',
      'timer-event': 'TimerEvent',
      'message-start': 'MessageStartEvent',
      'message-intermediate-catch': 'MessageIntermediateCatchEvent',
      'message-intermediate-throw': 'MessageIntermediateThrowEvent',
      'error-boundary': 'ErrorBoundaryEvent',
      'message-boundary': 'MessageBoundaryEvent',
      'timer-boundary': 'TimerEvent',
      'pool': 'Participant'
    };

    const executableExportNodes = nodes.filter(node => !VISUAL_NODE_TYPES.includes(node.type));
    const executableNodeUids = new Set(executableExportNodes.map(node => node.uid));

    const nodesData = executableExportNodes.map(node => {
      const nextIds = edges
        .filter(e => e.source === node.uid && executableNodeUids.has(e.target))
        .map(e => executableExportNodes.find(n => n.uid === e.target)?.id)
        .filter(Boolean);

      const base: any = {
        ...node.data.preservedDefinition,
        id: node.id,
        name: node.data.label,
        type: typeMapping[node.type] || node.type,
        position: node.position,
        width: node.width,
        height: node.height,
        next: nextIds
      };
      // Explicitly override preserved metadata so confirmed detach cannot reintroduce it.
      base.extensionAction = node.data.extensionAction;

       if (node.type === 'user-task') {
         base.config = {
           ...node.data.preservedConfig,
           sla: node.data.sla,
           formId: node.data.formId,
           assignee: node.data.assignee,
            candidateGroups: node.data.candidateGroups,
           inputs: (node.data.inputVariables || []).map(v => ({
              targetName: String(v.name || ''),
              type: v.type,
              source: v.mappingType,
              value: v.value
           })),
           outputs: (node.data.outputVariables || []).map(v => ({
              target: 'variable',
              sourceName: String(v.name || ''),
              type: v.type,
              value: v.value
           }))
         };
       }

       if (node.type === 'api-task') {
         base.properties = apiTaskProperties(node.data);
      }

       if (node.type === 'service-task') {
         // The generic assignment editor does not understand trusted JVM runtime config.
         // Preserve it verbatim rather than replacing it with legacy mapping arrays.
         base.config = Object.prototype.hasOwnProperty.call(node.data.preservedConfig || {}, 'extensionInvocation')
           ? node.data.preservedConfig
           : {
           inputs: (node.data.inputVariables || []).map(v => ({
              targetName: String(v.name || ''),
              type: v.type,
              source: v.mappingType,
              value: v.value
           })),
           outputs: (node.data.outputVariables || []).map(v => ({
              target: 'variable',
              sourceName: safeString(v.name),
              type: v.type,
              value: v.value
           }))
         };
       }

       if (node.type === 'ai-task') {
         base.properties = {
           providerId: node.data.aiProviderId || 'openai',
           modelName: node.data.aiModelName || 'gpt-3.5-turbo',
           credentialId: node.data.aiCredentialId || undefined,
           credentialRef: node.data.aiCredentialRefName || undefined,
           endpoint: node.data.aiEndpoint || undefined,
           promptTemplate: node.data.aiPromptTemplate || '',
           systemPrompt: node.data.aiSystemPrompt || undefined,
           userPrompt: node.data.aiUserPrompt || undefined,
           outputVariable: node.data.aiOutputVariable || '',
           tuningParams: node.data.aiTuningParams || {
             temperature: 0.7,
             topP: 1.0,
             maxTokens: 2000,
             frequencyPenalty: 0,
             presencePenalty: 0,
             retryCount: 0,
             backoffMultiplier: 2.0,
             initialDelayMs: 1000
           }
         };
       }

       if (node.type === 'business-rule-task') {
         base.config = { ...node.data.preservedConfig, decisionKey: node.data.decisionKey || '',
           ...(node.data.decisionVersion ? { decisionVersion: node.data.decisionVersion } : {}),
           inputs: node.data.decisionInputs || [], outputs: node.data.decisionOutputs || [] };
         if (!node.data.decisionVersion) delete base.config.decisionVersion;
       }
       if (node.type === 'call-activity') {
         base.config = {
           processKey: node.data.callActivityProcessKey || '',
           propagateAllVariables: node.data.propagateAllVariables || false,
           inputs: (node.data.inputVariables || []).map(v => ({
              targetName: String(v.name || ''),
              type: v.type,
              source: v.mappingType,
              value: v.value
           })),
           outputs: (node.data.outputVariables || []).map(v => ({
              source: v.mappingType,
              sourceValue: String(v.name || ''),
              type: v.type,
              targetVariable: v.value
           }))
         };
       }

       if (node.type === 'agent-process-call') {
         base.config = {
           agentProcessKey: node.data.agentProcessKey || '',
           goalOverride: node.data.agentGoalOverride || '',
           waitForCompletion: node.data.agentWaitForCompletion !== false,
           timeoutValue: node.data.agentTimeoutValue ?? null,
           timeoutUnit: node.data.agentTimeoutUnit || 'MINUTES',
           inputs: (node.data.inputVariables || []).map(v => ({
              targetName: String(v.name || ''),
              type: v.type,
              source: v.mappingType,
              value: v.value
           })),
           outputs: (node.data.outputVariables || []).map(v => ({
              source: v.mappingType,
              sourceValue: String(v.name || ''),
              type: v.type,
              targetVariable: v.value
           }))
         };
       }

       if (node.type === 'code-task') {
         base.properties = {
           inputs: (node.data.inputVariables || []).map(v => ({
              targetName: String(v.name || ''),
              type: v.type,
              source: v.mappingType,
              value: v.value
           })),
           outputs: (node.data.outputVariables || []).map(v => ({
              source: v.mappingType,
              sourceValue: String(v.name || ''),
              type: v.type,
              targetVariable: v.value
           }))
         };
       }

      if (node.type === 'timer-event') {
        base.properties = {
          timeoutSeconds: node.data.timeoutSeconds ?? null
        };
      }
      if (node.type === 'inclusive-gateway') base.defaultFlowId = node.data.defaultFlowId || undefined;
      if (node.type === 'event-based-gateway') { base.eventGatewayType = 'Exclusive'; base.instantiate = false; }

       if (['message-start', 'message-intermediate-catch', 'message-intermediate-throw'].includes(node.type)) {
         const isCatch = ['message-start', 'message-intermediate-catch'].includes(node.type);
         base.message = {
           name: node.data.messageName,
           correlationKeys: node.data.correlationKeys ? node.data.correlationKeys.split(',').map(k => k.trim()) : [],
           timeoutSeconds: node.data.timeoutSeconds ?? null,
           payload: isCatch
             ? (node.data.outputVariables || []).map(v => ({
                 source: v.mappingType,
                 sourceValue: String(v.name || ''),
                 type: v.type,
                 targetVariable: v.value
               }))
             : (node.data.inputVariables || []).map(v => ({
                 targetName: String(v.name || ''),
                 type: v.type,
                 source: v.mappingType,
                 value: v.value
               }))
         };

        // Backward-compatible shape used by backend MessageEvent handler
        if (isCatch) {
          base.properties = {
            messageName: node.data.messageName,
            correlationKey: node.data.correlationKeys || '',
            timeoutSeconds: node.data.timeoutSeconds ?? null
          };
        }
      }

      if (node.type === 'error-boundary') {
        base.config = {
          errorCode: node.data.errorCode,
          exceptionVariable: node.data.exceptionVariable || undefined
        };
        base.attachedTo = node.attachedTo
          ? (nodes.find(candidate => candidate.uid === node.attachedTo)?.id || node.attachedTo)
          : undefined;
      }

       if (node.type === 'message-boundary') {
         base.message = {
           name: node.data.messageName,
           correlationKeys: node.data.correlationKeys ? node.data.correlationKeys.split(',').map(k => k.trim()) : [],
           payload: (node.data.outputVariables || []).map(v => ({
             source: v.mappingType,
             sourceValue: String(v.name || ''),
             type: v.type,
             targetVariable: v.value
           }))
         };
         base.attachedTo = node.attachedTo
           ? (nodes.find(candidate => candidate.uid === node.attachedTo)?.id || node.attachedTo)
           : undefined;
       }

      if (node.type === 'timer-boundary') {
        base.properties = {
          timeoutSeconds: node.data.timeoutSeconds ?? null,
          interrupting: node.data.interrupting !== false
        };
        base.attachedTo = node.attachedTo
          ? (nodes.find(candidate => candidate.uid === node.attachedTo)?.id || node.attachedTo)
          : undefined;
      }
      return base;
    });

    return {
      ...preservedProcess,
      processId: processId,
      processName: processName,
      metadata: {
        ...preservedProcess.metadata,
        exportedAt: new Date().toISOString(),
         version: "1.0"
       },
       variables: variables.map(v => ({
         name: safeString(v.name),
         type: v.type,
         initialValue: v.defaultValue
       })),
       nodes: nodesData,
      flows: edges
      .filter(e => executableNodeUids.has(e.source) && executableNodeUids.has(e.target))
      .map(e => ({
        id: e.id,
        from: executableExportNodes.find(n => n.uid === e.source)?.id, 
        to: executableExportNodes.find(n => n.uid === e.target)?.id, 
        condition: e.condition || null,
        waypoints: e.waypoints && e.waypoints.length > 0 ? e.waypoints : undefined
      }))
    };
  };

  const currentProcessXml = useMemo(
    () => processDefinitionToBpmnXml(buildExportObject()),
    [nodes, edges, variables, processId, processName, preservedProcess]
  );

  useEffect(() => {
    if (processView === 'xml' && !isProcessXmlDirty) {
      setProcessXmlDraft(currentProcessXml);
      setProcessXmlError(null);
    }
  }, [currentProcessXml, isProcessXmlDirty, processView]);

  const handleProcessViewChange = (view: AppView) => {
    if (view === 'xml') {
      setProcessXmlDraft(currentProcessXml);
      setIsProcessXmlDirty(false);
      setProcessXmlError(null);
    }
    setProcessView(view);
  };

  const handleApplyProcessXml = () => {
    try {
      if (!isBpmnXml(processXmlDraft)) {
        throw new Error('Enter valid BPMN XML before applying changes.');
      }

      handleImport(bpmnXmlToProcessDefinition(processXmlDraft));
      setIsProcessXmlDirty(false);
      setProcessXmlError(null);
      toast.success('XML applied to the process model.');
    } catch (error) {
      const message = error instanceof Error ? error.message : 'Could not apply XML changes.';
      setProcessXmlError(message);
      toast.error(message);
    }
  };

  const downloadCurrentProcessXml = async () => {
    await saveTextFile(
      currentProcessXml,
      `${processId || 'process'}.bpmn`,
      [{ name: 'BPMN XML', extensions: ['bpmn', 'xml'] }]
    );
  };

  const handleExport = () => {
    if (!validationState.isValid) {
      toast.error(validationState.errors[0] || 'Validation failed. Resolve BPM issues before export.');
      return;
    }

    void downloadCurrentProcessXml();
  };

  const handleDeployProcess = async () => {
    if (!validationState.isValid) {
      toast.error(validationState.errors[0] || 'Validation failed. Resolve BPM issues before deploy.');
      return;
    }
    if (isDeployingProcess) return;
    if (isDesktop && !processService.getSession()?.token) {
      setIsConnectionDialogOpen(true);
      toast.info('Connect to an Easy BPM backend before deploying.');
      return;
    }

    setIsDeployingProcess(true);
    try {
      await verifyExtensionDeployment(nodes, variables);
      await processService.deployProcess(currentProcessXml);
      toast.success('Process deployed successfully.');
    } catch (error) {
      if (isAuthRequiredError(error)) {
        toast.error(error.message);
        return;
      }
      const message = error instanceof Error ? error.message : 'Unexpected deploy error';
      toast.error(message);
    } finally {
      setIsDeployingProcess(false);
    }
  };

  // Navigation handlers
  const handleCreateProcess = () => {
    // Reset process editor state
    setPreservedProcess({});
    setNodes([]);
    setEdges([]);
    setVariablesRaw([]);
    setProcessId(`process_${Date.now()}`);
    setProcessName('');
    setSelectedNodeUids([]);
    setSelectedEdgeId(null);
    setProcessView('bpmn');
    setEditorMode('process-editor');
  };

  const handleCreateForm = () => {
    // Form modeler will initialize its own state
    setSelectedFormKey(null);
    setEditorMode('form-editor');
  };

  const handleCreateAgentProcess = () => {
    setInitialAgentDefinition(undefined);
    setEditorMode('agent-process-editor');
  };

  const resetProcessDefinition = () => {
    setPreservedProcess({});
    setNodes([]);
    setEdges([]);
    setVariables([]);
    setProcessId(`process_${Date.now()}`);
    setProcessName('');
    setSelectedNodeUids([]);
    setSelectedEdgeId(null);
    setProcessView('bpmn');
  };

  const handleNewProcessDefinition = () => {
    setIsNewProcessDialogOpen(true);
  };

  const handleSaveFileAndCreateProcess = () => {
    void downloadCurrentProcessXml();
    resetProcessDefinition();
    setIsNewProcessDialogOpen(false);
    toast.success('Process file saved.');
  };

  const handleDiscardAndCreateProcess = () => {
    resetProcessDefinition();
    setIsNewProcessDialogOpen(false);
  };

  const handleBackToWelcome = () => {
    setEditorMode('welcome');
    setCurrentEditingForm(null);
    setInitialAgentDefinition(undefined);
  };

  const handleImport = (data: any) => {
    if (typeof data === 'string' && isBpmnXml(data)) {
      handleImport(bpmnXmlToProcessDefinition(data));
      return;
    }
    if (!data || !data.nodes) return;

    const reverseTypeMapping: Record<string, NodeType> = {
      'StartEvent': 'start',
      'EndEvent': 'end',
      'HumanTask': 'user-task',
      'UserTask': 'user-task',
      'ServiceTask': 'service-task',
      'BusinessRuleTask': 'business-rule-task',
      'APITask': 'api-task',
      'AgentProcessCall': 'agent-process-call',
      'ExclusiveGateway': 'gateway',
      'ParallelGateway': 'parallel-gateway',
      'InclusiveGateway': 'inclusive-gateway',
      'EventBasedGateway': 'event-based-gateway',
      'TimerEvent': 'timer-event',
      'MessageStartEvent': 'message-start',
      'MessageIntermediateCatchEvent': 'message-intermediate-catch',
      'MessageIntermediateThrowEvent': 'message-intermediate-throw',
      'ErrorBoundaryEvent': 'error-boundary',
      'MessageBoundaryEvent': 'message-boundary',
      'Participant': 'pool',
      'Pool': 'pool'
    };

     // 1. Import Variables
     const importedVariables: ProcessVariable[] = (data.variables || []).map((v: any) => ({
       id: Math.random().toString(36).substr(2, 9),
       name: String(v.name || ''),
       type: v.type,
       defaultValue: v.initialValue
     }));

    // 2. Import Nodes
    const idToUidMap = new Map<string, string>();
    const importedNodes: BpmnNode[] = data.nodes.map((node: any) => {
      const uid = Math.random().toString(36).substr(2, 12);
      idToUidMap.set(node.id, uid);

      let width = 140; 
      let height = 80;
      let type = reverseTypeMapping[node.type] || node.type as NodeType;
      if (type === 'timer-event' && node.attachedTo) {
        type = 'timer-boundary';
      }
      if (type === 'pool') {
        width = Number(node.width) || 640;
        height = Number(node.height) || 260;
      } else if (['start', 'end', 'gateway', 'parallel-gateway', 'inclusive-gateway', 'event-based-gateway', 'timer-event'].includes(type)) {
        width = 40; height = 40;
      } else {
        width = 120; height = 60;
      }
      if (type === 'timer-boundary') {
        width = 30; height = 30;
      }

      const newNode: BpmnNode = {
        uid,
        id: node.id,
        type,
        position: node.position || { x: 100, y: 100 },
        width,
        height,
        data: {
          label: node.name || node.id,
          defaultFlowId: node.defaultFlowId || undefined,
          preservedDefinition: node,
          extensionAction: node.extensionAction,
          inputVariables: [],
          outputVariables: [],
        }
      };

       if (node.config) {
         newNode.data.preservedConfig = node.config;
         newNode.data.sla = node.config.sla;
       }
       if (type === 'business-rule-task' && node.config) {
         newNode.data.decisionKey = node.config.decisionKey || '';
         newNode.data.decisionVersion = node.config.decisionVersion;
         newNode.data.decisionInputs = node.config.inputs || [];
         newNode.data.decisionOutputs = node.config.outputs || [];
       }
       if (type === 'user-task' && node.config) {
         newNode.data.formId = node.config.formId;
         newNode.data.assignee = node.config.assignee;
          newNode.data.candidateGroups = node.config.candidateGroups;
         newNode.data.inputVariables = (node.config.inputs || []).map((i: any) => ({
           id: Math.random().toString(36).substr(2, 9),
           name: String(i.targetName || ''),
           type: i.type,
           mappingType: i.source,
           value: i.value
         }));
         newNode.data.outputVariables = (node.config.outputs || []).map((o: any) => ({
           id: Math.random().toString(36).substr(2, 9),
           name: String(o.sourceName || ''),
           type: o.type,
           mappingType: 'variable',
           value: o.value
         }));
       }

      if (type === 'api-task' && (node.properties || node.service)) {
        Object.assign(newNode.data, restoreApiTaskData(node));
      }

       if (type === 'service-task' && node.config && !Object.prototype.hasOwnProperty.call(node.config, 'extensionInvocation')) {
         if (node.config.inputs) {
           newNode.data.inputVariables = (node.config.inputs || []).map((i: any) => ({
             id: Math.random().toString(36).substr(2, 9),
             name: String(i.targetName || ''),
             type: i.type,
             mappingType: i.source,
             value: i.value
           }));
         }
         if (node.config.outputs) {
           newNode.data.outputVariables = (node.config.outputs || []).map((o: any) => ({
             id: Math.random().toString(36).substr(2, 9),
             name: String(o.sourceValue || o.sourceName || ''),
             type: o.type,
             mappingType: 'variable',
             value: o.targetVariable || o.value
           }));
         }
       }

       if (type === 'agent-process-call' && node.config) {
         newNode.data.agentProcessKey = node.config.agentProcessKey || node.config.processKey || '';
         newNode.data.agentGoalOverride = node.config.goalOverride || '';
         newNode.data.agentWaitForCompletion = node.config.waitForCompletion !== false;
         newNode.data.agentTimeoutValue = node.config.timeoutValue ?? node.config.timeoutDays ?? null;
         newNode.data.agentTimeoutUnit = node.config.timeoutUnit || (node.config.timeoutDays != null ? 'DAYS' : 'MINUTES');
         if (node.config.inputs) {
           newNode.data.inputVariables = (node.config.inputs || []).map((i: any) => ({
             id: Math.random().toString(36).substr(2, 9),
             name: String(i.targetName || ''),
             type: i.type,
             mappingType: i.source,
             value: i.value
           }));
         }
         if (node.config.outputs) {
           newNode.data.outputVariables = (node.config.outputs || []).map((o: any) => ({
             id: Math.random().toString(36).substr(2, 9),
             name: String(o.sourceValue || o.sourceName || ''),
             type: o.type,
             mappingType: 'variable',
             value: o.targetVariable || o.value
           }));
         }
       }

      if (type === 'timer-event') {
        if (node.properties?.timeoutSeconds !== undefined && node.properties?.timeoutSeconds !== null) {
          newNode.data.timeoutSeconds = Number(node.properties.timeoutSeconds);
        }
      }

      if (['message-start', 'message-intermediate-catch', 'message-intermediate-throw'].includes(type) && node.message) {
        newNode.data.messageName = node.message.name;
        newNode.data.correlationKeys = Array.isArray(node.message.correlationKeys) ? node.message.correlationKeys.join(', ') : node.message.correlationKeys;
        if (node.message.timeoutSeconds !== undefined && node.message.timeoutSeconds !== null) {
          newNode.data.timeoutSeconds = Number(node.message.timeoutSeconds);
        } else if (node.properties?.timeoutSeconds !== undefined && node.properties?.timeoutSeconds !== null) {
          newNode.data.timeoutSeconds = Number(node.properties.timeoutSeconds);
        }
        
         const isCatch = ['message-start', 'message-intermediate-catch'].includes(type);
         if (node.message.payload) {
           if (isCatch) {
             newNode.data.outputVariables = (node.message.payload || []).map((o: any) => ({
               id: Math.random().toString(36).substr(2, 9),
               name: String(o.sourceValue || o.sourceName || ''),
               type: o.type,
               mappingType: 'variable',
               value: o.targetVariable || o.value
             }));
           } else {
             newNode.data.inputVariables = (node.message.payload || []).map((i: any) => ({
               id: Math.random().toString(36).substr(2, 9),
               name: String(i.targetName || ''),
               type: i.type,
               mappingType: i.source,
               value: i.value
             }));
           }
         }
      }

      if (type === 'error-boundary' && node.error) {
        newNode.data.errorCode = node.error.code;
        newNode.attachedTo = idToUidMap.get(node.attachedTo) || node.attachedTo;
      }

       if (type === 'message-boundary' && node.message) {
         newNode.data.messageName = node.message.name;
         newNode.data.correlationKeys = Array.isArray(node.message.correlationKeys) ? node.message.correlationKeys.join(', ') : node.message.correlationKeys;
         newNode.attachedTo = idToUidMap.get(node.attachedTo) || node.attachedTo;
         if (node.message.payload) {
           newNode.data.outputVariables = (node.message.payload || []).map((o: any) => ({
             id: Math.random().toString(36).substr(2, 9),
             name: String(o.sourceName || ''),
             type: o.type,
             mappingType: 'variable',
             value: o.value
           }));
         }
       }

      if (type === 'timer-boundary') {
        if (node.properties?.timeoutSeconds !== undefined && node.properties?.timeoutSeconds !== null) {
          newNode.data.timeoutSeconds = Number(node.properties.timeoutSeconds);
        }
        newNode.data.interrupting = node.properties?.interrupting !== false;
        newNode.attachedTo = idToUidMap.get(node.attachedTo) || node.attachedTo;
      }

      return newNode;
    });

    // 3. Import Edges (Flows)
    const importedEdges: BpmnEdge[] = (data.flows || []).map((flow: any) => ({
      id: flow.id || `edge_${Math.random().toString(36).substr(2, 9)}`,
      source: idToUidMap.get(flow.from) || '',
      target: idToUidMap.get(flow.to) || '',
      condition: flow.condition,
      waypoints: Array.isArray(flow.waypoints)
        ? flow.waypoints
            .map((point: any) => ({ x: Number(point.x), y: Number(point.y) }))
            .filter((point: Position) => Number.isFinite(point.x) && Number.isFinite(point.y))
        : undefined
    })).filter((e: BpmnEdge) => e.source && e.target);

    // Update State
    setProcessId(data.processId || `process_${Date.now()}`);
    setPreservedProcess(data);
    setProcessName(data.processName || data.name || '');
    setVariables(importedVariables);
    setNodes(importedNodes);
    setEdges(importedEdges);
    setSelectedNodeUids([]);
    setSelectedEdgeId(null);
  };

  const handleLoadProcessTemplate = (definition: ProcessTemplateDefinition) => {
    handleImport(definition);
    setProcessView('bpmn');
    setEditorMode('process-editor');
    toast.success(`${definition.processName} template loaded.`);
  };

  const handleUpdateNode = (uid: string, data: Partial<BpmnNode['data']>) => setNodes(nds => nds.map(n => n.uid === uid ? { ...n, data: { ...n.data, ...data } } : n));
  const handleUpdateNodeFrame = (uid: string, frame: Partial<Pick<BpmnNode, 'width' | 'height'>>) => setNodes(nds => nds.map(n => n.uid === uid ? { ...n, ...frame } : n));
  
  const handleUpdateNodeId = (uid: string, newId: string) => {
    if (!newId.trim()) return;
    setNodes(nds => nds.map(n => n.uid === uid ? { ...n, id: newId } : n));
  };

  const handleUpdateEdge = (id: string, data: Partial<BpmnEdge>) => setEdges(eds => eds.map(e => e.id === id ? { ...e, ...data } : e));
  
  const handleDeleteNodes = useCallback((uids: string[]) => {
    setNodes(nds => nds.filter(n => !uids.includes(n.uid)));
    setEdges(eds => eds.filter(e => !uids.includes(e.source) && !uids.includes(e.target)));
  }, []);

  // Form library management methods
  const handleAddForm = useCallback((form: FormDefinition) => {
    const formKey = form.formKey || form.id;
    setFormLibrary(lib => new Map(lib).set(formKey, { ...form, formKey }));
    setSelectedFormKey(formKey);
    toast.success(`Form "${form.name || formKey}" added to library`);
  }, []);

  const handleFormChange = useCallback((form: FormDefinition) => {
    const formKey = form.formKey || form.id;
    // Update form library in real-time as user edits
    setFormLibrary(lib => new Map(lib).set(formKey, { ...form, formKey }));
    // Also track the current form being edited
    setCurrentEditingForm({ ...form, formKey });
  }, []);

  const handleRemoveForm = useCallback((formKey: string) => {
    setFormLibrary(lib => {
      const newLib = new Map(lib);
      newLib.delete(formKey);
      return newLib;
    });
    if (selectedFormKey === formKey) {
      setSelectedFormKey(null);
    }
  }, [selectedFormKey]);

  const handleSelectForm = useCallback((form: FormDefinition) => {
    setSelectedFormKey(form.formKey || form.id);
  }, []);

  const handleOpenWorkspaceResource = async (resource: WorkspaceResource) => {
    try {
      if (resource.kind === 'decision') {
        const definition = resource.payload as DecisionDefinition | undefined;
        if (!definition?.dmnXml) throw new Error('The selected decision has no stored definition.');
        setInitialDecisionDefinition(definition);
        setEditorMode('decision-editor');
        return;
      }
      if (resource.kind === 'process') {
        const definition = await processService.getProcessDefinition(Number(resource.id));
        const source = definition.definitionXml || definition.definitionJson || '';
        if (!source) {
          toast.error('The selected process has no stored definition.');
          return;
        }

        if (typeof source === 'string' && isBpmnXml(source)) {
          handleImport(source);
        } else {
          handleImport(typeof source === 'string' ? JSON.parse(source) : source);
        }
        setEditorMode('process-editor');
        return;
      }

      if (resource.kind === 'form') {
        const backendForm = resource.payload || await formService.getById(Number(resource.id));
        const result = importForm(backendForm as any);
        if (!result.success || !result.form) {
          toast.error(result.error || 'Could not open selected form.');
          return;
        }
        const formKey = result.form.formKey || result.form.id;
        setFormLibrary(lib => new Map(lib).set(formKey, { ...result.form!, formKey }));
        setSelectedFormKey(formKey);
        setCurrentEditingForm({ ...result.form, formKey });
        setEditorMode('form-editor');
        return;
      }

      if (resource.kind === 'agent') {
        setInitialAgentDefinition(resource.payload || {});
        setEditorMode('agent-process-editor');
      }
    } catch (error) {
      toast.error(error instanceof Error ? error.message : 'Could not open selected resource.');
    }
  };

  const handleExportForm = () => {
    const formToExport = currentEditingForm;
    if (!formToExport) {
      toast.error('No form to export');
      return;
    }
    void saveTextFile(
      JSON.stringify({ version: '1.0.0', exportedAt: new Date().toISOString(), form: formToExport }, null, 2),
      `form-${formToExport.formKey || formToExport.id}.json`,
      [{ name: 'JSON', extensions: ['json'] }]
    );
    toast.success('Form exported successfully');
  };

  const handleImportForm = (data: any) => {
    const result = importForm(data);
    if (!result.success || !result.form) {
      toast.error(result.error || 'Failed to import form');
      return;
    }
    handleAddForm(result.form);
  };

  const handleDeployForm = async () => {
    const formToDeploy = currentEditingForm;
    if (!formToDeploy) {
      toast.error('No form to deploy');
      return;
    }
    if (isDesktop && !processService.getSession()?.token) {
      setIsConnectionDialogOpen(true);
      toast.info('Connect to an Easy BPM backend before deploying.');
      return;
    }
    setIsDeployingForm(true);
    try {
      const schema = generateJsonSchema(formToDeploy);
      const response = await fetchWithAuth(`${getModelerApiBaseUrl()}/forms`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(schema)
      });

      if (response.ok) {
        toast.success(`Form "${formToDeploy.name}" deployed successfully`);
      } else {
        const errorData = await response.json().catch(() => ({}));
        toast.error(`Deployment failed: ${errorData.message || response.statusText}`);
      }
    } catch (error) {
      const message = error instanceof Error ? error.message : 'Unexpected deploy error';
      toast.error(message);
    } finally {
      setIsDeployingForm(false);
    }
  };

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (['INPUT', 'TEXTAREA', 'SELECT'].includes((e.target as HTMLElement).tagName)) return;
      if ((e.key === 'Delete' || e.key === 'Backspace') && selectedNodeUids.length > 0) {
        handleDeleteNodes(selectedNodeUids);
        setSelectedNodeUids([]);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [selectedNodeUids, handleDeleteNodes]);

  const handleLogout = () => {
    if (isDesktop) {
      setIsConnectionDialogOpen(true);
      return;
    }
    const logoutUrl = processService.buildLogoutUrl();
    if (logoutUrl) processService.markOidcAutoLoginSuppressed();
    processService.clearSession();
    setCurrentUser(null);
    setPermissions([]);
    if (logoutUrl) window.location.assign(logoutUrl);
  };

  const connectionDialog = isDesktop && isConnectionDialogOpen ? (
    <BackendConnectionDialog
      theme={theme}
      onClose={() => setIsConnectionDialogOpen(false)}
      onConnected={(username, perms) => {
        setCurrentUser(username || 'Desktop');
        setPermissions(perms.length > 0 ? perms : ['ACCESS_BPM_MODELER']);
        setIsConnectionDialogOpen(false);
        if (!isDesktop) loadWorkspaceResources();
      }}
    />
  ) : null;

  if (authLoading) {
    return <div className="min-h-screen flex items-center justify-center text-slate-600">Loading session...</div>;
  }

  if (!currentUser) {
    return <ModelerLoginView onLogin={(username, perms) => {
      setCurrentUser(username);
      setPermissions(perms);
    }} theme={theme} onToggleTheme={toggleTheme} />;
  }

  if (!permissions.includes('ACCESS_BPM_MODELER')) {
    return (
      <div className="min-h-screen flex items-center justify-center bg-slate-100">
        <div className="bg-white border border-slate-200 rounded-xl p-6 text-center">
          <h2 className="text-lg font-semibold text-slate-800">Access denied</h2>
          <p className="text-slate-500 mt-1">Your account does not have BPM Modeler access.</p>
          <button onClick={handleLogout} className="mt-4 px-4 py-2 bg-slate-900 text-white rounded-lg">Sign out</button>
        </div>
      </div>
    );
  }

  // Render based on editor mode
  if (editorMode === 'decision-editor') {
    return <>{connectionDialog}<DecisionModeler initialDefinition={initialDecisionDefinition} theme={theme} onToggleTheme={toggleTheme} onBack={handleBackToWelcome} onConnect={() => setIsConnectionDialogOpen(true)} /></>;
  }
  if (editorMode === 'welcome') {
    return (
      <div className="h-screen overflow-hidden">
        <Toaster position="top-right" richColors />
        {connectionDialog}
        <WelcomeScreen
          onCreateProcess={handleCreateProcess}
          onCreateForm={handleCreateForm}
          onCreateDecision={() => { setInitialDecisionDefinition(undefined); setEditorMode('decision-editor'); }}
          onLoadProcessTemplate={handleLoadProcessTemplate}
          onCreateAgentProcess={handleCreateAgentProcess}
          isAgenticOrchestrationEnabled={featureFlags.agenticOrchestration}
          workspaceResources={workspaceResources}
          isLoadingResources={isLoadingWorkspaceResources}
          resourceLoadError={workspaceResourceError}
          onRefreshResources={loadWorkspaceResources}
          onOpenResource={handleOpenWorkspaceResource}
          showDeployedResources={!isDesktop}
          currentUser={currentUser}
          onLogout={handleLogout}
          theme={theme}
          onToggleTheme={toggleTheme}
        />
      </div>
    );
  }

  if (editorMode === 'process-editor') {
    return (
      <div className="process-modeler flex flex-col h-screen" data-theme={theme}>
        <Toaster position="top-right" richColors />
        {connectionDialog}
        
        {/* Process Editor Navbar */}
        <ModelerNavbar
          title={processName || 'New Process'}
          subtitle={processId}
          resourceType="process"
          onBack={handleBackToWelcome}
          onSave={handleDeployProcess}
          onExport={handleExport}
          onImport={handleImport}
          onCreateNew={handleNewProcessDefinition}
          isSaving={isDeployingProcess}
          validationErrors={validationState.errors}
          validationWarnings={validationState.warnings}
          currentView={processView}
          onViewChange={handleProcessViewChange}
          currentUser={currentUser}
          onLogout={handleLogout}
          theme={theme}
          onToggleTheme={toggleTheme}
        />

        {isNewProcessDialogOpen && (
          <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/50 px-4 backdrop-blur-sm">
            <div
              className="w-full max-w-md rounded-lg border border-[var(--modeler-border)] bg-[var(--modeler-surface)] p-5 text-[var(--modeler-text)] shadow-2xl"
              role="dialog"
              aria-modal="true"
              aria-labelledby="new-process-dialog-title"
            >
              <div className="flex items-start gap-3">
                <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-md bg-amber-500/10 text-amber-500">
                  <AlertTriangle className="h-5 w-5" />
                </div>
                <div className="min-w-0">
                  <h2 id="new-process-dialog-title" className="text-base font-semibold">
                    Start a new process?
                  </h2>
                  <p className="mt-1 text-sm leading-5 text-[var(--modeler-text-muted)]">
                    The current process definition will be cleared. Download the BPMN file first if you want to keep a local copy.
                  </p>
                </div>
              </div>

              <div className="mt-5 flex flex-col gap-2 sm:flex-row sm:justify-end">
                <button
                  type="button"
                  onClick={() => setIsNewProcessDialogOpen(false)}
                  className="inline-flex min-h-10 items-center justify-center rounded-md border border-[var(--modeler-border)] bg-[var(--modeler-surface)] px-4 py-2 text-sm font-semibold text-[var(--modeler-text-soft)] transition-colors hover:bg-[var(--modeler-surface-muted)] hover:text-[var(--modeler-text)]"
                >
                  Cancel
                </button>
                <button
                  type="button"
                  onClick={handleSaveFileAndCreateProcess}
                  className="inline-flex min-h-10 items-center justify-center gap-2 rounded-md border border-[var(--modeler-border)] bg-[var(--modeler-surface-muted)] px-4 py-2 text-sm font-semibold text-[var(--modeler-text)] transition-colors hover:bg-[var(--modeler-border)]"
                >
                  <Download className="h-4 w-4" />
                  Download & New
                </button>
                <button
                  type="button"
                  onClick={handleDiscardAndCreateProcess}
                  className="inline-flex min-h-10 items-center justify-center gap-2 rounded-md border border-blue-600 bg-blue-600 px-4 py-2 text-sm font-semibold text-white transition-colors hover:border-blue-500 hover:bg-blue-500"
                >
                  <FilePlus2 className="h-4 w-4" />
                  Discard & New
                </button>
              </div>
            </div>
          </div>
        )}

        {/* Canvas */}
        <div className="flex flex-1 overflow-hidden">
          {processView === 'bpmn' && (
            <Palette
              onDragStart={(e, type) => e.dataTransfer.setData('application/reactflow', type)}
              isAgenticOrchestrationEnabled={featureFlags.agenticOrchestration}
            />
          )}
          <div className="flex-1 relative flex flex-col">
            {processView === 'bpmn' ? (
              <>
                <button
                  type="button"
                  onClick={() => setIsPropertiesPanelVisible((visible) => !visible)}
                  className="absolute right-4 top-16 z-30 flex h-9 w-9 items-center justify-center rounded-md border border-[var(--modeler-border)] bg-[var(--modeler-surface)]/95 text-[var(--modeler-text-soft)] shadow-sm backdrop-blur-sm transition-colors hover:bg-[var(--modeler-surface-muted)] hover:text-[var(--modeler-text)]"
                  title={isPropertiesPanelVisible ? 'Hide properties panel' : 'Show properties panel'}
                  aria-label={isPropertiesPanelVisible ? 'Hide properties panel' : 'Show properties panel'}
                >
                  {isPropertiesPanelVisible ? <PanelRightClose className="h-4 w-4" /> : <PanelRightOpen className="h-4 w-4" />}
                </button>
                <Canvas 
                  nodes={nodes} edges={edges} selectedNodeUids={selectedNodeUids} selectedEdgeId={selectedEdgeId}
                  invalidNodeUids={invalidNodeUids}
                  warningNodeUids={warningNodeUids}
                  invalidEdgeIds={invalidEdgeIds}
                  warningEdgeIds={warningEdgeIds}
                  onSelectNodes={setSelectedNodeUids} onSelectEdge={setSelectedEdgeId}
                  onNodesChange={setNodes} onEdgesChange={setEdges} onDrop={handleDrop}
                />
              </>
            ) : (
              <div className="flex h-full flex-col bg-[var(--modeler-bg)] p-6">
                <div className="mb-3 flex flex-wrap items-center justify-between gap-3">
                  <div>
                    <h2 className="text-sm font-semibold text-[var(--modeler-text)]">BPMN XML</h2>
                    <p className="mt-1 text-xs text-[var(--modeler-text-muted)]">Edit the XML and apply it back to the visual model.</p>
                  </div>
                  <button
                    type="button"
                    onClick={handleApplyProcessXml}
                    disabled={!isProcessXmlDirty}
                    className="inline-flex min-h-9 items-center justify-center rounded-md border border-blue-600 bg-blue-600 px-3 py-2 text-xs font-semibold text-white transition-colors hover:border-blue-500 hover:bg-blue-500 disabled:cursor-not-allowed disabled:border-[var(--modeler-border)] disabled:bg-[var(--modeler-surface-muted)] disabled:text-[var(--modeler-text-muted)]"
                  >
                    Apply XML
                  </button>
                </div>
                {processXmlError && (
                  <div className="mb-3 rounded-md border border-red-300 bg-red-50 px-3 py-2 text-sm text-red-700">
                    {processXmlError}
                  </div>
                )}
                <textarea
                  value={processXmlDraft}
                  onChange={(event) => {
                    setProcessXmlDraft(event.target.value);
                    setIsProcessXmlDirty(true);
                    setProcessXmlError(null);
                  }}
                  spellCheck={false}
                  className="min-h-0 flex-1 resize-none rounded border border-[var(--modeler-border)] bg-[var(--modeler-surface)] p-4 font-mono text-xs leading-5 text-[var(--modeler-text)] outline-none focus:border-blue-500 focus:ring-2 focus:ring-blue-100"
                />
              </div>
            )}
          </div>
          {processView === 'bpmn' && isPropertiesPanelVisible && (
            <PropertiesPanel
              selectedNodeUids={selectedNodeUids}
              nodes={nodes}
              edges={edges}
              selectedEdge={edges.find(e => e.id === selectedEdgeId) || null}
              processVariables={variables}
              processId={processId}
              processName={processName}
              onUpdateProcessId={setProcessId}
              onUpdateProcessName={setProcessName}
              onUpdateNode={handleUpdateNode}
              onUpdateNodeFrame={handleUpdateNodeFrame}
              onUpdateNodeId={handleUpdateNodeId}
              onUpdateEdge={handleUpdateEdge}
              onUpdateVariables={setVariables}
              onDeleteNode={uid => handleDeleteNodes([uid])}
              onDeleteEdge={id => {
                const deletedEdge = edges.find(edge => edge.id === id);
                if (deletedEdge) {
                  const source = nodes.find(node => node.uid === deletedEdge.source);
                  if (source?.data.defaultFlowId === id) handleUpdateNode(source.uid, { defaultFlowId: undefined });
                }
                setEdges(eds => eds.filter(e => e.id !== id));
              }}
              onFocusValidationIssue={handleFocusValidationIssue}
              deployedForms={deployedFormOptions}
              isLoadingDeployedForms={isLoadingWorkspaceResources}
              deployedFormsError={workspaceResourceError}
              onRefreshDeployedForms={loadWorkspaceResources}
              useDeployedFormPicker={!isDesktop}
              availableCredentials={availableCredentials}
              validation={{
                duplicateNodeIds: validationState.duplicateNodeIds,
                duplicateGlobalVars: validationState.duplicateGlobalVars,
                issues: validationState.issues
              }}
            />
          )}
        </div>
      </div>
    );
  }

  if (editorMode === 'form-editor') {
    return (
      <div className="form-modeler flex flex-col h-screen" data-theme={theme}>
        <Toaster position="top-right" richColors />
        {connectionDialog}
        
        {/* Form Editor Navbar */}
        <ModelerNavbar
          title={currentEditingForm?.name || 'New Form'}
          resourceType="form"
          onBack={handleBackToWelcome}
          onSave={handleDeployForm}
          onExport={handleExportForm}
          onImport={handleImportForm}
          isSaving={isDeployingForm}
          currentUser={currentUser}
          onLogout={handleLogout}
          theme={theme}
          onToggleTheme={toggleTheme}
        />

        {/* Form Editor */}
        <div className="flex flex-1 overflow-hidden">
          <FormModeler 
            formLibrary={formLibrary}
            selectedFormKey={selectedFormKey}
            onFormSave={handleAddForm}
            onFormChange={handleFormChange}
          />
        </div>
      </div>
    );
  }

  if (editorMode === 'agent-process-editor' && featureFlags.agenticOrchestration) {
    return (
      <>
        {connectionDialog}
        <AgentBoardModeler
          currentUser={currentUser}
          onBack={handleBackToWelcome}
          onLogout={handleLogout}
          theme={theme}
          onToggleTheme={toggleTheme}
          initialDefinition={initialAgentDefinition}
          availableCredentials={availableCredentials}
        />
      </>
    );
  }

  // Default: welcome screen
  return (
    <div className="h-screen overflow-hidden">
      <Toaster position="top-right" richColors />
      {connectionDialog}
      <WelcomeScreen
        onCreateProcess={handleCreateProcess}
        onCreateForm={handleCreateForm}
        onLoadProcessTemplate={handleLoadProcessTemplate}
        onCreateAgentProcess={handleCreateAgentProcess}
        isAgenticOrchestrationEnabled={featureFlags.agenticOrchestration}
        workspaceResources={workspaceResources}
        isLoadingResources={isLoadingWorkspaceResources}
        resourceLoadError={workspaceResourceError}
        onRefreshResources={loadWorkspaceResources}
        onOpenResource={handleOpenWorkspaceResource}
        showDeployedResources={!isDesktop}
        theme={theme}
        onToggleTheme={toggleTheme}
      />
    </div>
  );
};

const ModelerLoginView: React.FC<{
  onLogin: (username: string, permissions: string[]) => void;
  theme: ThemeMode;
  onToggleTheme: () => void;
}> = ({ onLogin, theme, onToggleTheme }) => {
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [loading, setLoading] = useState(false);
  const [oidcEnabled, setOidcEnabled] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const autoLoginStarted = React.useRef(false);

  useEffect(() => {
    let cancelled = false;

    processService.authConfig()
      .then(async (config) => {
        if (cancelled) return;
        const enabled = Boolean(config.oidc);
        setOidcEnabled(enabled);
        if (!enabled || autoLoginStarted.current) return;
        if (!(await processService.shouldAutoStartOidcLogin())) return;
        autoLoginStarted.current = true;
        setLoading(true);
        await processService.startOidcLogin();
      })
      .catch((e) => {
        if (!cancelled) {
          setError((e as Error).message);
          setOidcEnabled(false);
          setLoading(false);
        }
      });

    return () => {
      cancelled = true;
    };
  }, []);

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    setLoading(true);
    setError(null);
    try {
      const session = await processService.login(username.trim(), password);
      onLogin(session.username, session.permissions);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setLoading(false);
    }
  };

  const handleOidcLogin = async () => {
    setLoading(true);
    setError(null);
    try {
      await processService.startOidcLogin();
    } catch (e) {
      setError((e as Error).message);
      setLoading(false);
    }
  };

  return (
    <div className="welcome-modeler login-shell min-h-screen flex items-center justify-center p-4" data-theme={theme}>
      <div className="absolute right-5 top-5 z-10">
        <ThemeToggle theme={theme} onToggle={onToggleTheme} />
      </div>
      <div className="login-card w-full max-w-md border border-[var(--modeler-border)] bg-[var(--modeler-surface)] p-8 shadow-2xl">
        <div className="mb-8 flex flex-col items-center text-center">
          <EasyBpmLogoMark className="mb-5 h-14 w-14" />
          <p className="text-xs font-semibold uppercase tracking-[0.16em] text-[var(--modeler-text-muted)]">Process design</p>
          <h1 className="mt-3 text-2xl font-semibold text-[var(--modeler-text)]">Easy BPM Modeler</h1>
          <p className="mt-2 text-sm text-[var(--modeler-text-muted)]">Sign in to your workspace.</p>
        </div>

          {oidcEnabled && (
            <button
              type="button"
              onClick={handleOidcLogin}
              disabled={loading}
              className="mb-4 flex w-full items-center justify-center gap-2 border border-[var(--modeler-input-border)] bg-[var(--modeler-input-bg)] py-2.5 text-sm font-semibold text-[var(--modeler-text)] transition-colors hover:border-blue-500 hover:text-blue-500 disabled:cursor-not-allowed disabled:opacity-70"
            >
              {loading ? <Loader2 className="animate-spin" size={18} /> : <Lock size={16} />}
              Sign in with Keycloak
            </button>
          )}

          <form onSubmit={submit} className="space-y-4">
            <div>
              <label className="mb-1.5 block text-sm font-medium text-[var(--modeler-text-soft)]">Username</label>
              <div className="relative">
                <User className="absolute left-3 top-1/2 -translate-y-1/2 text-[var(--modeler-text-muted)]" size={16} />
                <input
                  type="text"
                  className="w-full border border-[var(--modeler-input-border)] bg-[var(--modeler-input-bg)] py-2.5 pl-9 pr-4 text-sm text-[var(--modeler-input-text)] placeholder-[var(--modeler-placeholder)] outline-none transition-colors focus:border-blue-600 focus:ring-2 focus:ring-blue-100"
                  placeholder="Enter username"
                  value={username}
                  onChange={(e) => setUsername(e.target.value)}
                />
              </div>
            </div>
            <div>
              <label className="mb-1.5 block text-sm font-medium text-[var(--modeler-text-soft)]">Password</label>
              <div className="relative">
                <Lock className="absolute left-3 top-1/2 -translate-y-1/2 text-[var(--modeler-text-muted)]" size={16} />
                <input
                  type="password"
                  className="w-full border border-[var(--modeler-input-border)] bg-[var(--modeler-input-bg)] py-2.5 pl-9 pr-4 text-sm text-[var(--modeler-input-text)] placeholder-[var(--modeler-placeholder)] outline-none transition-colors focus:border-blue-600 focus:ring-2 focus:ring-blue-100"
                  placeholder="Enter password"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                />
              </div>
            </div>

            <button
              type="submit"
              disabled={loading}
              className="mt-2 flex w-full items-center justify-center gap-2 bg-blue-600 py-2.5 text-sm font-semibold text-white shadow-lg shadow-blue-600/20 transition-colors hover:bg-blue-500 disabled:cursor-not-allowed disabled:opacity-70"
            >
              {loading ? <Loader2 className="animate-spin" size={18} /> : 'Sign In'}
            </button>
            {error && <p className="text-sm text-red-400 mt-2">{error}</p>}
          </form>
      </div>
    </div>
  );
};

const BackendConnectionDialog: React.FC<{
  theme: ThemeMode;
  onClose: () => void;
  onConnected: (username: string, permissions: string[]) => void;
}> = ({ theme, onClose, onConnected }) => {
  const [backendUrl, setBackendUrl] = useState(processService.getApiBaseUrl());
  const [username, setUsername] = useState(processService.getSession()?.username || '');
  const [password, setPassword] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async (event: React.FormEvent) => {
    event.preventDefault();
    setLoading(true);
    setError(null);
    try {
      processService.setApiBaseUrl(backendUrl);
      const session = await processService.login(username.trim(), password);
      onConnected(session.username, session.permissions);
      toast.success(`Connected to ${processService.getApiBaseUrl()}`);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setLoading(false);
    }
  };

  return (
    <div className="fixed inset-0 z-[70] flex items-center justify-center bg-black/50 p-4 backdrop-blur-sm" data-theme={theme}>
      <div className="w-full max-w-lg rounded-lg border border-[var(--modeler-border)] bg-[var(--modeler-surface)] p-6 text-[var(--modeler-text)] shadow-2xl">
        <div className="mb-5 flex items-start justify-between gap-4">
          <div>
            <h2 className="text-lg font-semibold">Backend connection</h2>
            <p className="mt-1 text-sm text-[var(--modeler-text-muted)]">Used only for deploy and loading published resources.</p>
          </div>
          <button type="button" onClick={onClose} className="modeler-ghost-button rounded-md px-3 py-2 text-xs font-semibold">
            Close
          </button>
        </div>

        <form onSubmit={submit} className="space-y-4">
          <label className="block space-y-1.5">
            <span className="text-xs font-semibold uppercase text-[var(--modeler-text-muted)]">Backend URL</span>
            <input
              value={backendUrl}
              onChange={event => setBackendUrl(event.target.value)}
              className="w-full rounded-md border border-[var(--modeler-input-border)] bg-[var(--modeler-input-bg)] px-3 py-2 text-sm text-[var(--modeler-input-text)] outline-none focus:border-blue-500 focus:ring-2 focus:ring-blue-100"
              placeholder="http://localhost:8080"
            />
          </label>
          <label className="block space-y-1.5">
            <span className="text-xs font-semibold uppercase text-[var(--modeler-text-muted)]">Username</span>
            <input
              value={username}
              onChange={event => setUsername(event.target.value)}
              className="w-full rounded-md border border-[var(--modeler-input-border)] bg-[var(--modeler-input-bg)] px-3 py-2 text-sm text-[var(--modeler-input-text)] outline-none focus:border-blue-500 focus:ring-2 focus:ring-blue-100"
            />
          </label>
          <label className="block space-y-1.5">
            <span className="text-xs font-semibold uppercase text-[var(--modeler-text-muted)]">Password</span>
            <input
              type="password"
              value={password}
              onChange={event => setPassword(event.target.value)}
              className="w-full rounded-md border border-[var(--modeler-input-border)] bg-[var(--modeler-input-bg)] px-3 py-2 text-sm text-[var(--modeler-input-text)] outline-none focus:border-blue-500 focus:ring-2 focus:ring-blue-100"
            />
          </label>
          {error && <p className="rounded-md border border-red-500/30 bg-red-500/10 px-3 py-2 text-sm text-red-500">{error}</p>}
          <button
            type="submit"
            disabled={loading}
            className="inline-flex w-full items-center justify-center gap-2 rounded-md bg-blue-600 px-4 py-2.5 text-sm font-semibold text-white transition-colors hover:bg-blue-500 disabled:cursor-not-allowed disabled:opacity-70"
          >
            {loading ? <Loader2 className="h-4 w-4 animate-spin" /> : null}
            Connect
          </button>
        </form>
      </div>
    </div>
  );
};

export default App;
