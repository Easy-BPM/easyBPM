package com.easy.bpm.service.process.tokens

import com.easy.bpm.enum.NodeType
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.service.process.ProcessVariableManager
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** Durable admission for new regular, message, and model-2 child process occurrences. */
@Service
class OccurrenceProcessAdmission(
    private val mapper: ObjectMapper,
    private val variables: ProcessVariableManager,
    private val ledger: ExecutionTokenLedger,
    private val work: OccurrenceWorkStore
) {
    fun validateDefinition(definition: com.fasterxml.jackson.databind.JsonNode) = OccurrenceGraphSupport.requireSupported(definition)

    /** Initializes a new regular or message-start instance with a durable start-event occurrence. */
    @Transactional
    fun initializeStart(instance: ProcessInstance, startNodeId: String? = null): UUID {
        if (instance.executionModelVersion != 2 || instance.parentInstanceId != null) throw TokenLedgerException("INVALID_START_ADMISSION")
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper)
        validateDefinition(definition)
        val starts = definition.path("nodes").filter { NodeType.fromString(it.path("type").asText()) in setOf(NodeType.StartEvent, NodeType.MessageStartEvent) }
        val start = (if (startNodeId == null) starts.firstOrNull { NodeType.fromString(it.path("type").asText()) == NodeType.StartEvent }
            else starts.singleOrNull { it.path("id").asText() == startNodeId }) ?: throw TokenLedgerException("INVALID_GRAPH")
        val nodeId = start.path("id").asText()
        if (!validTokenIdentifier(nodeId)) throw TokenLedgerException("INVALID_GRAPH")
        val operation = UUID.randomUUID()
        val initialized = ledger.initialize(instance.id, operation, listOf(TokenDestination(nodeId, null)))
        if (initialized.tokenIds.size != 1) throw TokenLedgerException("INVALID_START_ADMISSION")
        instance.currentNode = listOf(nodeId)
        instance.nodeHistory = listOf(nodeId)
        work.schedule(instance.id, initialized.tokenIds.single(), UUID.randomUUID(), "EXECUTE")
        return operation
    }

    @Transactional
    fun initializeChildVariables(instance: ProcessInstance) {
        if (instance.executionModelVersion != 2 || instance.parentInstanceId == null) throw TokenLedgerException("INVALID_CHILD_ADMISSION")
        variables.initializeProcessVariables(instance, BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper))
    }

    @Transactional
    fun prepareChild(instance: ProcessInstance) {
        if (instance.executionModelVersion != 2 || instance.parentInstanceId == null) throw TokenLedgerException("INVALID_CHILD_ADMISSION")
        val definition = BpmnXmlCodec.parseDefinition(instance.processDefinition.definitionJson, mapper)
        validateDefinition(definition)
        val start = definition.path("nodes").firstOrNull { NodeType.fromString(it.path("type").asText()) == NodeType.StartEvent }
            ?: throw TokenLedgerException("INVALID_GRAPH")
        val nodeId = start.path("id").asText()
        if (!validTokenIdentifier(nodeId)) throw TokenLedgerException("INVALID_GRAPH")
        val operation = UUID.randomUUID()
        val result = ledger.initialize(instance.id, operation, listOf(TokenDestination(nodeId, null)))
        if (result.tokenIds.size != 1) throw TokenLedgerException("INVALID_CHILD_ADMISSION")
        instance.currentNode = listOf(nodeId)
        instance.nodeHistory = listOf(nodeId)
        work.schedule(instance.id, result.tokenIds.single(), UUID.randomUUID(), "EXECUTE")
        work.markingChanged(instance.id)
    }
}
