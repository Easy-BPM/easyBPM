import {EasyBpmClient,EasyBpmError,type JsonObject} from '@easy-bpm/client';

/** Call from your backend service; your vault/session service supplies the credential. */
export async function startAndTrack(baseUrl: string, bearer: () => Promise<string>, processKey: string, variables: JsonObject) {
  const client = new EasyBpmClient({baseUrl,bearer,timeoutMs:30_000});
  try {
    const started = await client.startProcess(processKey,variables);
    return await client.getProcess(started.id);
  } catch(error) {
    if (error instanceof EasyBpmError && error.outcome === 'unknown') {
      // Reconcile using known IDs/business records. Do not automatically repeat start.
      throw error;
    }
    throw error;
  }
}

export async function reviewTask(client: EasyBpmClient, taskId: number) {
  await client.claimTask(taskId);
  await client.saveTaskDraft(taskId,{approved:false,notes:{checks:[true,null]}});
  return client.completeTask(taskId,{approved:true});
}

export async function deliverReply(client: EasyBpmClient, stableEventId: string, correlationKey: string) {
  return client.publishMessage({messageId:stableEventId,messageName:'reply',correlationKey,variables:{received:true}});
}
