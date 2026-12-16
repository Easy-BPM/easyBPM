export interface InclusiveGatewayFlowRef {
  id: string;
  condition?: string | null;
}

export interface InclusiveGatewayRoutingIssue {
  message: string;
  flowId?: string;
}

export function validateInclusiveGatewayRouting(
  gatewayId: string,
  defaultFlowId: string | undefined,
  outgoingFlows: InclusiveGatewayFlowRef[]
): InclusiveGatewayRoutingIssue[] {
  const issues: InclusiveGatewayRoutingIssue[] = [];
  const defaultFlow = defaultFlowId ? outgoingFlows.find(flow => flow.id === defaultFlowId) : undefined;

  if (defaultFlowId && !defaultFlow) {
    issues.push({ message: `Inclusive gateway ${gatewayId} default flow must reference one of its outgoing sequence-flow IDs.` });
  } else if (defaultFlow?.condition?.trim()) {
    issues.push({
      message: `Default flow ${defaultFlow.id} on inclusive gateway ${gatewayId} cannot have a condition expression.`,
      flowId: defaultFlow.id
    });
  }

  outgoingFlows.forEach(flow => {
    const expression = (flow.condition || '').trim();
    const variableReferences = expression.match(/\$\{[^}]*\}/g) || [];
    const variableReferenceCount = (expression.match(/\$\{/g) || []).length;
    if (expression && (variableReferenceCount !== variableReferences.length || variableReferences.some(reference => /^\$\{\s*\}$/.test(reference)))) {
      issues.push({
        message: `Condition on flow ${flow.id} is malformed. Check that every variable expression uses a non-empty, closed \${...} reference.`,
        flowId: flow.id
      });
    }
  });

  return issues;
}
