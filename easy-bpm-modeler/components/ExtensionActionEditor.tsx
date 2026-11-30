import React, { useEffect, useMemo, useRef, useState } from 'react';
import type { ExtensionActionMetadata, ExtensionDescriptor, ExtensionSummary, NodeData, ProcessVariable, TaskVariable } from '../types';
import type { AvailableCredential } from '../services/processService';
import { fetchExtensionDescriptor, getExtensionContextKey, listExtensions, subscribeExtensionContext } from '../services/extensionService';
import { applyHttpAction, compileExtensionBody, isExtensionMetadata, supportedHttpAction, validateExtensionAction } from '../utils/extensionActions';

const field = 'w-full rounded border border-[var(--modeler-border)] bg-[var(--modeler-input-bg)] px-2 py-1.5 text-xs text-[var(--modeler-text)] disabled:opacity-50';
const button = 'rounded border border-[var(--modeler-border)] px-2 py-1.5 text-xs disabled:opacity-50';
const valueTypes = ['string', 'number', 'boolean', 'json'] as const;
const replaceWarning = 'Replace this task’s API endpoint, method, body, authentication and response mappings with the selected Action defaults?';
type CatalogEntry = { summary: ExtensionSummary; descriptor?: ExtensionDescriptor; unavailable?: boolean };
type Selection = { descriptor: ExtensionDescriptor; actionId: string };

/** Authoring-only HTTP adapter. Catalog metadata never executes code in this component. */
export const ExtensionActionEditor: React.FC<{
  data: NodeData;
  variables: ProcessVariable[];
  availableCredentials?: AvailableCredential[];
  onChange: (patch: Partial<NodeData>) => void;
}> = ({ data, variables, availableCredentials = [], onChange }) => {
  const [context, setContext] = useState(getExtensionContextKey);
  const [catalog, setCatalog] = useState<CatalogEntry[]>([]);
  const [loading, setLoading] = useState(true);
  const [catalogError, setCatalogError] = useState<string | null>(null);
  const [verificationError, setVerificationError] = useState<string | null>(null);
  const [verified, setVerified] = useState<ExtensionDescriptor | null>(null);
  const [selection, setSelection] = useState<Selection | null>(null);
  const [query, setQuery] = useState('');
  const [retry, setRetry] = useState(0);
  const [notice, setNotice] = useState('');
  const [authDraft, setAuthDraft] = useState<string | null>(null);
  const catalogRequest = useRef(0);
  const verificationRequest = useRef(0);
  const metadata = isExtensionMetadata(data.extensionAction) ? data.extensionAction : null;
  const hasAction = data.extensionAction !== undefined;
  const reference = metadata ? `${metadata.extensionId}@${metadata.extensionVersion}/${metadata.actionId}` : '';
  useEffect(() => { setAuthDraft(null); }, [reference, context]);

  useEffect(() => subscribeExtensionContext(() => {
    catalogRequest.current++;
    verificationRequest.current++;
    setContext(getExtensionContextKey());
    setVerified(null);
    setSelection(null);
    setCatalog([]);
    setNotice('');
  }), []);

  useEffect(() => {
    const request = ++catalogRequest.current;
    const current = () => request === catalogRequest.current && context === getExtensionContextKey();
    setLoading(true); setCatalogError(null); setCatalog([]); setSelection(null);
    void listExtensions().then(async summaries => {
      const entries = await Promise.all(summaries.map(async summary => {
        try { return { summary, descriptor: await fetchExtensionDescriptor(summary.id, summary.version) }; }
        catch { return { summary, unavailable: true }; }
      }));
      if (!current()) return;
      setCatalog(entries);
      if (entries.some(entry => entry.unavailable)) setCatalogError('Some exact Action versions could not be loaded. Reconnect and retry; existing settings are retained.');
    }).catch(() => {
      if (current()) setCatalogError('Actions catalog unavailable or access denied. Sign in with Modeler/Admin access, check the backend and retry.');
    }).finally(() => { if (current()) setLoading(false); });
    return () => { catalogRequest.current++; };
  }, [context, retry]);

  useEffect(() => {
    const request = ++verificationRequest.current;
    const current = () => request === verificationRequest.current && context === getExtensionContextKey();
    setVerified(null); setVerificationError(null);
    if (!metadata) return;
    void fetchExtensionDescriptor(metadata.extensionId, metadata.extensionVersion).then(descriptor => {
      if (!current()) return;
      const reason = supportedHttpAction(descriptor, metadata.actionId);
      if (reason) setVerificationError(reason);
      else setVerified(descriptor);
    }).catch(() => {
      if (current()) setVerificationError('Exact Action version unavailable or access denied. Reconnect and retry, or detach to retain ordinary HTTP settings.');
    });
    return () => { verificationRequest.current++; };
  }, [reference, context, retry]);

  const errors = useMemo(() => hasAction ? validateExtensionAction(data, variables) : [], [data, variables, hasAction]);
  const canEdit = !!metadata && !!verified && context === getExtensionContextKey();
  const selectedAction = selection?.descriptor.actions.find(action => action.id === selection.actionId);
  const selectionReason = selection ? supportedHttpAction(selection.descriptor, selection.actionId) : null;
  const sameSelection = !!selection && !!metadata && selection.descriptor.id === metadata.extensionId && selection.descriptor.version === metadata.extensionVersion && selection.actionId === metadata.actionId;
  const displayLabel = (id: string, fallback: string) => verified?.actions.find(action => action.id === metadata?.actionId)?.configuration.find(item => item.id === id)?.label || fallback;
  const displayHelp = (id: string) => {
    const help = verified?.actions.find(action => action.id === metadata?.actionId)?.configuration.find(item => item.id === id)?.help;
    return help ? <p className="text-xs text-[var(--modeler-text-muted)]">{help}</p> : null;
  };
  const fieldErrors = (prefix: string) => errors.filter(error => error.startsWith(prefix)).map((error, index) => <p key={`${prefix}-${index}`} className="text-xs text-red-600">{error}</p>);
  const compatibleVariables = (type: string) => variables.filter(variable => type === 'json' || variable.type === type);
  const updateMetadata = (patch: Partial<ExtensionActionMetadata>) => {
    if (!metadata || !canEdit) return;
    const next = { ...metadata, ...patch };
    const compiled = compileExtensionBody(next, variables);
    onChange({ extensionAction: next, ...(compiled.errors.length ? {} : { body: compiled.body }) });
    setNotice('');
  };
  const switchBodyMode = (mode: 'json' | 'members') => {
    if (!metadata || mode === metadata.bodyMode) return;
    const hasContent = (metadata.bodyDraft || '').length > 0 || !!metadata.bodyVariable || (metadata.inputBindings || []).length > 0;
    if (hasContent && !window.confirm('Switch body mode? The current draft is retained, but the other mode becomes the executable request body.')) return;
    updateMetadata({ bodyMode: mode });
  };
  const updateMember = (index: number, patch: Partial<NonNullable<ExtensionActionMetadata['inputBindings']>[number]>) => {
    if (!metadata) return;
    updateMetadata({ inputBindings: (metadata.inputBindings || []).map((member, i) => i === index ? { ...member, ...patch } : member) });
  };
  const updateOutput = (index: number, patch: Partial<TaskVariable>) => onChange({ outputVariables: (data.outputVariables || []).map((output, i) => i === index ? { ...output, ...patch } : output) });
  const updateAuthReference = (value: string) => {
    if (!metadata || !canEdit) return;
    const valid = (data.apiAuthType === 'basic' ? /^\$[A-Za-z_][A-Za-z0-9_]*$/ : /^(@secret:[A-Za-z][A-Za-z0-9_-]{1,99}|\$[A-Za-z_][A-Za-z0-9_]*)$/).test(value);
    setAuthDraft(value);
    onChange({ extensionAction: { ...metadata, authRefInvalid: !valid }, ...(valid ? { apiAuthRef: value } : {}) });
  };
  const apply = () => {
    if (!selection || selectionReason || context !== getExtensionContextKey()) return;
    if (sameSelection) { setNotice('Current Action values retained. Use Reset Action only when you want to replace them.'); return; }
    const configured = hasAction || !!data.apiEndpoint || !!data.body || !!data.apiAuthRef || !!data.outputVariables?.length || !!data.method && data.method !== 'GET';
    if (configured && !window.confirm(replaceWarning)) return;
    setAuthDraft(null); onChange(applyHttpAction(data)); setNotice('HTTP Action applied. Configure the endpoint and request before deployment.');
  };
  const detach = () => {
    if (!window.confirm('Detach this Action? Keep the current materialized HTTP settings and response mappings and remove Action authoring metadata.')) return;
    setAuthDraft(null); onChange({ extensionAction: undefined });
    setNotice('Action detached. Current HTTP settings and response mappings retained.');
  };
  const recompile = () => {
    if (!metadata || !canEdit) return;
    const compiled = compileExtensionBody(metadata, variables);
    if (compiled.errors.length) return;
    if (!window.confirm('Recompile this Action body from the saved draft? This explicitly replaces the current materialized request body.')) return;
    onChange({ body: compiled.body, apiBodyEncoding: 'json' }); setNotice('Action body recompiled from the saved draft.');
  };

  return <section className="space-y-4 border-t border-[var(--modeler-border)] p-4 text-[var(--modeler-text)]" aria-label="Extension Actions">
    <h3 className="text-sm font-semibold">Actions</h3>
    <p className="text-xs text-[var(--modeler-text-muted)]">Choose an exact, approved Action version. HTTP Actions configure the existing API task; no integration runs from this editor.</p>
    <label className="block text-xs">Search Actions<input aria-label="Search Actions" className={field} value={query} onChange={event => setQuery(event.target.value)} placeholder="Extension or Action name" /></label>
    {loading && <p role="status" className="text-xs">Loading Actions catalog…</p>}
    {catalogError && <p role="alert" className="text-xs text-red-600">{catalogError}</p>}
    <button type="button" className={button} onClick={() => setRetry(value => value + 1)}>Retry Actions catalog</button>
    {!loading && !catalogError && catalog.length === 0 && <p className="text-xs">No Actions are installed on this backend.</p>}
    <div className="space-y-2" aria-label="Available Actions">
      {catalog.flatMap(entry => {
        const extension = entry.descriptor;
        const needle = query.trim().toLocaleLowerCase();
        if (!extension) return !needle || `${entry.summary.id} ${entry.summary.name}`.toLocaleLowerCase().includes(needle) ? [<div key={`${entry.summary.id}@${entry.summary.version}`} className="text-xs"><span>{entry.summary.name} · {entry.summary.version}</span><p>Exact descriptor unavailable. Retry to inspect Actions.</p></div>] : [];
        return extension.actions.filter(action => `${extension.id} ${extension.name} ${extension.description || ''} ${action.id} ${action.name} ${action.description || ''}`.toLocaleLowerCase().includes(needle)).map(action => {
          const reason = supportedHttpAction(extension, action.id);
          const selected = selection?.descriptor.id === extension.id && selection.descriptor.version === extension.version && selection.actionId === action.id;
          return <div key={`${extension.id}@${extension.version}/${action.id}`} className="rounded border border-[var(--modeler-border)] p-2 text-xs space-y-1">
            <button type="button" className={`${button} w-full text-left`} aria-pressed={selected} disabled={!!reason} onClick={() => { setSelection({ descriptor: extension, actionId: action.id }); setNotice(''); }}>{action.name} · {extension.name} {extension.version}</button>
            <p className="break-all">{extension.id} / {action.id}</p>
            {action.description && <p>{action.description}</p>}
            <p>{reason || 'Supported HTTP Action'}</p>
          </div>;
        });
      })}
      {!loading && catalog.length > 0 && query.trim() && !catalog.some(entry => entry.descriptor?.actions.some(action => `${entry.descriptor!.id} ${entry.descriptor!.name} ${entry.descriptor!.description || ''} ${action.id} ${action.name} ${action.description || ''}`.toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()))) && <p className="text-xs">No Actions match your search.</p>}
    </div>
    {selection && selectedAction && <div className="space-y-2 text-xs" aria-label="Selected Action">
      <p>Selected: {selection.descriptor.id}@{selection.descriptor.version} / {selectedAction.id}</p>
      <button type="button" className={button} disabled={!!selectionReason} onClick={apply}>{sameSelection ? 'Retain current Action values' : 'Apply Action'}</button>
    </div>}
    {notice && <p role="status" className="text-xs">{notice}</p>}
    {hasAction && <div className="space-y-3" aria-label="Current Action configuration">
      <p className="text-xs break-all">Current Action: {reference || 'Unsupported saved metadata'}</p>
      {!metadata && <p role="alert" className="text-xs text-red-600">Saved Action metadata is unsupported. It remains preserved for save/export. Detach explicitly to use ordinary HTTP settings.</p>}
      {metadata && !canEdit && <p role="status" className="text-xs">Guided editing is disabled until this exact Action version is verified. Drafts and HTTP settings are retained for offline save/export.</p>}
      {verificationError && <p role="alert" className="text-xs text-red-600">{verificationError}</p>}
      <div className="flex flex-wrap gap-2">
        <button type="button" className={button} onClick={detach}>Detach Action</button>
        <button type="button" className={button} disabled={!canEdit} onClick={() => { if (window.confirm(replaceWarning)) { onChange(applyHttpAction(data)); setNotice('Action reset to defaults.'); } }}>Reset Action</button>
        <button type="button" className={button} disabled={!canEdit || !metadata || compileExtensionBody(metadata, variables).errors.length > 0} onClick={recompile}>Recompile Action body</button>
      </div>
      {metadata && <fieldset disabled={!canEdit} className="space-y-3">
        <legend className="text-xs font-semibold">HTTP Action settings</legend>
        <label className="block text-xs">{displayLabel('endpoint', 'Endpoint')}<input aria-label="Action endpoint" className={field} value={data.apiEndpoint || ''} onChange={event => onChange({ apiEndpoint: event.target.value })} placeholder="https://service.example/path" /></label>
        {displayHelp('endpoint')}
        {fieldErrors('Endpoint:')}
        <label className="block text-xs">Insert URL variable<select aria-label="Insert Action URL variable" className={field} value="" onChange={event => { if (event.target.value) onChange({ apiEndpoint: `${data.apiEndpoint || ''}{{${event.target.value}}}` }); }}><option value="">Choose declared variable</option>{variables.map(variable => <option key={variable.id} value={variable.name}>{variable.name}</option>)}</select></label>
        <p className="text-xs text-[var(--modeler-text-muted)]">URL variables are encoded by the existing runtime. Keep scheme and host literal.</p>
        <label className="block text-xs">{displayLabel('method', 'Method')}<select aria-label="Action method" className={field} value={data.method || ''} onChange={event => onChange({ method: event.target.value as NodeData['method'] })}><option value="">Select method</option>{['GET', 'POST', 'PUT', 'DELETE'].map(method => <option key={method}>{method}</option>)}</select></label>
        {displayHelp('method')}
        {fieldErrors('Method:')}
        <label className="block text-xs">Authentication mode<select aria-label="Action authentication mode" className={field} value={data.apiAuthType || 'none'} onChange={event => onChange({ apiAuthType: event.target.value as NodeData['apiAuthType'] })}>{['none', 'bearer', 'basic', 'apikey'].map(mode => <option key={mode}>{mode}</option>)}</select></label>
        {(data.apiAuthType || 'none') !== 'none' && <>
          {data.apiAuthType !== 'basic' && availableCredentials.length > 0 && <label className="block text-xs">Available workspace credential reference<select aria-label="Available Action credential" className={field} value="" onChange={event => { if (event.target.value) updateAuthReference(event.target.value); }}><option value="">Choose workspace reference</option>{availableCredentials.map(credential => <option key={credential.id} value={credential.reference}>{credential.name}</option>)}</select></label>}
          <label className="block text-xs">{displayLabel('auth-reference', 'Authentication reference')}<input aria-label="Action credential reference" className={field} value={authDraft ?? data.apiAuthRef ?? ''} onChange={event => updateAuthReference(event.target.value)} placeholder={data.apiAuthType === 'basic' ? '$ENV_PREFIX' : '@secret:NAME or $ENV_NAME'} /></label>
          {metadata.authRefInvalid && <p role="alert" className="text-xs text-red-600">Invalid credential text is not saved or exported. Enter a valid reference; the previous saved reference is retained.</p>}
          {displayHelp('auth-reference')}
          <p className="text-xs text-[var(--modeler-text-muted)]">{data.apiAuthType === 'basic' ? 'Use $ENV_PREFIX only. The worker reads ENV_PREFIX_USERNAME and ENV_PREFIX_PASSWORD; workspace @secret references are not supported for Basic authentication.' : 'Use a workspace @secret:NAME or $ENV_NAME reference only. Credentials are resolved at execution; do not enter credential values.'}</p>
        </>}
        {data.apiAuthType === 'apikey' && <>
          <label className="block text-xs">API key location<select aria-label="Action API key location" className={field} value={data.apiAuthIn || 'header'} onChange={event => onChange({ apiAuthIn: event.target.value as 'header' | 'query' })}><option value="header">Header</option><option value="query">Query</option></select></label>
          <label className="block text-xs">API key name<input aria-label="Action API key name" className={field} value={data.apiAuthKey || ''} onChange={event => onChange({ apiAuthKey: event.target.value })} /></label>
        </>}
        {fieldErrors('Authentication:')}
        <label className="block text-xs">{displayLabel('body', 'Body')} mode<select aria-label="Action body mode" className={field} value={metadata.bodyMode} onChange={event => switchBodyMode(event.target.value as 'json' | 'members')}><option value="json">JSON body</option><option value="members">Guided object members</option></select></label>
        {displayHelp('body')}
        {metadata.bodyMode === 'json' ? <>
          <label className="block text-xs">Body source<select aria-label="Action body source" className={field} value={metadata.bodySource || 'static'} onChange={event => updateMetadata({ bodySource: event.target.value as 'static' | 'variable' })}><option value="static">Static JSON literal</option><option value="variable">Whole process variable</option></select></label>
          {metadata.bodySource === 'variable' ? <label className="block text-xs">Body variable<select aria-label="Action body variable" className={field} value={metadata.bodyVariable || ''} onChange={event => updateMetadata({ bodyVariable: event.target.value })}><option value="">Choose declared variable</option>{variables.map(variable => <option key={variable.id} value={variable.name}>{variable.name} ({variable.type})</option>)}</select></label> : <label className="block text-xs">JSON body<textarea aria-label="Action JSON body" rows={5} className={field} value={metadata.bodyDraft ?? ''} onChange={event => updateMetadata({ bodyDraft: event.target.value })} placeholder="{}" /></label>}
          {fieldErrors('Body:')}
        </> : <div className="space-y-2">
          <p className="text-xs">Static values keep their declared JSON type. Variable bindings use current execution values.</p>
          {(metadata.inputBindings || []).map((member, index) => <div key={member.id} className="rounded border border-[var(--modeler-border)] p-2 space-y-2">
            <label className="block text-xs">Member {index + 1} name<input aria-label={`Action member ${index + 1} name`} className={field} value={member.name} onChange={event => updateMember(index, { name: event.target.value })} /></label>
            <label className="block text-xs">Type<select aria-label={`Action member ${index + 1} type`} className={field} value={member.type} onChange={event => updateMember(index, { type: event.target.value as typeof member.type })}>{valueTypes.map(type => <option key={type}>{type}</option>)}</select></label>
            <label className="block text-xs">Source<select aria-label={`Action member ${index + 1} source`} className={field} value={member.source} onChange={event => updateMember(index, { source: event.target.value as 'static' | 'variable' })}><option value="static">Static value</option><option value="variable">Process variable</option></select></label>
            <label className="block text-xs">Value{member.source === 'variable' ? <select aria-label={`Action member ${index + 1} value`} className={field} value={member.value} onChange={event => updateMember(index, { value: event.target.value })}><option value="">Choose compatible variable</option>{compatibleVariables(member.type).map(variable => <option key={variable.id} value={variable.name}>{variable.name}</option>)}</select> : <textarea aria-label={`Action member ${index + 1} value`} rows={2} className={field} value={member.value} onChange={event => updateMember(index, { value: event.target.value })} />}</label>
            {fieldErrors(`Request member ${index + 1}:`)}
            <button type="button" className={button} onClick={() => updateMetadata({ inputBindings: (metadata.inputBindings || []).filter((_, i) => i !== index) })}>Remove Action member {index + 1}</button>
          </div>)}
          <button type="button" className={button} onClick={() => updateMetadata({ inputBindings: [...(metadata.inputBindings || []), { id: crypto.randomUUID(), name: '', type: 'string', source: 'static', value: '' }] })}>Add Action member</button>
        </div>}
        <div className="space-y-2">
          <h4 className="text-xs font-semibold">Response mappings</h4>
          {(data.outputVariables || []).map((output, index) => <div key={output.id} className="rounded border border-[var(--modeler-border)] p-2 space-y-2">
            <label className="block text-xs">Response JSON path<input aria-label={`Action response ${index + 1} path`} className={field} value={output.name} onChange={event => updateOutput(index, { name: event.target.value })} placeholder="data.id" /></label>
            <label className="block text-xs">Declared type<select aria-label={`Action response ${index + 1} type`} className={field} value={output.type} onChange={event => updateOutput(index, { type: event.target.value as TaskVariable['type'] })}>{valueTypes.map(type => <option key={type}>{type}</option>)}</select></label>
            <label className="block text-xs">Target process variable<select aria-label={`Action response ${index + 1} variable`} className={field} value={output.value} onChange={event => updateOutput(index, { value: event.target.value, mappingType: 'variable' })}><option value="">Choose declared variable</option>{variables.filter(variable => variable.type === 'json' || variable.type === output.type).map(variable => <option key={variable.id} value={variable.name}>{variable.name}</option>)}</select></label>
            {fieldErrors(`Response mapping ${index + 1}:`)}
            <button type="button" className={button} onClick={() => onChange({ outputVariables: (data.outputVariables || []).filter((_, i) => i !== index) })}>Remove Action response {index + 1}</button>
          </div>)}
          <button type="button" className={button} onClick={() => onChange({ outputVariables: [...(data.outputVariables || []), { id: crypto.randomUUID(), name: '', type: 'string', mappingType: 'variable', value: '' }] })}>Add Action response mapping</button>
        </div>
      </fieldset>}
      {errors.length > 0 && <div role="alert" className="space-y-1 text-xs text-red-600" aria-label="Action configuration errors">{errors.map((error, index) => <p key={index}>{error}</p>)}</div>}
    </div>}
  </section>;
};
