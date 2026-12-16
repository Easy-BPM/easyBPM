import { TaskSlaEditor } from './TaskSlaEditor';
import { BusinessRuleTaskEditor } from './BusinessRuleTaskEditor';
import { ExtensionActionEditor } from './ExtensionActionEditor';
import React, { useState, useEffect, useMemo } from 'react';
import { BpmnNode, BpmnEdge, ProcessVariable, TaskVariable, ValidationIssue } from '../types';
import { Bot, Trash2, Plus, LogIn, LogOut, Layers, Database, Hash, Type, ToggleLeft, Braces, Fingerprint, AlertCircle, FileCode, Mail, Zap, FileText, Code, Info, Brain, RotateCcw, Search, Copy, Eye, X } from 'lucide-react';
import { validateId } from '../utils/validation';
import { AIProviderConfigForm } from './AIProviderConfigForm';
import { PromptEditor } from './PromptEditor';
import { AITuningPanel } from './AITuningPanel';
import { AvailableCredential } from '../services/processService';

interface DeployedFormOption {
  id: string;
  formId: string;
  name: string;
  version?: number;
  schema?: Record<string, unknown>;
}

interface PropertiesPanelProps {
  selectedNodeUids: string[];
  nodes: BpmnNode[];
  edges: BpmnEdge[];
  selectedEdge: BpmnEdge | null;
  processVariables: ProcessVariable[];
  processId: string;
  processName: string;
  onUpdateProcessId: (id: string) => void;
  onUpdateProcessName: (name: string) => void;
  onUpdateNode: (uid: string, data: Partial<BpmnNode['data']>) => void;
  onUpdateNodeFrame: (uid: string, frame: Partial<Pick<BpmnNode, 'width' | 'height'>>) => void;
  onUpdateNodeId: (uid: string, newId: string) => void;
  onUpdateEdge: (edgeId: string, data: Partial<BpmnEdge>) => void;
  onUpdateVariables: (variables: ProcessVariable[]) => void;
  onDeleteNode: (uid: string) => void;
  onDeleteEdge: (edgeId: string) => void;
  onFocusValidationIssue: (issue: ValidationIssue) => void;
  deployedForms?: DeployedFormOption[];
  isLoadingDeployedForms?: boolean;
  deployedFormsError?: string | null;
  onRefreshDeployedForms?: () => void;
  useDeployedFormPicker?: boolean;
  availableCredentials?: AvailableCredential[];
  validation: {
    duplicateNodeIds: string[];
    duplicateGlobalVars: string[];
    issues: ValidationIssue[];
  };
}

export const PropertiesPanel: React.FC<PropertiesPanelProps> = ({
  selectedNodeUids,
  nodes,
  edges,
  selectedEdge,
  processVariables,
  processId,
  processName,
  onUpdateProcessId,
  onUpdateProcessName,
  onUpdateNode,
  onUpdateNodeFrame,
  onUpdateNodeId,
  onUpdateEdge,
  onUpdateVariables,
  onDeleteNode,
  onDeleteEdge,
  onFocusValidationIssue,
  deployedForms = [],
  isLoadingDeployedForms = false,
  deployedFormsError,
  onRefreshDeployedForms,
  useDeployedFormPicker = true,
  availableCredentials = [],
  validation,
}) => {
  const inputClassName = "w-full text-sm bg-white text-slate-800 border border-slate-300 rounded-md px-3 py-2 focus:ring-2 focus:ring-blue-500 focus:border-blue-400 focus:outline-none placeholder-slate-400 transition-colors";
  const smallInputClassName = "text-xs bg-white text-slate-800 border border-slate-300 rounded px-2 py-1.5 focus:ring-2 focus:ring-blue-500 focus:border-blue-400 focus:outline-none placeholder-slate-400 disabled:opacity-50 disabled:bg-slate-50 transition-colors";

  const selectedNode = nodes.find(n => n.uid === selectedNodeUids[0]);
  const inclusiveOutgoingEdges = selectedNode?.type === 'inclusive-gateway' ? edges.filter(edge => edge.source === selectedNode.uid) : [];
  const selectedEdgeSource = selectedEdge ? nodes.find(node => node.uid === selectedEdge.source) : undefined;
  const selectedEdgeIsDefault = Boolean(selectedEdge && selectedEdgeSource?.data.defaultFlowId === selectedEdge.id);
  const [localNodeId, setLocalNodeId] = useState(selectedNode?.id || '');
  const [processIdError, setProcessIdError] = useState<string | null>(null);
  const [formKeyError, setFormKeyError] = useState<string | null>(null);
  const [globalVarSearch, setGlobalVarSearch] = useState('');
  const [formSearch, setFormSearch] = useState('');
  const [isFormPickerOpen, setIsFormPickerOpen] = useState(false);
  const [isFormPreviewOpen, setIsFormPreviewOpen] = useState(false);
  const [selectedGlobalVarId, setSelectedGlobalVarId] = useState<string | null>(processVariables[0]?.id || null);
  const [selectedTaskVarIdByCollection, setSelectedTaskVarIdByCollection] = useState<Record<'inputVariables' | 'outputVariables', string | null>>({
    inputVariables: null,
    outputVariables: null
  });

  const filteredProcessVariables = useMemo(() => {
    const query = globalVarSearch.trim().toLowerCase();
    if (!query) return processVariables;
    return processVariables.filter(v =>
      (v.name || '').toLowerCase().includes(query) ||
      v.type.toLowerCase().includes(query) ||
      (v.defaultValue || '').toLowerCase().includes(query)
    );
  }, [globalVarSearch, processVariables]);

  const selectedGlobalVar = processVariables.find(v => v.id === selectedGlobalVarId) || processVariables[0] || null;
  const selectedDeployedForm = selectedNode?.data.formId
    ? deployedForms.find(form => form.formId === selectedNode.data.formId)
    : null;
  const apiSecrets = useMemo(
    () => availableCredentials.filter(secret => secret.providerId === 'custom-api' || secret.credentialType === 'API_KEY' || secret.credentialType === 'BEARER'),
    [availableCredentials]
  );
  const filteredDeployedForms = useMemo(() => {
    const query = formSearch.trim().toLowerCase();
    const selectedFormId = selectedNode?.data.formId;
    if (!query) return deployedForms.slice(0, 6);
    return deployedForms
      .filter(form =>
        form.name.toLowerCase().includes(query) ||
        form.formId.toLowerCase().includes(query)
      )
      .sort((a, b) => {
        if (a.formId === selectedFormId) return -1;
        if (b.formId === selectedFormId) return 1;
        return a.name.localeCompare(b.name);
      })
      .slice(0, 8);
  }, [deployedForms, formSearch, selectedNode?.data.formId]);
  const selectedFormFields = useMemo(() => {
    const schema = selectedDeployedForm?.schema;
    const properties = schema?.properties;
    if (!properties || typeof properties !== 'object' || Array.isArray(properties)) return [];
    const required = Array.isArray(schema?.required) ? schema.required.map(String) : [];
    return Object.entries(properties as Record<string, Record<string, unknown>>)
      .map(([name, definition]) => ({
        name,
        type: typeof definition?.type === 'string' ? definition.type : 'field',
        required: required.includes(name)
      }));
  }, [selectedDeployedForm]);

  useEffect(() => {
    if (selectedNode) {
      setLocalNodeId(selectedNode.id);
      setFormSearch('');
      setIsFormPickerOpen(false);
      setIsFormPreviewOpen(false);
    }
  }, [selectedNode?.uid]);

  useEffect(() => {
    if (processVariables.length === 0) {
      setSelectedGlobalVarId(null);
      return;
    }
    if (!selectedGlobalVarId || !processVariables.some(v => v.id === selectedGlobalVarId)) {
      setSelectedGlobalVarId(processVariables[0].id);
    }
  }, [processVariables, selectedGlobalVarId]);

  const handleNodeIdBlur = () => {
    if (selectedNode && localNodeId !== selectedNode.id) {
      onUpdateNodeId(selectedNode.uid, localNodeId);
    }
  };

   const handleGlobalVarChange = (id: string, field: keyof ProcessVariable, value: string) => {
     onUpdateVariables(processVariables.map(v => v.id === id ? { ...v, [field]: typeof value === 'string' ? value : '' } : v));
   };

   const addGlobalVar = (name?: string) => {
     const resolvedName = typeof name === 'string' && name.trim() !== ''
       ? name
       : `var_${processVariables.length + 1}`;
     const newVar: ProcessVariable = {
       id: Math.random().toString(36).substr(2, 9),
       name: resolvedName,
       type: 'string',
       defaultValue: ''
     };
     onUpdateVariables([...processVariables, newVar]);
     setSelectedGlobalVarId(newVar.id);
     return newVar;
   };

  const duplicateGlobalVar = (variable: ProcessVariable) => {
    const newVar: ProcessVariable = {
      ...variable,
      id: Math.random().toString(36).substr(2, 9),
      name: `${variable.name || 'var'}_copy`
    };
    onUpdateVariables([...processVariables, newVar]);
    setSelectedGlobalVarId(newVar.id);
  };

  const deleteGlobalVar = (id: string) => {
    const nextVariables = processVariables.filter(pv => pv.id !== id);
    onUpdateVariables(nextVariables);
    setSelectedGlobalVarId(nextVariables[0]?.id || null);
  };

  const addTaskVar = (collection: 'inputVariables' | 'outputVariables') => {
    if (!selectedNode) return;
    const newVar: TaskVariable = {
      id: Math.random().toString(36).substr(2, 9),
      name: '',
      type: 'string',
      mappingType: 'variable',
      value: ''
    };
    const currentList = selectedNode.data[collection] || [];
    onUpdateNode(selectedNode.uid, { [collection]: [...currentList, newVar] });
    setSelectedTaskVarIdByCollection(current => ({ ...current, [collection]: newVar.id }));
  };

  const deleteTaskVar = (nodeUid: string, collection: 'inputVariables' | 'outputVariables', varId: string) => {
    const node = nodes.find(n => n.uid === nodeUid);
    if (!node) return;
    const nextList = (node.data[collection] || []).filter(item => item.id !== varId);
    onUpdateNode(nodeUid, { [collection]: nextList });
    setSelectedTaskVarIdByCollection(current => ({ ...current, [collection]: nextList[0]?.id || null }));
  };

  const handleTaskVarChange = (
    uid: string, 
    collection: 'inputVariables' | 'outputVariables', 
    varId: string, 
    field: keyof TaskVariable, 
    value: string
  ) => {
    const node = nodes.find(n => n.uid === uid);
    if (!node) return;

   const currentList = node.data[collection] || [];
     const updatedList = currentList.map(v => {
       if (v.id === varId) {
         const updated = { ...v, [field]: value };
         if (field === 'value' && updated.mappingType === 'variable') {
            const match = processVariables.find(pv => (pv.name || '') === value);
            if (match) updated.type = match.type;
         }
         if (field === 'mappingType') {
            updated.value = '';
         }
         return updated;
       }
       return v;
     });
     onUpdateNode(uid, { [collection]: updatedList });
  };

  const getTypeIcon = (type: string) => {
    switch (type) {
      case 'number': return <Hash className="w-3 h-3" />;
      case 'boolean': return <ToggleLeft className="w-3 h-3" />;
      case 'json': return <Braces className="w-3 h-3" />;
      default: return <Type className="w-3 h-3" />;
    }
  };

  const renderTaskVarItem = (nodeUid: string, collection: 'inputVariables' | 'outputVariables', v: TaskVariable, namePlaceholder?: string) => {
    const isInput = collection === 'inputVariables';
    const isOutput = !isInput;
    const isVariable = v.mappingType === 'variable';
    const globalMatch = isVariable ? processVariables.find(pv => pv.name === v.value) : null;
    const currentList = nodes.find(n => n.uid === nodeUid)?.data[collection] || [];
    const isDuplicate = v.name !== '' && currentList.filter(item => item.name === v.name).length > 1;

    return (
      <div key={v.id} className={`p-3 border rounded-md shadow-sm space-y-3 transition-all ${isVariable ? 'bg-blue-500/10 border-blue-500/30' : 'bg-[var(--modeler-surface)] border-[var(--modeler-border)]'} ${isDuplicate ? 'border-red-400 bg-red-500/10' : ''}`}>
        <div className="flex gap-2 items-center">
          <div className={`flex-1 flex items-center gap-1.5 px-2 py-1 rounded border transition-colors ${isDuplicate ? 'bg-red-500/10 border-red-400/60' : 'bg-[var(--modeler-surface-muted)] border-[var(--modeler-border)]'}`}>
            {getTypeIcon(v.type)}
            <input 
              className="bg-transparent border-none focus:ring-0 text-xs font-semibold text-[var(--modeler-text)] w-full placeholder:text-[var(--modeler-placeholder)]"
              value={v.name} 
              onChange={e => handleTaskVarChange(nodeUid, collection, v.id, 'name', e.target.value)} 
              placeholder={namePlaceholder || (isInput ? "Internal Task Name" : "Source (Result/Static)")}
            />
          </div>
          <button onClick={() => {
            const node = nodes.find(n => n.uid === nodeUid);
            if (node) {
              const list = node.data[collection] || [];
              onUpdateNode(nodeUid, { [collection]: list.filter(item => item.id !== v.id) });
            }
          }} className="text-red-400 hover:text-red-600 transition-colors p-1">
            <Trash2 className="w-3.5 h-3.5" />
          </button>
        </div>
        {isDuplicate && isInput && <p className="text-[10px] text-red-500 font-medium flex items-center gap-1"><AlertCircle className="w-3 h-3" /> Duplicate variable name</p>}
        
        <div className="space-y-2">
          <div className="flex items-center justify-between">
            <label className="text-[9px] font-bold text-[var(--modeler-text-muted)] uppercase tracking-tighter">
              {isInput ? 'Source' : 'Target Global Variable'}
            </label>
            {isOutput && (
              <button 
                onClick={() => addGlobalVar()}
                className="text-[9px] text-blue-500 hover:text-blue-600 font-bold uppercase"
              >
                + New Variable
              </button>
            )}
          </div>
          
          <div className="flex items-center gap-2">
              <select
              className="text-[10px] bg-[var(--modeler-input-bg)] border border-[var(--modeler-input-border)] rounded px-1.5 py-0.5 text-[var(--modeler-input-text)] focus:ring-0"
              value={v.mappingType} 
              onChange={e => handleTaskVarChange(nodeUid, collection, v.id, 'mappingType', e.target.value as any)}
            >
              <option value="variable">{isInput ? 'From Global' : 'From Task Result'}</option>
              <option value="static">Static Value</option>
            </select>
            {!isVariable && (
              <select className="text-[10px] bg-[var(--modeler-input-bg)] border border-[var(--modeler-input-border)] rounded px-1.5 py-0.5 text-[var(--modeler-input-text)] focus:ring-0" value={v.type} onChange={e => handleTaskVarChange(nodeUid, collection, v.id, 'type', e.target.value as any)}>
                <option value="string">String</option><option value="number">Number</option><option value="boolean">Boolean</option><option value="json">JSON</option>
              </select>
            )}
          </div>

          <div className="relative">
             {/* For Inputs: Source can be Global Var or Static. For Outputs: Target is ALWAYS Global Var */}
             {isInput ? (
               v.mappingType === 'variable' ? (
                 <select className={`${smallInputClassName} w-full`} value={v.value} onChange={e => handleTaskVarChange(nodeUid, collection, v.id, 'value', e.target.value)}>
                   <option value="">Select process variable...</option>
                   {processVariables.map(pv => (<option key={pv.id} value={pv.name || ''}>{pv.name || ''} ({pv.type})</option>))}
                 </select>
               ) : (
                 <input className={`${smallInputClassName} w-full`} value={v.value} onChange={e => handleTaskVarChange(nodeUid, collection, v.id, 'value', e.target.value)} placeholder="Enter static value..." />
               )
             ) : (
               <select className={`${smallInputClassName} w-full`} value={v.value} onChange={e => handleTaskVarChange(nodeUid, collection, v.id, 'value', e.target.value)}>
                 <option value="">Select target process variable...</option>
                 {processVariables.map(pv => (<option key={pv.id} value={pv.name || ''}>{pv.name || ''} ({pv.type})</option>))}
               </select>
             )}
            {((isInput && v.mappingType === 'variable') || isOutput) && globalMatch && <div className="absolute right-2 top-1/2 -translate-y-1/2 text-blue-500 pointer-events-none" title="Type inherited from global"><Database className="w-3 h-3" /></div>}
          </div>
        </div>
      </div>
    );
  };

  const renderVarList = (title: string, collection: 'inputVariables' | 'outputVariables', icon: React.ReactNode, namePlaceholder?: string) => {
    if (!selectedNode) return null;

    const isInput = collection === 'inputVariables';
    const variables = selectedNode.data[collection] || [];
    const selectedTaskVarId = selectedTaskVarIdByCollection[collection];
    const selectedTaskVar = variables.find(v => v.id === selectedTaskVarId) || variables[0] || null;

    return (
      <div className="mt-4 overflow-hidden rounded-md border border-[var(--modeler-border)] bg-[var(--modeler-surface)]">
        <div className="flex items-center justify-between border-b border-[var(--modeler-border)] bg-[var(--modeler-surface-muted)] px-3 py-2">
          <div className="flex items-center gap-2 text-[var(--modeler-text-soft)]">
            <span className="rounded bg-[var(--modeler-surface)] p-1 shadow-sm">{icon}</span>
            <div>
              <p className="text-[11px] font-bold uppercase tracking-tight">{title}</p>
              <p className="text-[10px] text-[var(--modeler-text-muted)]">{variables.length} mappings</p>
            </div>
          </div>
          <button
            type="button"
            onClick={() => addTaskVar(collection)}
            className="flex h-7 w-7 items-center justify-center rounded border border-[var(--modeler-border)] bg-[var(--modeler-surface)] text-blue-500 transition-colors hover:bg-blue-500/10"
            title="Add variable mapping"
            aria-label="Add variable mapping"
          >
            <Plus className="w-3.5 h-3.5" />
          </button>
        </div>

        {variables.length > 0 ? (
          <div className="max-h-40 overflow-y-auto">
            <table className="w-full table-fixed text-left text-[11px]">
              <thead className="sticky top-0 bg-[var(--modeler-surface)] text-[9px] uppercase text-[var(--modeler-text-muted)]">
                <tr>
                  <th className="w-[42%] px-3 py-2 font-bold">Name</th>
                  <th className="w-[24%] px-2 py-2 font-bold">Type</th>
                  <th className="w-[24%] px-2 py-2 font-bold">{isInput ? 'Source' : 'Target'}</th>
                  <th className="w-8 px-1 py-2" />
                </tr>
              </thead>
              <tbody>
                {variables.map(v => {
                  const isDuplicate = v.name !== '' && variables.filter(item => item.name === v.name).length > 1;
                  const isSelected = selectedTaskVar?.id === v.id;
                  const globalMatch = processVariables.find(pv => pv.name === v.value);
                  return (
                    <tr
                      key={v.id}
                      onClick={() => setSelectedTaskVarIdByCollection(current => ({ ...current, [collection]: v.id }))}
                      className={`cursor-pointer border-t border-[var(--modeler-border)] transition-colors ${isSelected ? 'bg-blue-500/15' : 'hover:bg-[var(--modeler-surface-muted)]'} ${isDuplicate ? 'bg-red-500/10' : ''}`}
                    >
                      <td className="truncate px-3 py-2 font-medium text-[var(--modeler-text)]">{v.name || <span className="text-[var(--modeler-text-muted)]">Unnamed</span>}</td>
                      <td className="px-2 py-2">
                        <span className="inline-flex items-center gap-1 rounded bg-[var(--modeler-surface-muted)] px-1.5 py-0.5 text-[var(--modeler-text-soft)]">
                          {getTypeIcon(v.type)}
                          {v.type}
                        </span>
                      </td>
                      <td className="truncate px-2 py-2 text-[var(--modeler-text-muted)]">
                        {v.mappingType === 'static' ? 'Static' : (globalMatch?.name || v.value || 'Global')}
                      </td>
                      <td className="px-1 py-2">
                        <button
                          type="button"
                          onClick={(event) => {
                            event.stopPropagation();
                            deleteTaskVar(selectedNode.uid, collection, v.id);
                          }}
                          className="rounded p-1 text-[var(--modeler-text-muted)] transition-colors hover:bg-red-500/10 hover:text-red-500"
                          title="Delete mapping"
                          aria-label="Delete mapping"
                        >
                          <Trash2 className="h-3.5 w-3.5" />
                        </button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        ) : (
          <p className="px-3 py-6 text-center text-[11px] text-[var(--modeler-text-muted)]">No {title.toLowerCase()} configured.</p>
        )}

        {selectedTaskVar && (
          <div className="border-t border-[var(--modeler-border)] bg-[var(--modeler-surface-muted)] p-3">
            <div className="mb-3 flex items-center justify-between">
              <p className="text-[10px] font-bold uppercase tracking-wider text-[var(--modeler-text-muted)]">Edit mapping</p>
              {isInput && selectedTaskVar.mappingType === 'variable' && processVariables.find(pv => pv.name === selectedTaskVar.value) && (
                <span className="inline-flex items-center gap-1 rounded bg-blue-100 px-2 py-0.5 text-[10px] font-medium text-blue-700">
                  <Database className="h-3 w-3" />
                  Global
                </span>
              )}
            </div>
            <div className="space-y-3">
              <div>
                <label className="mb-1 block text-[10px] font-bold uppercase text-[var(--modeler-text-muted)]">Name</label>
                <input
                  className={`${smallInputClassName} w-full`}
                  value={selectedTaskVar.name}
                  onChange={e => handleTaskVarChange(selectedNode.uid, collection, selectedTaskVar.id, 'name', e.target.value)}
                  placeholder={namePlaceholder || (isInput ? 'Internal task name' : 'Result/source name')}
                />
              </div>
              <div className="grid grid-cols-2 gap-2">
                <div>
                  <label className="mb-1 block text-[10px] font-bold uppercase text-[var(--modeler-text-muted)]">Mode</label>
                  <select
                    className={`${smallInputClassName} w-full`}
                    value={selectedTaskVar.mappingType}
                    onChange={e => handleTaskVarChange(selectedNode.uid, collection, selectedTaskVar.id, 'mappingType', e.target.value as any)}
                  >
                    <option value="variable">{isInput ? 'From global' : 'To global'}</option>
                    <option value="static">Static value</option>
                  </select>
                </div>
                <div>
                  <label className="mb-1 block text-[10px] font-bold uppercase text-[var(--modeler-text-muted)]">Type</label>
                  <select
                    className={`${smallInputClassName} w-full`}
                    value={selectedTaskVar.type}
                    onChange={e => handleTaskVarChange(selectedNode.uid, collection, selectedTaskVar.id, 'type', e.target.value as any)}
                    disabled={selectedTaskVar.mappingType === 'variable' && ((isInput && Boolean(selectedTaskVar.value)) || !isInput)}
                  >
                    <option value="string">String</option>
                    <option value="number">Number</option>
                    <option value="boolean">Boolean</option>
                    <option value="json">JSON</option>
                  </select>
                </div>
              </div>
              <div>
                <label className="mb-1 block text-[10px] font-bold uppercase text-[var(--modeler-text-muted)]">{isInput ? 'Source' : 'Target global variable'}</label>
                {isInput && selectedTaskVar.mappingType === 'static' ? (
                  <input
                    className={`${smallInputClassName} w-full`}
                    value={selectedTaskVar.value}
                    onChange={e => handleTaskVarChange(selectedNode.uid, collection, selectedTaskVar.id, 'value', e.target.value)}
                    placeholder="Enter static value..."
                  />
                ) : (
                  <select
                    className={`${smallInputClassName} w-full`}
                    value={selectedTaskVar.value}
                    onChange={e => handleTaskVarChange(selectedNode.uid, collection, selectedTaskVar.id, 'value', e.target.value)}
                  >
                    <option value="">Select process variable...</option>
                    {processVariables.map(pv => (<option key={pv.id} value={pv.name || ''}>{pv.name || ''} ({pv.type})</option>))}
                  </select>
                )}
              </div>
            </div>
          </div>
        )}
      </div>
    );
  };

  const renderGlobalVariablesManager = () => (
    <div className="overflow-hidden rounded-md border border-[var(--modeler-border)] bg-[var(--modeler-surface)]">
      <div className="border-b border-[var(--modeler-border)] bg-[var(--modeler-surface-muted)] px-3 py-3">
        <div className="mb-3 flex items-center justify-between">
          <div className="flex items-center gap-2">
            <Database className="h-4 w-4 text-teal-600" />
            <div>
              <p className="text-xs font-semibold uppercase text-[var(--modeler-text-soft)]">Global Variables</p>
              <p className="text-[10px] text-[var(--modeler-text-muted)]">{processVariables.length} process variables</p>
            </div>
          </div>
          <button
            type="button"
            onClick={() => addGlobalVar()}
            className="flex h-8 w-8 items-center justify-center rounded border border-[var(--modeler-border)] bg-[var(--modeler-surface)] text-teal-500 transition-colors hover:bg-teal-500/10"
            title="New global variable"
            aria-label="New global variable"
          >
            <Plus className="h-4 w-4" />
          </button>
        </div>
        <div className="relative">
          <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--modeler-placeholder)]" />
          <input
            value={globalVarSearch}
            onChange={e => setGlobalVarSearch(e.target.value)}
            className={`${smallInputClassName} modeler-variable-search w-full`}
            placeholder="Search by name, type, or value"
          />
        </div>
      </div>

      {processVariables.length > 0 ? (
        <div className="max-h-52 overflow-y-auto">
          <table className="w-full table-fixed text-left text-[11px]">
            <thead className="sticky top-0 bg-[var(--modeler-surface)] text-[9px] uppercase text-[var(--modeler-text-muted)]">
              <tr>
                <th className="w-[42%] px-3 py-2 font-bold">Name</th>
                <th className="w-[30%] px-2 py-2 font-bold">Type</th>
                <th className="w-[20%] px-2 py-2 font-bold">Default</th>
                <th className="w-8 px-1 py-2" />
              </tr>
            </thead>
            <tbody>
              {filteredProcessVariables.map(v => {
                const isDuplicate = validation.duplicateGlobalVars.includes(v.name || '');
                const isSelected = selectedGlobalVar?.id === v.id;
                return (
                  <tr
                    key={v.id}
                    onClick={() => setSelectedGlobalVarId(v.id)}
                    className={`cursor-pointer border-t border-[var(--modeler-border)] transition-colors ${isSelected ? 'bg-teal-500/10' : 'hover:bg-[var(--modeler-surface-muted)]'} ${isDuplicate ? 'bg-red-500/10' : ''}`}
                  >
                    <td className="truncate px-3 py-2 font-semibold text-[var(--modeler-text)]">{v.name || <span className="text-[var(--modeler-text-muted)]">Unnamed</span>}</td>
                    <td className="px-2 py-2">
                      <span className="inline-flex max-w-full items-center gap-1 rounded bg-[var(--modeler-surface-muted)] px-1.5 py-0.5 text-[var(--modeler-text-soft)]">
                        {getTypeIcon(v.type)}
                        <span className="truncate">{v.type}</span>
                      </span>
                    </td>
                    <td className="truncate px-2 py-2 font-mono text-[10px] text-[var(--modeler-text-muted)]">{v.defaultValue || '-'}</td>
                    <td className="px-1 py-2">
                      <button
                        type="button"
                        onClick={(event) => {
                          event.stopPropagation();
                          deleteGlobalVar(v.id);
                        }}
                        className="rounded p-1 text-[var(--modeler-text-muted)] transition-colors hover:bg-red-500/10 hover:text-red-500"
                        title="Delete variable"
                        aria-label="Delete variable"
                      >
                        <Trash2 className="h-3.5 w-3.5" />
                      </button>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
          {filteredProcessVariables.length === 0 && (
            <p className="px-3 py-6 text-center text-[11px] text-[var(--modeler-text-muted)]">No variables match this search.</p>
          )}
        </div>
      ) : (
        <p className="px-3 py-8 text-center text-xs text-[var(--modeler-text-muted)]">Define global variables to share data between tasks.</p>
      )}

      {selectedGlobalVar && (
        <div className="border-t border-[var(--modeler-border)] bg-[var(--modeler-surface-muted)]/70 p-3">
          <div className="mb-3 flex items-center justify-between">
            <p className="text-[10px] font-bold uppercase tracking-wider text-[var(--modeler-text-muted)]">Edit variable</p>
            <button
              type="button"
              onClick={() => duplicateGlobalVar(selectedGlobalVar)}
              className="inline-flex items-center gap-1 rounded border border-[var(--modeler-border)] bg-[var(--modeler-surface)] px-2 py-1 text-[10px] font-medium text-[var(--modeler-text-soft)] transition-colors hover:bg-[var(--modeler-surface-muted)]"
            >
              <Copy className="h-3 w-3" />
              Duplicate
            </button>
          </div>
          <div className="space-y-3">
            <div>
              <label className="mb-1 block text-[10px] font-bold uppercase text-[var(--modeler-text-muted)]">Name</label>
              <input
                className={`${smallInputClassName} w-full ${validation.duplicateGlobalVars.includes(selectedGlobalVar.name || '') ? '!border-red-400' : ''}`}
                value={selectedGlobalVar.name || ''}
                onChange={e => handleGlobalVarChange(selectedGlobalVar.id, 'name', e.target.value)}
                placeholder="Variable name"
              />
              {validation.duplicateGlobalVars.includes(selectedGlobalVar.name || '') && (
                <p className="mt-1 flex items-center gap-1 text-[10px] font-medium text-red-500">
                  <AlertCircle className="h-3 w-3" />
                  Duplicate name
                </p>
              )}
            </div>
            <div className="grid grid-cols-2 gap-2">
              <div>
                <label className="mb-1 block text-[10px] font-bold uppercase text-[var(--modeler-text-muted)]">Type</label>
                <select
                  className={`${smallInputClassName} w-full`}
                  value={selectedGlobalVar.type}
                  onChange={e => handleGlobalVarChange(selectedGlobalVar.id, 'type', e.target.value as any)}
                >
                  <option value="string">String</option>
                  <option value="number">Number</option>
                  <option value="boolean">Boolean</option>
                  <option value="json">JSON</option>
                </select>
              </div>
              <div>
                <label className="mb-1 block text-[10px] font-bold uppercase text-[var(--modeler-text-muted)]">Default value</label>
                <input
                  className={`${smallInputClassName} w-full`}
                  value={selectedGlobalVar.defaultValue}
                  onChange={e => handleGlobalVarChange(selectedGlobalVar.id, 'defaultValue', e.target.value)}
                  placeholder="Initial value"
                />
              </div>
            </div>
          </div>
        </div>
      )}
    </div>
  );

  const renderValidationSection = (issues: ValidationIssue[], title = 'Validation') => {
    const errors = issues.filter(issue => issue.severity === 'error');
    const warnings = issues.filter(issue => issue.severity === 'warning');

    return (
      <div className="space-y-4">
        <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">{title}</label>
        {errors.length === 0 && warnings.length === 0 ? (
          <div className="rounded-lg border border-emerald-200 bg-emerald-50 p-3 text-xs text-emerald-700">
            No validation issues in the current scope.
          </div>
        ) : (
          <div className="space-y-3">
            {errors.length > 0 && (
              <div className="space-y-2">
                <p className="text-[10px] font-bold uppercase tracking-widest text-red-600">Errors</p>
                {errors.map(issue => (
                  <button
                    key={issue.id}
                    onClick={() => onFocusValidationIssue(issue)}
                    className="w-full rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-left text-xs text-red-700 hover:bg-red-100 transition-colors"
                  >
                    {issue.message}
                  </button>
                ))}
              </div>
            )}
            {warnings.length > 0 && (
              <div className="space-y-2">
                <p className="text-[10px] font-bold uppercase tracking-widest text-amber-600">Warnings</p>
                {warnings.map(issue => (
                  <button
                    key={issue.id}
                    onClick={() => onFocusValidationIssue(issue)}
                    className="w-full rounded-lg border border-amber-200 bg-amber-50 px-3 py-2 text-left text-xs text-amber-700 hover:bg-amber-100 transition-colors"
                  >
                    {issue.message}
                  </button>
                ))}
              </div>
            )}
          </div>
        )}
      </div>
    );
  };

  if (selectedEdge) {
    return (
      <div className="w-96 bg-white border-l border-slate-200 h-full flex flex-col z-10 overflow-hidden" style={{ boxShadow: '-1px 0 3px 0 rgba(0,0,0,0.04)' }}>
        <div className="px-4 py-3.5 border-b border-slate-200 flex items-center justify-between bg-white"><h2 className="text-sm font-semibold text-slate-800">Connection</h2><button onClick={() => onDeleteEdge(selectedEdge.id)} className="text-slate-400 hover:text-red-500 hover:bg-red-50 p-1.5 rounded-md transition-colors"><Trash2 className="w-4 h-4" /></button></div>
        <div className="p-4 space-y-5">
          <div className="space-y-2">
            <label className="block text-[10px] font-bold text-slate-500 uppercase tracking-wider">Condition Expression</label>
            <input type="text" value={selectedEdge.condition || ''} disabled={selectedEdgeIsDefault} onChange={(e) => onUpdateEdge(selectedEdge.id, { condition: e.target.value })} placeholder="${orderTotal} > 100" className={`${inputClassName} font-mono disabled:cursor-not-allowed disabled:bg-slate-100`} />
            {selectedEdgeIsDefault ? <div className="space-y-2"><p className="text-[11px] text-orange-700 leading-tight">The inclusive gateway default route is used only when no other condition matches; it cannot have a condition.</p>{selectedEdge.condition?.trim() && <button type="button" onClick={() => onUpdateEdge(selectedEdge.id, { condition: '' })} className="text-xs font-semibold text-orange-800 underline">Remove imported condition from default flow</button>}</div> : <p className="text-[11px] text-slate-400 leading-tight">Use variables defined in the Global Process Data.</p>}
          </div>
          <div className="space-y-2 border-t border-slate-100 pt-4">
            <label className="block text-[10px] font-bold text-slate-500 uppercase tracking-wider">Manual route</label>
            <p className="text-[11px] text-slate-400 leading-tight">Select the connection, drag white bend points, or use blue midpoint handles to add bends.</p>
            <button
              type="button"
              onClick={() => onUpdateEdge(selectedEdge.id, { waypoints: undefined })}
              disabled={!selectedEdge.waypoints || selectedEdge.waypoints.length === 0}
              className="inline-flex items-center gap-2 rounded-md border border-slate-200 px-3 py-2 text-xs font-semibold text-slate-600 transition-colors hover:bg-slate-50 disabled:cursor-not-allowed disabled:opacity-50"
            >
              <RotateCcw className="h-3.5 w-3.5" />
              Reset to auto route
            </button>
          </div>
        </div>
      </div>
    );
  }

  if (selectedNodeUids.length === 0) {
    return (
      <div className="w-96 bg-white border-l border-slate-200 h-full flex flex-col z-10 overflow-hidden" style={{ boxShadow: '-1px 0 3px 0 rgba(0,0,0,0.04)' }}>
        <div className="px-4 py-3.5 border-b border-slate-200 bg-white flex items-center gap-2.5"><Database className="w-4 h-4 text-slate-400" /><h2 className="text-sm font-semibold text-slate-800">Process State</h2></div>
        <div className="p-4 flex-1 overflow-y-auto space-y-6">
          {renderValidationSection(validation.issues, 'Validation Summary')}

          <div className="space-y-4">
            <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">Configuration</label>
            <div>
                <label className="block text-[10px] text-slate-400 mb-1 font-bold flex items-center gap-1"><FileCode className="w-3 h-3" /> PROCESS ID</label>
                <input 
                  type="text" 
                  value={processId} 
                  onChange={e => {
                    const newId = e.target.value;
                    onUpdateProcessId(newId);
                    setProcessIdError(validateId(newId));
                  }}
                  onBlur={() => setProcessIdError(validateId(processId))}
                  className={`${inputClassName} font-mono ${processIdError ? '!border-red-500' : ''}`} 
                  placeholder="e.g. order_processing_01" 
                />
                {processIdError && <p className="text-[10px] text-red-500 mt-1 flex items-center gap-1"><AlertCircle className="w-3 h-3" /> {processIdError}</p>}
              </div>

              <div className="mt-3">
                <label className="block text-[10px] text-slate-400 mb-1 font-bold flex items-center gap-1"><FileText className="w-3 h-3" /> PROCESS NAME (Title)</label>
                <input
                  type="text"
                  value={processName}
                  onChange={e => onUpdateProcessName(e.target.value)}
                  className={`${inputClassName}`}
                  placeholder="Human-friendly title e.g. Order Processing"
                />
              </div>
          </div>

          <div className="border-t border-slate-100 pt-6">
            {renderGlobalVariablesManager()}
          </div>
        </div>
      </div>
    );
  }

  if (!selectedNode || selectedNodeUids.length > 1) {
    return (
      <div className="w-96 bg-white border-l border-slate-200 h-full flex items-center justify-center p-8 text-center text-slate-400" style={{ boxShadow: '-1px 0 3px 0 rgba(0,0,0,0.04)' }}>
        <div><Layers className="w-12 h-12 mx-auto mb-4 opacity-20" /><p className="text-sm">{selectedNodeUids.length} items selected</p></div>
      </div>
    );
  }

  const isNodeIdDuplicate = validation.duplicateNodeIds.includes(localNodeId);
  const isMessageEvent = ['message-start', 'message-intermediate-catch', 'message-intermediate-throw'].includes(selectedNode.type);
  const nodeScopedIssues = validation.issues.filter(issue => issue.nodeUid === selectedNode.uid);

  return (
    <div className="w-96 bg-white border-l border-slate-200 h-full flex flex-col z-10 overflow-hidden" style={{ boxShadow: '-1px 0 3px 0 rgba(0,0,0,0.04)' }}>
      <div className="px-4 py-3.5 border-b border-slate-200 flex items-center justify-between bg-white">
        <div><h2 className="text-sm font-semibold text-slate-800">Node Properties</h2><p className="text-[10px] text-slate-400 uppercase font-mono tracking-widest mt-0.5">{selectedNode.type.replace(/-/g, ' ')}</p></div>
        <button onClick={() => onDeleteNode(selectedNode.uid)} className="text-slate-400 hover:text-red-500 hover:bg-red-50 p-1.5 rounded-md transition-colors"><Trash2 className="w-4 h-4" /></button>
      </div>
      <div className="p-4 flex-1 overflow-y-auto space-y-8">
        {renderValidationSection(nodeScopedIssues, 'Node Validation')}

        {selectedNode.type === 'documentation' && (
          <div className="space-y-6">
            <div className="rounded-lg border border-slate-200 bg-slate-50 p-4">
              <div className="mb-4 flex items-center gap-2">
                <FileText className="h-4 w-4 text-slate-500" />
                <label className="text-xs font-semibold uppercase tracking-wider text-slate-600">Documentation Note</label>
              </div>
              <div className="space-y-3">
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">TITLE</label>
                  <input
                    type="text"
                    value={selectedNode.data.label}
                    onChange={e => onUpdateNode(selectedNode.uid, { label: e.target.value })}
                    className={inputClassName}
                    placeholder="Documentation title"
                  />
                </div>
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">NOTE</label>
                  <textarea
                    value={selectedNode.data.description || ''}
                    onChange={e => onUpdateNode(selectedNode.uid, { description: e.target.value })}
                    className={`${inputClassName} h-40 resize-none`}
                    placeholder="Add context, assumptions, rules, or implementation notes..."
                  />
                </div>
              </div>
              <p className="mt-3 text-[10px] leading-tight text-slate-500">
                Documentation notes are visual only. They explain the process and are not exported as executable BPMN nodes.
              </p>
            </div>

            <div className="border-t border-slate-100 pt-6 space-y-4">
              <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">Note Layout</label>
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">WIDTH</label>
                  <input
                    type="number"
                    min={120}
                    className={inputClassName}
                    value={selectedNode.width}
                    onChange={e => onUpdateNodeFrame(selectedNode.uid, { width: Math.max(120, Number(e.target.value) || 120) })}
                  />
                </div>
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">HEIGHT</label>
                  <input
                    type="number"
                    min={72}
                    className={inputClassName}
                    value={selectedNode.height}
                    onChange={e => onUpdateNodeFrame(selectedNode.uid, { height: Math.max(72, Number(e.target.value) || 72) })}
                  />
                </div>
              </div>
            </div>
          </div>
        )}

        {selectedNode.type !== 'documentation' && (
        <>
        <div className="space-y-4">
          <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">General</label>
          <div>
            <label className="block text-[10px] text-slate-400 mb-1 font-bold flex items-center gap-1"><Fingerprint className="w-3 h-3" /> ELEMENT ID</label>
            <input type="text" value={localNodeId} onChange={e => setLocalNodeId(e.target.value)} onBlur={handleNodeIdBlur} className={`${inputClassName} font-mono ${isNodeIdDuplicate ? '!border-red-500 focus:!ring-red-500' : ''}`} placeholder="e.g. process_step_1" />
            {isNodeIdDuplicate && <p className="text-[10px] text-red-500 mt-1 font-medium flex items-center gap-1"><AlertCircle className="w-3 h-3" /> Duplicate ID in process</p>}
          </div>
          <div><label className="block text-[10px] text-slate-400 mb-1 font-bold">LABEL</label><input type="text" value={selectedNode.data.label} onChange={e => onUpdateNode(selectedNode.uid, { label: e.target.value })} className={inputClassName} placeholder="Task Label" /></div>
          <div><label className="block text-[10px] text-slate-400 mb-1 font-bold">DESCRIPTION</label><textarea value={selectedNode.data.description || ''} onChange={e => onUpdateNode(selectedNode.uid, { description: e.target.value })} className={`${inputClassName} h-20 resize-none`} placeholder="Describe this step..." /></div>
        </div>
        {selectedNode.type === 'inclusive-gateway' && (
          <div className="border-t border-slate-100 pt-6 space-y-3">
            <label htmlFor="inclusive-default-flow" className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">Inclusive Gateway Routing</label>
            <label htmlFor="inclusive-default-flow" className="block text-[10px] text-slate-400 font-bold">DEFAULT OUTGOING FLOW</label>
            <select
              id="inclusive-default-flow"
              value={selectedNode.data.defaultFlowId || ''}
              onChange={event => {
                const defaultFlowId = event.target.value || undefined;
                onUpdateNode(selectedNode.uid, { defaultFlowId });
                const defaultEdge = inclusiveOutgoingEdges.find(edge => edge.id === defaultFlowId);
                if (defaultEdge?.condition?.trim()) onUpdateEdge(defaultEdge.id, { condition: '' });
              }}
              className={inputClassName}
            >
              <option value="">No default flow</option>
              {inclusiveOutgoingEdges.map(edge => {
                const target = nodes.find(node => node.uid === edge.target);
                return <option key={edge.id} value={edge.id}>{target?.data.label || target?.id || 'Flow'} · {edge.id}</option>;
              })}
            </select>
            <p className="text-[11px] leading-tight text-slate-500">All matching conditional flows and unconditional flows are selected. The default flow is used only when none match. It is stored by sequence-flow ID.</p>
          </div>
        )}
        {selectedNode.type === 'pool' && (
          <div className="border-t border-slate-100 pt-6 space-y-4">
            <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">Pool Layout</label>
            <div className="grid grid-cols-2 gap-3">
              <div>
                <label className="block text-[10px] text-slate-400 mb-1 font-bold">WIDTH</label>
                <input
                  type="number"
                  min={240}
                  className={inputClassName}
                  value={selectedNode.width}
                  onChange={e => onUpdateNodeFrame(selectedNode.uid, { width: Math.max(240, Number(e.target.value) || 240) })}
                />
              </div>
              <div>
                <label className="block text-[10px] text-slate-400 mb-1 font-bold">HEIGHT</label>
                <input
                  type="number"
                  min={140}
                  className={inputClassName}
                  value={selectedNode.height}
                  onChange={e => onUpdateNodeFrame(selectedNode.uid, { height: Math.max(140, Number(e.target.value) || 140) })}
                />
              </div>
            </div>
            <p className="text-[10px] text-slate-400 leading-tight">Pools are visual BPMN participants. They do not receive sequence flows or execute process logic.</p>
          </div>
        )}
        {isMessageEvent && (
          <div className="border-t border-slate-100 pt-6 space-y-6">
            <div className="px-4 space-y-4">
              <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider flex items-center gap-2">
                <Mail className={`w-4 h-4 ${['message-start', 'message-intermediate-catch'].includes(selectedNode.type) ? 'text-green-500' : 'text-blue-500'}`} /> 
                {['message-start', 'message-intermediate-catch'].includes(selectedNode.type) ? 'Receiving Message' : 'Sending Message'}
              </label>
              <div>
                <label className="block text-[10px] text-slate-400 mb-1 font-bold">MESSAGE NAME (UCA)</label>
                <input 
                  type="text" 
                  value={selectedNode.data.messageName || ''} 
                  onChange={e => onUpdateNode(selectedNode.uid, { messageName: e.target.value })} 
                  className={inputClassName} 
                  placeholder="e.g. OrderReceived" 
                />
              </div>
              {['message-start', 'message-intermediate-catch'].includes(selectedNode.type) && (
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">TIMEOUT (seconds)</label>
                  <input
                    type="number"
                    min={0}
                    value={selectedNode.data.timeoutSeconds ?? ''}
                    onChange={e => onUpdateNode(selectedNode.uid, { timeoutSeconds: e.target.value ? Number(e.target.value) : null })}
                    className={inputClassName}
                    placeholder="e.g. 30"
                  />
                  <p className="text-[10px] text-slate-400 mt-1 leading-tight">Optional timer for message wait. Empty means no timeout.</p>
                </div>
              )}
              {['message-intermediate-catch', 'message-intermediate-throw'].includes(selectedNode.type) && (
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold uppercase">Correlation Keys (CSV)</label>
                  <input 
                    type="text" 
                    value={selectedNode.data.correlationKeys || ''} 
                    onChange={e => onUpdateNode(selectedNode.uid, { correlationKeys: e.target.value })} 
                    className={inputClassName} 
                    placeholder="e.g. orderId, customerId" 
                  />
                  <p className="text-[10px] text-slate-400 mt-1 leading-tight">Comma-separated keys used to match the message to a process instance.</p>
                </div>
              )}
            </div>

            <div className="px-4 border-t border-slate-50 pt-4">
              {['message-start', 'message-intermediate-catch'].includes(selectedNode.type) ? (
                renderVarList('Message Payload to Process', 'outputVariables', <LogOut className="w-3.5 h-3.5 text-green-500" />)
              ) : (
                renderVarList('Process to Message Payload', 'inputVariables', <LogIn className="w-3.5 h-3.5 text-blue-500" />)
              )}
            </div>
          </div>
        )}
        {selectedNode.type === 'timer-event' && (
          <div className="border-t border-slate-100 pt-6 space-y-4 px-4">
            <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">Timer Configuration</label>
            <div>
              <label className="block text-[10px] text-slate-400 mb-1 font-bold">TIMEOUT (seconds)</label>
              <input
                type="number"
                min={1}
                value={selectedNode.data.timeoutSeconds ?? ''}
                onChange={e => onUpdateNode(selectedNode.uid, { timeoutSeconds: e.target.value ? Number(e.target.value) : null })}
                className={inputClassName}
                placeholder="e.g. 30"
              />
              <p className="text-[10px] text-slate-400 mt-1 leading-tight">Process will wait this duration before moving to the next node.</p>
            </div>
          </div>
        )}
        {(selectedNode.type === 'error-boundary' || selectedNode.type === 'message-boundary' || selectedNode.type === 'timer-boundary') && (
          <div className="border-t border-slate-100 pt-6 space-y-4 px-4">
            <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider flex items-center gap-2">
              {selectedNode.type === 'error-boundary' ? <Zap className="w-4 h-4 text-red-500" /> : selectedNode.type === 'message-boundary' ? <Mail className="w-4 h-4 text-blue-500" /> : <Zap className="w-4 h-4 text-amber-600" />} 
              {selectedNode.type === 'error-boundary' ? 'Error Configuration' : selectedNode.type === 'message-boundary' ? 'Message Configuration' : 'Timer Configuration'}
            </label>
            
            {selectedNode.type === 'error-boundary' ? (
              <div className="space-y-4">
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">ERROR CODE</label>
                  <input 
                    type="text" 
                    value={selectedNode.data.errorCode || ''} 
                    onChange={e => onUpdateNode(selectedNode.uid, { errorCode: e.target.value })} 
                    className={inputClassName} 
                    placeholder="e.g. ERR_TIMEOUT" 
                  />
                  <p className="text-[10px] text-slate-400 mt-1 leading-tight">The code of the exception to catch from the parent task.</p>
                </div>
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">EXCEPTION VARIABLE (OPTIONAL)</label>
                  <input 
                    type="text" 
                    value={selectedNode.data.exceptionVariable || ''} 
                    onChange={e => {
                      const newValue = e.target.value;
                      onUpdateNode(selectedNode.uid, { exceptionVariable: newValue });
                      setFormKeyError(validateId(newValue));
                    }}
                    onBlur={() => setFormKeyError(validateId(selectedNode.data.exceptionVariable || ''))}
                    className={`${inputClassName} ${formKeyError ? '!border-red-500' : ''}`} 
                    placeholder="e.g. errorMessage" 
                  />
                  {formKeyError && <p className="text-[10px] text-red-500 mt-1 flex items-center gap-1"><AlertCircle className="w-3 h-3" /> {formKeyError}</p>}
                  <p className="text-[10px] text-slate-400 mt-1 leading-tight">Optional process variable name to capture error message. If set, the exception message will be stored in this variable.</p>
                </div>
              </div>
            ) : selectedNode.type === 'message-boundary' ? (
              <div className="space-y-4">
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">MESSAGE NAME (UCA)</label>
                  <input 
                    type="text" 
                    value={selectedNode.data.messageName || ''} 
                    onChange={e => onUpdateNode(selectedNode.uid, { messageName: e.target.value })} 
                    className={inputClassName} 
                    placeholder="e.g. OrderReceived" 
                  />
                </div>
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold uppercase">Correlation Keys (CSV)</label>
                  <input 
                    type="text" 
                    value={selectedNode.data.correlationKeys || ''} 
                    onChange={e => onUpdateNode(selectedNode.uid, { correlationKeys: e.target.value })} 
                    className={inputClassName} 
                    placeholder="e.g. orderId, customerId" 
                  />
                </div>
                {renderVarList('Message Payload to Process', 'outputVariables', <LogOut className="w-3.5 h-3.5 text-green-500" />)}
              </div>
            ) : (
              <div className="space-y-4">
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">TIMEOUT (seconds)</label>
                  <input
                    type="number"
                    min={1}
                    value={selectedNode.data.timeoutSeconds ?? ''}
                    onChange={e => onUpdateNode(selectedNode.uid, { timeoutSeconds: e.target.value ? Number(e.target.value) : null })}
                    className={inputClassName}
                    placeholder="e.g. 30"
                  />
                </div>
                <div>
                  <label className="block text-[10px] text-slate-400 mb-1 font-bold">INTERRUPTING</label>
                  <select
                    className={inputClassName}
                    value={selectedNode.data.interrupting === false ? 'false' : 'true'}
                    onChange={e => onUpdateNode(selectedNode.uid, { interrupting: e.target.value === 'true' })}
                  >
                    <option value="true">Yes (interrupt task)</option>
                    <option value="false">No (non-interrupting)</option>
                  </select>
                </div>
              </div>
            )}

            {selectedNode.attachedTo ? (
              <div className="bg-green-50 border border-green-100 p-2 rounded flex items-center gap-2">
                <div className="w-2 h-2 bg-green-500 rounded-full animate-pulse" />
                <span className="text-[10px] text-green-700 font-medium uppercase tracking-tight">Attached to parent task</span>
              </div>
            ) : (
              <div className="bg-amber-50 border border-amber-100 p-2 rounded flex items-center gap-2">
                <AlertCircle className="w-3 h-3 text-amber-500" />
                <span className="text-[10px] text-amber-700 font-medium uppercase tracking-tight">Drag onto a task to attach</span>
              </div>
            )}
          </div>
        )}
        {selectedNode.type === 'user-task' && (
          <div className="border-t border-slate-100 pt-6">
             <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider mb-4">Task Definition</label>
             <TaskSlaEditor value={selectedNode.data.sla} onChange={sla => onUpdateNode(selectedNode.uid, { sla })} />
             <div className="space-y-4 mb-6">
                <div>
                  <div className="mb-1 flex items-center justify-between gap-2">
                    <label className="text-[10px] text-slate-400 uppercase font-bold flex items-center gap-1">
                      <FileText className="w-3 h-3" /> Form
                    </label>
                    {useDeployedFormPicker && onRefreshDeployedForms && (
                      <button
                        type="button"
                        onClick={onRefreshDeployedForms}
                        disabled={isLoadingDeployedForms}
                        className="text-[10px] font-semibold text-blue-500 transition-colors hover:text-blue-400 disabled:cursor-not-allowed disabled:opacity-50"
                      >
                        {isLoadingDeployedForms ? 'Loading...' : 'Refresh'}
                      </button>
                    )}
                  </div>
                  {useDeployedFormPicker ? (
                    <div className="space-y-2">
                      <div className="relative">
                        <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--modeler-placeholder)]" />
                        <input
                          className={`${smallInputClassName} modeler-variable-search w-full ${selectedNode.data.formId ? 'pr-8' : ''} ${formKeyError ? '!border-red-500' : ''}`}
                          value={formSearch}
                          onFocus={() => setIsFormPickerOpen(true)}
                          onChange={e => {
                            setFormSearch(e.target.value);
                            setIsFormPickerOpen(true);
                          }}
                          disabled={isLoadingDeployedForms}
                          placeholder={selectedDeployedForm ? `${selectedDeployedForm.name} · ${selectedDeployedForm.formId}` : 'Search deployed forms...'}
                        />
                        {selectedNode.data.formId && (
                          <button
                            type="button"
                            onClick={() => {
                              onUpdateNode(selectedNode.uid, { formId: '' });
                              setFormKeyError(null);
                              setFormSearch('');
                              setIsFormPickerOpen(false);
                              setIsFormPreviewOpen(false);
                            }}
                            className="absolute right-2 top-1/2 -translate-y-1/2 rounded p-1 text-[var(--modeler-text-muted)] transition-colors hover:bg-[var(--modeler-surface-muted)] hover:text-[var(--modeler-text)]"
                            aria-label="Clear selected form"
                          >
                            <X className="h-3 w-3" />
                          </button>
                        )}
                      </div>
                      {isFormPickerOpen && deployedForms.length > 0 && (
                        <div className="max-h-36 overflow-y-auto rounded-md border border-[var(--modeler-border)] bg-[var(--modeler-surface)]">
                          {filteredDeployedForms.length > 0 ? (
                            filteredDeployedForms.map(form => {
                              const isSelected = form.formId === selectedNode.data.formId;
                              return (
                                <button
                                  key={form.id}
                                  type="button"
                                  onClick={() => {
                                    onUpdateNode(selectedNode.uid, { formId: form.formId });
                                    setFormKeyError(validateId(form.formId));
                                    setFormSearch('');
                                    setIsFormPickerOpen(false);
                                    setIsFormPreviewOpen(false);
                                  }}
                                  className={`flex w-full items-center justify-between gap-2 border-b border-[var(--modeler-border)] px-2.5 py-2 text-left text-xs transition-colors last:border-b-0 ${isSelected ? 'bg-blue-500/10 text-[var(--modeler-text)]' : 'text-[var(--modeler-text-soft)] hover:bg-[var(--modeler-surface-muted)]'}`}
                                >
                                  <span className="min-w-0">
                                    <span className="block truncate font-semibold">{form.name || form.formId}</span>
                                    <span className="block truncate font-mono text-[10px] text-[var(--modeler-text-muted)]">{form.formId}</span>
                                  </span>
                                  {form.version && <span className="shrink-0 rounded bg-[var(--modeler-surface-muted)] px-1.5 py-0.5 text-[10px] font-semibold">v{form.version}</span>}
                                </button>
                              );
                            })
                          ) : (
                            <p className="px-3 py-4 text-center text-[11px] text-[var(--modeler-text-muted)]">No forms match this search.</p>
                          )}
                        </div>
                      )}
                    </div>
                  ) : (
                    <input
                      className={`${smallInputClassName} w-full ${formKeyError ? '!border-red-500' : ''}`}
                      value={selectedNode.data.formId || ''}
                      onChange={e => {
                        const nextFormId = e.target.value.replace(/\s+/g, '');
                        onUpdateNode(selectedNode.uid, { formId: nextFormId });
                        setFormKeyError(nextFormId ? validateId(nextFormId) : null);
                      }}
                      onBlur={() => setFormKeyError(selectedNode.data.formId ? validateId(selectedNode.data.formId) : null)}
                      placeholder="e.g. approvalForm"
                    />
                  )}
                  {useDeployedFormPicker && deployedFormsError && (
                    <p className="mt-1 text-[10px] text-amber-500 leading-tight">{deployedFormsError}</p>
                  )}
                  {useDeployedFormPicker && !deployedFormsError && deployedForms.length === 0 && !isLoadingDeployedForms && (
                    <p className="mt-1 text-[10px] text-slate-400 leading-tight">No deployed forms loaded yet. Refresh to load forms from the database.</p>
                  )}
                  {formKeyError && <p className="text-[10px] text-red-500 mt-1 flex items-center gap-1"><AlertCircle className="w-3 h-3" /> {formKeyError}</p>}
                  {useDeployedFormPicker && selectedDeployedForm && (
                    <div className="relative mt-2 rounded-md border border-[var(--modeler-border)] bg-[var(--modeler-surface-muted)] px-2.5 py-2">
                      <div className="flex items-center justify-between gap-2">
                        <div className="min-w-0">
                          <p className="truncate text-xs font-semibold text-[var(--modeler-text)]">{selectedDeployedForm.name}</p>
                          <p className="truncate font-mono text-[10px] text-[var(--modeler-text-muted)]">{selectedDeployedForm.formId}</p>
                        </div>
                        <button
                          type="button"
                          onClick={() => setIsFormPreviewOpen(open => !open)}
                          className="inline-flex items-center gap-1 rounded border border-[var(--modeler-border)] bg-[var(--modeler-surface)] px-2 py-1 text-[10px] font-semibold text-[var(--modeler-text-soft)] transition-colors hover:bg-[var(--modeler-surface-muted)] hover:text-[var(--modeler-text)]"
                        >
                          <Eye className="h-3 w-3" />
                          Preview
                        </button>
                      </div>
                      {isFormPreviewOpen && (
                        <div className="absolute right-0 top-full z-40 mt-2 w-80 rounded-md border border-[var(--modeler-border)] bg-[var(--modeler-surface)] p-3 text-[var(--modeler-text)] shadow-2xl">
                          <div className="mb-3 flex items-start justify-between gap-2">
                            <div className="min-w-0">
                              <p className="truncate text-sm font-semibold">{selectedDeployedForm.name}</p>
                              <p className="truncate font-mono text-[10px] text-[var(--modeler-text-muted)]">{selectedDeployedForm.formId}{selectedDeployedForm.version ? ` · v${selectedDeployedForm.version}` : ''}</p>
                            </div>
                            <button
                              type="button"
                              onClick={() => setIsFormPreviewOpen(false)}
                              className="rounded p-1 text-[var(--modeler-text-muted)] transition-colors hover:bg-[var(--modeler-surface-muted)] hover:text-[var(--modeler-text)]"
                              aria-label="Close form preview"
                            >
                              <X className="h-3.5 w-3.5" />
                            </button>
                          </div>
                          {selectedFormFields.length > 0 ? (
                            <div className="max-h-64 overflow-y-auto rounded border border-[var(--modeler-border)]">
                              {selectedFormFields.map(field => (
                                <div key={field.name} className="flex items-center justify-between gap-3 border-b border-[var(--modeler-border)] px-2.5 py-2 text-[11px] last:border-b-0">
                                  <span className="min-w-0 truncate font-semibold text-[var(--modeler-text-soft)]">{field.name}</span>
                                  <span className="shrink-0 text-[var(--modeler-text-muted)]">
                                    {field.type}{field.required ? ' · required' : ''}
                                  </span>
                                </div>
                              ))}
                            </div>
                          ) : (
                            <p className="rounded border border-[var(--modeler-border)] px-3 py-4 text-center text-[11px] text-[var(--modeler-text-muted)]">No previewable fields found in this schema.</p>
                          )}
                        </div>
                      )}
                    </div>
                  )}
                  {useDeployedFormPicker ? (
                    <p className="text-[10px] text-slate-400 mt-1 leading-tight">Focus or type to search deployed forms from the database.</p>
                  ) : (
                    <p className="text-[10px] text-slate-400 mt-1 leading-tight">Type the form key that this task should reference when deployed.</p>
                  )}
                </div>
                <div><label className="text-[10px] text-slate-400 uppercase font-bold mb-1 block">Assignee(s)</label><input className={smallInputClassName} value={selectedNode.data.assignee || ''} onChange={e => onUpdateNode(selectedNode.uid, { assignee: e.target.value })} placeholder="e.g. manager1, manager2" /></div>
                <div><label className="text-[10px] text-slate-400 uppercase font-bold mb-1 block">Candidate Groups</label><input className={smallInputClassName} value={selectedNode.data.candidateGroups || ''} onChange={e => onUpdateNode(selectedNode.uid, { candidateGroups: e.target.value })} placeholder="e.g. FINANCE, OPERATIONS" /></div>
             </div>
             {renderVarList('Task Inputs', 'inputVariables', <LogIn className="w-3.5 h-3.5 text-blue-500" />)}
             {renderVarList('Task Outputs', 'outputVariables', <LogOut className="w-3.5 h-3.5 text-green-500" />)}
          </div>
        )}
        {selectedNode.type === 'api-task' && (
           <div className="border-t border-slate-100 pt-6 space-y-6">
             <div className="px-4 space-y-4">
               <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">System Endpoint</label>
               <ExtensionActionEditor key={selectedNode.uid} data={selectedNode.data} variables={processVariables} availableCredentials={availableCredentials} onChange={patch => onUpdateNode(selectedNode.uid, patch)} />
               {selectedNode.data.extensionAction === undefined && <><div><label className="text-[10px] text-slate-400 uppercase font-bold mb-1 block">URL</label><input className={`${inputClassName} font-mono`} value={selectedNode.data.apiEndpoint || ''} onChange={e => onUpdateNode(selectedNode.uid, { apiEndpoint: e.target.value })} placeholder="https://api..." /></div>
               <div className="grid grid-cols-2 gap-3"><div><label className="text-[10px] text-slate-400 uppercase font-bold mb-1 block">Method</label><select className={inputClassName} value={selectedNode.data.method || 'GET'} onChange={e => onUpdateNode(selectedNode.uid, { method: e.target.value as any })}><option>GET</option><option>POST</option><option>PUT</option><option>DELETE</option></select></div></div>
              <div className="grid grid-cols-2 gap-3">
                <div>
                  <label className="text-[10px] text-slate-400 uppercase font-bold mb-1 block">Auth Type</label>
                  <select
                    className={inputClassName}
                    value={selectedNode.data.apiAuthType || 'none'}
                    onChange={e => onUpdateNode(selectedNode.uid, {
                      apiAuthType: e.target.value as any,
                      apiAuthIn: e.target.value === 'apikey' ? (selectedNode.data.apiAuthIn || 'header') : undefined,
                      apiAuthKey: e.target.value === 'apikey' ? (selectedNode.data.apiAuthKey || 'X-API-Key') : undefined
                    })}
                  >
                    <option value="none">None</option>
                    <option value="bearer">Bearer</option>
                    <option value="basic">Basic</option>
                    <option value="apikey">API Key</option>
                  </select>
                </div>
                {(selectedNode.data.apiAuthType || 'none') !== 'none' && (
                  <div>
                    <label className="text-[10px] text-slate-400 uppercase font-bold mb-1 block">Runtime Secret</label>
                    {apiSecrets.length > 0 && (
                      <select
                        className={`${inputClassName} mb-2`}
                        value={selectedNode.data.apiAuthRef || ''}
                        onChange={e => onUpdateNode(selectedNode.uid, { apiAuthRef: e.target.value })}
                      >
                        <option value="">Select a runtime secret</option>
                        {apiSecrets.map(secret => (
                          <option key={secret.id} value={secret.reference}>{secret.name} - {secret.maskedToken}</option>
                        ))}
                      </select>
                    )}
                    <input
                      className={`${inputClassName} font-mono`}
                      value={selectedNode.data.apiAuthRef || ''}
                      onChange={e => onUpdateNode(selectedNode.uid, { apiAuthRef: e.target.value })}
                      placeholder="@secret:EXT_API_AUTH or $ENV_VAR"
                    />
                  </div>
                )}
              </div>
              {(selectedNode.data.apiAuthType || 'none') === 'apikey' && (
                <div className="grid grid-cols-2 gap-3">
                  <div>
                    <label className="text-[10px] text-slate-400 uppercase font-bold mb-1 block">API Key In</label>
                    <select
                      className={inputClassName}
                      value={selectedNode.data.apiAuthIn || 'header'}
                      onChange={e => onUpdateNode(selectedNode.uid, { apiAuthIn: e.target.value as any })}
                    >
                      <option value="header">Header</option>
                      <option value="query">Query</option>
                    </select>
                  </div>
                  <div>
                    <label className="text-[10px] text-slate-400 uppercase font-bold mb-1 block">API Key Name</label>
                    <input
                      className={`${inputClassName} font-mono`}
                      value={selectedNode.data.apiAuthKey || 'X-API-Key'}
                      onChange={e => onUpdateNode(selectedNode.uid, { apiAuthKey: e.target.value })}
                      placeholder="X-API-Key"
                    />
                  </div>
                </div>
              )}
               <div><label className="text-[10px] text-slate-400 uppercase font-bold mb-1 block">Request Body (JSON)</label><textarea className={`${inputClassName} h-28 font-mono`} value={selectedNode.data.body || ''} onChange={e => onUpdateNode(selectedNode.uid, { body: e.target.value })} placeholder='{ "id": "${userId}" }' /></div>
               </>}
             </div>
             
             <div className="px-4 border-t border-slate-50 pt-4">
               {selectedNode.data.extensionAction === undefined && renderVarList('API Output Mapping', 'outputVariables', <LogOut className="w-3.5 h-3.5 text-green-500" />, "JSON Path (e.g. data.id)")}
             </div>
           </div>
        )}
        {selectedNode.type === 'service-task' && (
           <div className="border-t border-slate-100 pt-6 space-y-6">
             {Object.prototype.hasOwnProperty.call(selectedNode.data.preservedConfig || {}, 'extensionInvocation') ? (
               <section className="space-y-2 px-4" aria-label="Read-only extension runtime configuration">
                 <h3 className="text-xs font-semibold">Trusted JVM Action · read-only</h3>
                 <p className="text-xs text-slate-500">This task contains an imported extension runtime configuration. Its exact configuration is preserved when saving or exporting BPMN.</p>
                 <p className="text-xs text-slate-500">Generic custom Action authoring is not available in this Modeler. Edit runtime configuration in BPMN XML or through a trusted deployment tool. Labels and the process layout remain editable.</p>
               </section>
             ) : <>
             <div className="px-4">
               <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">Variable Attribution</label>
               <p className="text-[10px] text-slate-400 mt-1">Map and assign values to process variables.</p>
             </div>
             <div className="px-4 border-t border-slate-50 pt-4">
               {renderVarList('Input Mappings', 'inputVariables', <LogIn className="w-3.5 h-3.5 text-blue-500" />)}
               {renderVarList('Output Mappings', 'outputVariables', <LogOut className="w-3.5 h-3.5 text-green-500" />)}
             </div>
             </>}
           </div>
        )}
        {selectedNode.type === 'call-activity' && (
           <div className="border-t border-slate-100 pt-6 space-y-6">
             <div className="px-4">
               <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider flex items-center gap-2">
                 <Layers className="w-4 h-4 text-cyan-600" /> Call Activity Configuration
               </label>
               <p className="text-[10px] text-slate-400 mt-1">Invoke a subprocess and map variables between parent and child.</p>
             </div>
             
             <div className="px-4 space-y-4">
               <div>
                 <label className="block text-[10px] text-slate-400 mb-2 font-bold">TARGET PROCESS KEY</label>
                 <input 
                   type="text" 
                   value={selectedNode.data.callActivityProcessKey || ''} 
                   onChange={e => onUpdateNode(selectedNode.uid, { callActivityProcessKey: e.target.value })} 
                   className={inputClassName} 
                   placeholder="e.g. child-process" 
                 />
                 <p className="text-[10px] text-slate-400 mt-1 leading-tight">The key of the process definition to invoke as a subprocess.</p>
               </div>
               
               <div className="flex items-center gap-2 bg-slate-50 border border-slate-200 rounded-md px-3 py-2.5">
                 <input 
                   type="checkbox" 
                   id="propagate-all" 
                   checked={selectedNode.data.propagateAllVariables || false}
                   onChange={e => onUpdateNode(selectedNode.uid, { propagateAllVariables: e.target.checked })}
                   className="w-4 h-4 cursor-pointer rounded border-slate-300 text-blue-600"
                 />
                 <label htmlFor="propagate-all" className="text-xs text-slate-700 cursor-pointer flex-1">Propagate All Variables</label>
                 <FileCode className="w-3.5 h-3.5 text-slate-400" />
               </div>
               <p className="text-[10px] text-slate-400 leading-tight">If enabled, all process variables will be copied to the child process (explicit mappings are ignored).</p>
             </div>

             <div className="px-4 border-t border-slate-50 pt-4">
               {renderVarList('Input Variable Mapping', 'inputVariables', <LogIn className="w-3.5 h-3.5 text-blue-500" />, 'Parent Variable Name')}
               {renderVarList('Output Variable Mapping', 'outputVariables', <LogOut className="w-3.5 h-3.5 text-green-500" />, 'Child Variable Name')}
             </div>
           </div>
        )}
        {selectedNode.type === 'agent-process-call' && (
           <div className="border-t border-slate-100 pt-6 space-y-6">
             <div className="px-4">
               <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider flex items-center gap-2">
                 <Bot className="w-4 h-4 text-cyan-600" /> Agent Process Invocation
               </label>
               <p className="text-[10px] text-slate-400 mt-1">Call an agentic orchestration from a deterministic BPM process.</p>
             </div>

             <div className="px-4 space-y-4">
               <div>
                 <label className="block text-[10px] text-slate-400 mb-2 font-bold">AGENT PROCESS KEY</label>
                 <input
                   type="text"
                   value={selectedNode.data.agentProcessKey || ''}
                   onChange={e => onUpdateNode(selectedNode.uid, { agentProcessKey: e.target.value })}
                   className={inputClassName}
                   placeholder="e.g. customer-support-resolution"
                 />
                 <p className="text-[10px] text-slate-400 mt-1 leading-tight">The runtime always invokes the latest deployed version for this agent process key.</p>
               </div>

               <div>
                 <label className="block text-[10px] text-slate-400 mb-2 font-bold">GOAL OVERRIDE</label>
                 <textarea
                   value={selectedNode.data.agentGoalOverride || ''}
                   onChange={e => onUpdateNode(selectedNode.uid, { agentGoalOverride: e.target.value })}
                   className={`${inputClassName} h-24 resize-none`}
                   placeholder="Optional runtime goal or prompt for this invocation"
                 />
               </div>

               <div className="grid grid-cols-2 gap-3">
                 <label className="flex items-center gap-2 bg-slate-50 border border-slate-200 rounded-md px-3 py-2.5">
                   <input
                     type="checkbox"
                     checked={selectedNode.data.agentWaitForCompletion !== false}
                     onChange={e => onUpdateNode(selectedNode.uid, { agentWaitForCompletion: e.target.checked })}
                     className="w-4 h-4 cursor-pointer rounded border-slate-300 text-blue-600"
                   />
                   <span className="text-xs text-slate-700 cursor-pointer flex-1">Wait for completion</span>
                 </label>
                 <div>
                   <label className="block text-[10px] text-slate-400 mb-1 font-bold">TIMEOUT</label>
                   <input
                     type="number"
                     min={1}
                     step={1}
                     value={selectedNode.data.agentTimeoutValue ?? ''}
                     onChange={e => onUpdateNode(selectedNode.uid, { agentTimeoutValue: e.target.value ? Number(e.target.value) : null })}
                     className={inputClassName}
                     placeholder="5"
                   />
                 </div>
               </div>
               <div>
                 <label className="block text-[10px] text-slate-400 mb-1 font-bold">TIMEOUT UNIT</label>
                 <select
                   value={selectedNode.data.agentTimeoutUnit || 'MINUTES'}
                   onChange={e => onUpdateNode(selectedNode.uid, { agentTimeoutUnit: e.target.value as 'SECONDS' | 'MINUTES' | 'HOURS' | 'DAYS' })}
                   className={inputClassName}
                 >
                   <option value="SECONDS">Seconds</option>
                   <option value="MINUTES">Minutes</option>
                   <option value="HOURS">Hours</option>
                   <option value="DAYS">Days</option>
                 </select>
               </div>
             </div>

             <div className="px-4 border-t border-slate-50 pt-4">
               {renderVarList('Invocation Inputs', 'inputVariables', <LogIn className="w-3.5 h-3.5 text-blue-500" />, 'Agent Input Name')}
               {renderVarList('Invocation Outputs', 'outputVariables', <LogOut className="w-3.5 h-3.5 text-green-500" />, 'Agent Output Name')}
             </div>
           </div>
        )}
        {selectedNode.type === 'business-rule-task' && <BusinessRuleTaskEditor data={selectedNode.data} onChange={data => onUpdateNode(selectedNode.uid, data)} />}
        {selectedNode.type === 'code-task' && (
           <div className="border-t border-slate-100 pt-6 space-y-6">
             <div className="px-4">
               <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider flex items-center gap-2">
                 <Code className="w-4 h-4 text-indigo-600" /> Code Task Configuration
               </label>
               <p className="text-[10px] text-slate-400 mt-1">Execute Java methods from uploaded JAR files. Configure JAR and method selection separately.</p>
             </div>
             
             <div className="px-4 space-y-4">
               <div className="bg-indigo-50 border border-indigo-100 p-2 rounded flex items-center gap-2">
                 <Info className="w-3 h-3 text-indigo-500" />
                 <span className="text-[10px] text-indigo-700 font-medium">Code Task configuration is managed via the Code Task panel in the Admin UI.</span>
               </div>
             </div>

             <div className="px-4 border-t border-slate-50 pt-4">
               {renderVarList('Input Variable Mapping', 'inputVariables', <LogIn className="w-3.5 h-3.5 text-blue-500" />)}
               {renderVarList('Output Variable Mapping', 'outputVariables', <LogOut className="w-3.5 h-3.5 text-green-500" />)}
             </div>
           </div>
        )}
        {selectedNode.type === 'ai-task' && (
          <div className="border-t border-slate-100 pt-6 space-y-6">
            <div className="px-4">
              <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider flex items-center gap-2">
                <Brain className="w-4 h-4 text-pink-600" /> AI Task Configuration
              </label>
              <p className="text-[10px] text-slate-400 mt-1">Send prompts to AI providers and store responses in process variables.</p>
            </div>

            {/* Provider & Model Config */}
            <div className="px-4">
              <AIProviderConfigForm
                providerId={selectedNode.data.aiProviderId}
                modelName={selectedNode.data.aiModelName}
                credentialId={selectedNode.data.aiCredentialId}
                credentialRefName={selectedNode.data.aiCredentialRefName}
                endpoint={selectedNode.data.aiEndpoint}
                availableCredentials={availableCredentials}
                onProviderChange={(id) => onUpdateNode(selectedNode.uid, { aiProviderId: id })}
                onModelChange={(model) => onUpdateNode(selectedNode.uid, { aiModelName: model })}
                onCredentialChange={(id) => onUpdateNode(selectedNode.uid, { aiCredentialId: id })}
                onEndpointChange={(ep) => onUpdateNode(selectedNode.uid, { aiEndpoint: ep })}
              />
            </div>

            {/* Prompt Template */}
            <div className="px-4">
              <PromptEditor
                userPrompt={selectedNode.data.aiUserPrompt}
                systemPrompt={selectedNode.data.aiSystemPrompt}
                promptTemplate={selectedNode.data.aiPromptTemplate}
                processVariables={processVariables}
                onUserPromptChange={(prompt) => onUpdateNode(selectedNode.uid, { aiUserPrompt: prompt })}
                onSystemPromptChange={(prompt) => onUpdateNode(selectedNode.uid, { aiSystemPrompt: prompt })}
                onPromptTemplateChange={(template) => onUpdateNode(selectedNode.uid, { aiPromptTemplate: template })}
              />
            </div>

            {/* Tuning Parameters */}
            <div className="px-4">
              <AITuningPanel
                tuningParams={selectedNode.data.aiTuningParams}
                onTuningParamsChange={(params) => onUpdateNode(selectedNode.uid, { aiTuningParams: params })}
              />
            </div>

            {/* Output Variable */}
            <div className="px-4 space-y-3">
              <label className="block text-xs font-semibold text-slate-500 uppercase tracking-wider">Response Output</label>
              <div>
                <label className="block text-[10px] text-slate-400 mb-1 font-bold">OUTPUT VARIABLE</label>
                <select
                  value={selectedNode.data.aiOutputVariable || ''}
                  onChange={(e) => onUpdateNode(selectedNode.uid, { aiOutputVariable: e.target.value })}
                  className={inputClassName}
                >
                  <option value="">-- Select or create variable --</option>
                  {processVariables.map(v => (
                    <option key={v.id} value={v.name}>{v.name}</option>
                  ))}
                </select>
                <p className="text-[10px] text-slate-400 mt-1 leading-tight">The AI response will be stored in this process variable.</p>
              </div>
            </div>
          </div>
        )}
        </>
        )}
      </div>
    </div>
  );
};
