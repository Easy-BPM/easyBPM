package com.easy.bpm.service.task

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.enum.NodeType
import com.easy.bpm.enum.TaskStatus
import com.easy.bpm.controller.data.TaskFilterOperator
import com.easy.bpm.controller.data.TaskResponseDto
import com.easy.bpm.controller.data.TaskSearchFilterDto
import com.easy.bpm.handler.AgentProcessCallHandler
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.model.task.Task
import com.easy.bpm.model.variable.ProcessVariable
import com.easy.bpm.model.variable.TaskVariable
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.repository.task.TaskRepository
import com.easy.bpm.repository.variable.HistoricTaskVariableRepository
import com.easy.bpm.repository.variable.ProcessVariableRepository
import com.easy.bpm.repository.variable.TaskVariableRepository
import com.easy.bpm.service.form.FormService
import com.easy.bpm.service.message.MessageSubscriptionService
import com.easy.bpm.service.metrics.MetricsService
import com.easy.bpm.service.process.ProcessTokenState
import com.easy.bpm.service.process.GatewayService
import com.easy.bpm.service.process.GatewayRoutingException
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import com.easy.bpm.service.process.handler.ProcessFailureHandler
import com.easy.bpm.service.variable.HistoricVariableArchiver
import com.easy.bpm.util.BpmnXmlCodec
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.security.access.AccessDeniedException
import java.time.LocalDateTime
import javax.script.ScriptEngineManager

@Service
class TaskService(
    private val taskRepository: TaskRepository,
    private val processInstanceRepository: ProcessInstanceRepository,
    private val processVariableRepository: ProcessVariableRepository,
    private val taskVariableRepository: TaskVariableRepository,
    private val historicTaskVariableRepository: HistoricTaskVariableRepository,
    private val formService: FormService,
    private val objectMapper: ObjectMapper
        ,
    private val rabbitPublisher: com.easy.bpm.messaging.RabbitPublisher,
    private val gatewayService: GatewayService,
    private val messageSubscriptionService: MessageSubscriptionService,
    private val metricsService: MetricsService,
    private val agentProcessCallHandler: AgentProcessCallHandler,
    private val timelineService: ProcessInstanceTimelineService,
    private val failureHandler: ProcessFailureHandler,
    private val historicVariableArchiver: HistoricVariableArchiver,
    private val executionEngine: com.easy.bpm.service.process.ProcessExecutionEngine,
    private val slaService: TaskSlaService? = null,
    private val occurrenceCompletion: com.easy.bpm.service.process.tokens.OccurrenceTaskCompletion? = null
) {

    private val taskSortableFields = setOf(
        "id",
        "processInstanceId",
        "title",
        "nodeId",
        "assignee",
        "status",
        "createdAt",
        "completedAt",
        "formId", "dueDate"
    )

    /* =========================
       TASK COMPLETION
     ========================= */

    @Transactional(dontRollbackOn = [TaskCompletionIncidentException::class])
    fun completeTask(taskId: Long, assignee: String, variables: Map<String, Any?>) {
        completeTask(taskId, assignee, emptySet(), variables)
    }

    @Transactional(dontRollbackOn = [TaskCompletionIncidentException::class])
    fun completeTask(taskId: Long, assignee: String, groups: Set<String>, variables: Map<String, Any?>) {
        val startTime = System.currentTimeMillis()

        if (occurrenceCompletion?.tryComplete(taskId, assignee, variables,
                authorize = { task -> authorizeTaskInteraction(task, assignee, groups) },
                apply = { task, instance, node ->
                    if (task.assignee != null && task.assignee != assignee) throw IllegalStateException("Task is assigned to another user")
                    if (task.assignee == null) task.assignee = assignee
                    persistTaskVariables(task, variables)
                    syncNoFormTaskVariablesToProcess(task, instance, variables)
                    applyTaskOutputs(task, node, instance)
                },
                finish = { task -> completeTaskEntity(task, assignee) }) == true) {
            metricsService.recordTaskCompleted()
            metricsService.recordTaskExecution(System.currentTimeMillis() - startTime)
            return
        }

        val task = getActiveTaskForUpdate(taskId)
        authorizeTaskInteraction(task, assignee, groups)
        if (task.assignee != null && task.assignee != assignee) {
            throw IllegalStateException("Task is assigned to another user")
        }
        if (task.assignee == null) {
            task.assignee = assignee
        }
        val instance = getProcessInstance(task.processInstanceId)

        val definition = parseDefinition(instance.processDefinition.definitionJson)
        val currentNode = findNode(definition, task.nodeId)

        // 1️⃣ Salvar dados do formulário como TASK VARIABLES
        persistTaskVariables(task, variables)
        syncNoFormTaskVariablesToProcess(task, instance, variables)

        // 2️⃣ OUTPUT mapping → TASK → PROCESS
        applyTaskOutputs(task, currentNode, instance)

        // 3️⃣ Resolver próximos nós
        val nextNodeIds = getNextNodes(currentNode, definition, instance)

        // 4️⃣ Atualizar Task
        completeTaskEntity(task, assignee)
        timelineService.record(
            processInstanceId = task.processInstanceId,
            nodeId = task.nodeId,
            eventType = ProcessInstanceEventType.TASK_COMPLETED,
            message = "Task '${task.title ?: task.nodeId}' completed.",
            actor = assignee,
            details = "taskId=${task.id}"
        )
        metricsService.recordTaskCompleted()
        val duration = System.currentTimeMillis() - startTime
        metricsService.recordTaskExecution(duration)

        // Publish TaskCompleted event (include provided variables)
        try {
            rabbitPublisher.publishTaskCompleted(
                mapOf(
                    "taskId" to task.id,
                    "processInstanceId" to task.processInstanceId,
                    "nodeId" to task.nodeId,
                    "assignee" to assignee,
                    "variables" to variables
                )
            )
        } catch (_: Exception) {
        }

        try {
            // 5️⃣ Atualizar instância
            advanceProcess(instance, nextNodeIds, definition, task.nodeId)

            // 6️⃣ Continuar execução
            executeNextSteps(nextNodeIds, instance, definition)
        } catch (ex: GatewayRoutingException) {
            val errorMessage = ex.message ?: "Gateway routing failed"
            failureHandler.failInstance(
                instance = instance,
                nodeId = ex.nodeId,
                errorMessage = errorMessage
            )
            throw TaskCompletionIncidentException(taskCompletionIncidentMessage(errorMessage), ex)
        } catch (ex: Exception) {
            val failedNodeId = instance.currentNode?.firstOrNull() ?: nextNodeIds.firstOrNull() ?: task.nodeId
            val failedNode = definition.get("nodes")?.find { it.get("id")?.asText() == failedNodeId }
            val failedNodeType = failedNode
                ?.get("type")
                ?.asText()
                ?.let(NodeType::fromString)
                ?: NodeType.UserTask
            val errorMessage = ex.message ?: ex.javaClass.simpleName
            failureHandler.failInstance(
                instance = instance,
                nodeId = failedNodeId,
                errorMessage = errorMessage,
                incidentSource = failureHandler.incidentSourceForNode(failedNodeType)
            )
            throw TaskCompletionIncidentException(taskCompletionIncidentMessage(errorMessage), ex)
        }
        // The shared engine records its own recoverable failure; keep that committed outcome.
        if (instance.status == ProcessStatus.FAILED) {
            val errorMessage = instance.errorMessage ?: "Process continuation failed"
            throw TaskCompletionIncidentException(taskCompletionIncidentMessage(errorMessage), IllegalStateException(errorMessage))
        }
    }

    /* =========================
       QUERY METHODS
     ========================= */

    fun getTasks(pageable: Pageable): Page<Task> {
        val startTime = System.currentTimeMillis()
        val result = taskRepository.findAll(sanitizeTaskPageable(pageable))
        val duration = System.currentTimeMillis() - startTime
        metricsService.recordTaskQueryDuration(duration)
        return result
    }

    fun getTaskById(id: Long): Task? {
        val startTime = System.currentTimeMillis()
        val result = taskRepository.findById(id).orElse(null)
        val duration = System.currentTimeMillis() - startTime
        metricsService.recordTaskQueryDuration(duration)
        return result
    }

    fun searchTasks(assignee: String?, status: TaskStatus?, pageable: Pageable): Page<Task> {
        val startTime = System.currentTimeMillis()
        val sanitizedPageable = sanitizeTaskPageable(pageable)
        val result = when {
            assignee != null && status != null ->
                taskRepository.findByAssigneeAndStatus(assignee, status, sanitizedPageable)

            assignee != null ->
                taskRepository.findByAssignee(assignee, sanitizedPageable)

            status != null ->
                taskRepository.findByStatus(status, sanitizedPageable)

            else -> taskRepository.findAll(sanitizedPageable)
        }
        val duration = System.currentTimeMillis() - startTime
        metricsService.recordTaskQueryDuration(duration)
        return result
    }

    fun searchTasks(filters: List<TaskSearchFilterDto>, pageable: Pageable, asOf: java.time.Instant = java.time.Instant.now()): Page<Task> {
        val startTime = System.currentTimeMillis()
        val result = taskRepository.findAll(
            TaskSearchSpecification.build(filters, objectMapper = objectMapper, asOf = asOf),
            sanitizeTaskPageable(pageable)
        )
        val duration = System.currentTimeMillis() - startTime
        metricsService.recordTaskQueryDuration(duration)
        return result
    }

    fun searchVisibleTasks(
        username: String,
        groups: Set<String>,
        filters: List<TaskSearchFilterDto>,
        pageable: Pageable,
        asOf: java.time.Instant = java.time.Instant.now()
    ): Page<Task> {
        val startTime = System.currentTimeMillis()
        val result = taskRepository.findAll(
            TaskSearchSpecification.build(
                filters = filters,
                visibleTo = TaskVisibility(username, groups),
                objectMapper = objectMapper,
                asOf = asOf
            ),
            sanitizeTaskPageable(pageable)
        )
        val duration = System.currentTimeMillis() - startTime
        metricsService.recordTaskQueryDuration(duration)
        return result
    }

    private fun sanitizeTaskPageable(pageable: Pageable): Pageable {
        val requestedOrders = pageable.sort
            .filter { it.property in taskSortableFields }
            .toList()
        val sanitizedOrders = if (requestedOrders.any { it.property == "dueDate" }) listOf(Sort.Order.asc("dueDateMissing")) + requestedOrders else requestedOrders

        val effectiveSort = if (sanitizedOrders.isNotEmpty()) {
            Sort.by(sanitizedOrders + if (sanitizedOrders.none { it.property == "id" }) listOf(Sort.Order.asc("id")) else emptyList())
        } else {
            Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"))
        }

        return if (pageable.isPaged) {
            PageRequest.of(pageable.pageNumber, pageable.pageSize, effectiveSort)
        } else {
            PageRequest.of(0, 100, effectiveSort)
        }
    }

    fun getTaskResponses(pageable: Pageable): Page<TaskResponseDto> {
        return getTasks(pageable).map { toResponseDto(it) }
    }

    fun getVisibleTaskResponses(username: String, groups: Set<String>, pageable: Pageable): Page<TaskResponseDto> {
        return searchVisibleTasks(username, groups, emptyList(), pageable).map { toResponseDto(it) }
    }

    fun getTaskResponseById(id: Long): TaskResponseDto? {
        return getTaskById(id)?.let { toResponseDto(it) }
    }

    fun getVisibleTaskResponseById(id: Long, username: String, groups: Set<String>): TaskResponseDto? {
        val task = getTaskById(id) ?: return null
        if (!isTaskVisibleForUser(task, username, groups)) {
            throw AccessDeniedException("User is not allowed to view this task")
        }
        return toResponseDto(task)
    }

    fun searchTaskResponses(assignee: String?, status: TaskStatus?, pageable: Pageable): Page<TaskResponseDto> {
        return searchTasks(assignee, status, pageable).map { toResponseDto(it) }
    }

    fun searchTaskResponses(filters: List<TaskSearchFilterDto>, pageable: Pageable): Page<TaskResponseDto> {
        val now = java.time.Instant.now()
        return searchTasks(filters, pageable, now).map { toResponseDto(it, now) }
    }

    fun searchVisibleTaskResponses(username: String, groups: Set<String>, assignee: String?, status: TaskStatus?, pageable: Pageable): Page<TaskResponseDto> {
        return searchVisibleTaskResponses(username, groups, buildLegacyFilters(assignee, status), pageable)
    }

    fun searchVisibleTaskResponses(
        username: String,
        groups: Set<String>,
        filters: List<TaskSearchFilterDto>,
        pageable: Pageable
    ): Page<TaskResponseDto> {
        val now = java.time.Instant.now()
        return searchVisibleTasks(username, groups, filters, pageable, now).map { toResponseDto(it, now) }
    }

    private fun buildLegacyFilters(assignee: String?, status: TaskStatus?): List<TaskSearchFilterDto> =
        buildList {
            assignee?.let {
                add(TaskSearchFilterDto(field = "assignee", operator = TaskFilterOperator.EQUALS, value = it))
            }
            status?.let {
                add(TaskSearchFilterDto(field = "status", operator = TaskFilterOperator.EQUALS, value = it.name))
            }
        }

    @Transactional
    fun claimTask(taskId: Long, username: String, groups: Set<String>): TaskResponseDto {
        val task = getActiveTaskForUpdate(taskId)
        authorizeTaskInteraction(task, username, groups)

        if (task.assignee == null) {
            task.assignee = username
            task.assignmentVersion++
            taskRepository.save(task)
            timelineService.record(
                processInstanceId = task.processInstanceId,
                nodeId = task.nodeId,
                eventType = ProcessInstanceEventType.TASK_CLAIMED,
                message = "Task '${task.title ?: task.nodeId}' claimed.",
                actor = username,
                details = "taskId=${task.id}"
            )
        } else if (task.assignee != username) {
            throw IllegalStateException("Task already claimed by another user")
        }

        return toResponseDto(taskRepository.save(task))
    }

    @Transactional
    fun unclaimTask(taskId: Long, username: String, groups: Set<String>): TaskResponseDto {
        val task = getActiveTaskForUpdate(taskId)
        authorizeTaskInteraction(task, username, groups)

        if (task.assignee != null && task.assignee != username) {
            throw IllegalStateException("Task is assigned to another user")
        }

        task.assignee = null
        task.assignmentVersion++
        return toResponseDto(taskRepository.save(task))
    }

    @Transactional
    fun saveTaskDraft(taskId: Long, username: String, groups: Set<String>, variables: Map<String, Any?>): TaskResponseDto {
        val task = getActiveTaskForUpdate(taskId)
        authorizeTaskInteraction(task, username, groups)

        if (task.assignee == null) {
            task.assignee = username
            task.assignmentVersion++
        } else if (task.assignee != username) {
            throw IllegalStateException("Task is assigned to another user")
        }

        persistTaskVariables(task, variables)
        return toResponseDto(taskRepository.save(task))
    }

    @Transactional
    fun reassignTask(taskId: Long, assignee: String?): TaskResponseDto {
        val task = getActiveTaskForUpdate(taskId)
        task.assignee = assignee?.trim()?.takeIf { it.isNotEmpty() }
        task.assignmentVersion++
        return toResponseDto(taskRepository.save(task))
    }

    /* =========================
       EXECUTION FLOW
     ========================= */

    private fun executeNextSteps(
        nodeIds: List<String>,
        instance: ProcessInstance,
        definition: JsonNode
    ) {
        nodeIds.forEach { nodeId ->
            val node = findNode(definition, nodeId)
            executeNode(instance, node, definition)
        }
    }

    private fun executeNode(
        instance: ProcessInstance,
        node: JsonNode,
        definition: JsonNode
    ) {
        val nodeType = NodeType.fromString(node.get("type").asText())
        when (nodeType) {
            NodeType.UserTask -> handleUserTask(instance, node)
            NodeType.BusinessRuleTask -> executionEngine.executeNodes(listOf(node.get("id").asText()), instance, definition)
            NodeType.APITask -> handleAPITask(instance, node, definition)
            NodeType.ServiceTask -> handleServiceTaskNode(instance, node, definition)
            NodeType.AgentProcessCall -> handleAgentProcessCall(instance, node, definition)
            NodeType.MessageIntermediateCatchEvent -> handleMessageIntermediateCatchEvent(instance, node)
            NodeType.MessageIntermediateThrowEvent -> handleMessageIntermediateThrowEvent(instance, node, definition)
            NodeType.EndEvent -> finishProcess(instance, node.get("id").asText())
                NodeType.ExclusiveGateway, NodeType.ParallelGateway, NodeType.InclusiveGateway -> {
                    val nextNodes = getNextNodes(node, definition, instance)
                    timelineService.record(
                        processInstanceId = instance.id,
                        nodeId = node.get("id").asText(),
                        eventType = ProcessInstanceEventType.GATEWAY_EVALUATED,
                        message = "Gateway routed to ${nextNodes.joinToString(", ")}."
                    )
                    advanceProcess(instance, nextNodes, definition, node.get("id").asText())
                executeNextSteps(nextNodes, instance, definition)
            }
            else -> { /* no-op for other node types */ }
        }
    }

    private fun handleUserTask(
        instance: ProcessInstance,
        node: JsonNode
    ) {
        val form = resolveUserTaskForm(node)
        val config = node.get("config")
        val assigneeRaw = config?.get("assignee")?.asText()?.trim().orEmpty()
        val candidateUsers = assigneeRaw
            .split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .toMutableSet()

        val candidateGroups = config?.get("candidateGroups")
            ?.asText()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?.toMutableSet()
            ?: mutableSetOf()

        val directAssignee = if (candidateUsers.size == 1) candidateUsers.first() else null
        if (directAssignee != null) {
            candidateUsers.clear()
        }

        val task = taskRepository.save(
            Task(
                processInstanceId = instance.id,
                title = node.get("name").asText(),
                nodeId = node.get("id").asText(),
                assignee = directAssignee,
                candidateUsers = candidateUsers,
                candidateGroups = candidateGroups,
                formId = form?.id
            )
        )
        try { slaService?.configure(task, node) } catch (ex: IllegalArgumentException) {
            taskRepository.delete(task)
            throw ex
        }
        timelineService.record(
            processInstanceId = instance.id,
            nodeId = task.nodeId,
            eventType = ProcessInstanceEventType.TASK_CREATED,
            message = "Task '${task.title ?: task.nodeId}' created.",
            details = "taskId=${task.id}; assignee=${task.assignee ?: ""}"
        )

        // Publish TaskCreated event
        try {
            rabbitPublisher.publishTaskCreated(
                mapOf(
                    "taskId" to task.id,
                    "processInstanceId" to task.processInstanceId,
                    "nodeId" to task.nodeId,
                    "title" to task.title,
                    "formDbId" to task.formId,
                    "formId" to form?.formId
                )
            )
        } catch (_: Exception) {
        }

        applyTaskInputs(task, node, instance)
    }

    private fun handleAgentProcessCall(
        instance: ProcessInstance,
        node: JsonNode,
        definition: JsonNode
    ) {
        val nodeId = node.get("id").asText()
        timelineService.record(
            processInstanceId = instance.id,
            nodeId = nodeId,
            eventType = ProcessInstanceEventType.AGENT_PROCESS_STARTED,
            message = "Agent process call started."
        )

        val execution = agentProcessCallHandler.execute(instance, node)

        timelineService.record(
            processInstanceId = instance.id,
            nodeId = nodeId,
            eventType = ProcessInstanceEventType.AGENT_PROCESS_COMPLETED,
            message = "Agent process call completed.",
            details = agentProcessCallHandler.buildTimelineDetails(execution)
        )

        val nextNodeIds = getNextNodes(node, definition, instance)
        advanceProcess(instance, nextNodeIds, definition, node.get("id").asText())
        executeNextSteps(nextNodeIds, instance, definition)
    }

    private fun handleAPITask(instance: ProcessInstance, node: JsonNode, definition: JsonNode) {
        // API tasks always use the shared asynchronous engine, including after human work.
        executionEngine.executeNodes(listOf(node.get("id").asText()), instance, definition)
    }

    private fun handleServiceTaskNode(
        instance: ProcessInstance,
        node: JsonNode,
        definition: JsonNode
    ) {
        if (node.path("config").has("extensionInvocation")) {
            executionEngine.executeNodes(listOf(node.get("id").asText()), instance, definition)
            return
        }
        val config = node.get("config")

        // If service task declares "variables", treat as internal (auto-execute)
        if (config != null && config.has("variables")) {
            val variables = config.get("variables")
            variables.forEach { varConfig ->
                val varName = varConfig.get("name")?.asText()
                    ?: throw IllegalArgumentException("ServiceTask variable missing 'name' field")

                val source = varConfig.get("source")?.asText() ?: "static"
                val value: JsonNode = when (source) {
                    "static" -> parseStaticValue(varConfig.get("value"))
                    "variable" -> {
                        val sourceVarName = varConfig.get("value")?.asText()
                            ?: throw IllegalArgumentException("ServiceTask variable missing 'value' field for variable source")
                        val sourceVar = processVariableRepository.findByProcessInstanceIdAndName(instance.id, sourceVarName)
                        sourceVar?.value ?: throw IllegalArgumentException("Source process variable '$sourceVarName' not found")
                    }
                    else -> throw IllegalArgumentException("Invalid variable source: '$source'")
                }

                // Save or update process variable
                val existing = processVariableRepository.findByProcessInstanceIdAndName(instance.id, varName)
                if (existing != null) {
                    existing.value = value
                    processVariableRepository.save(existing)
                } else {
                    processVariableRepository.save(
                        ProcessVariable(
                            processInstanceId = instance.id,
                            name = varName,
                            value = value
                        )
                    )
                }
            }

            // Continue to next nodes for internal service task
            val nextNodeIds = getNextNodes(node, definition, instance)
            advanceProcess(instance, nextNodeIds, definition, node.get("id").asText())
            executeNextSteps(nextNodeIds, instance, definition)
        } else {
            // External service task: publish request and remain on this node until completion
            val properties = config ?: objectMapper.createObjectNode()
            try {
                rabbitPublisher.publishServiceTaskRequest(instance.id, node.get("id").asText(), properties)
                timelineService.record(
                    processInstanceId = instance.id,
                    nodeId = node.get("id").asText(),
                    eventType = ProcessInstanceEventType.WORKER_REQUESTED,
                    message = "Service task request sent to worker."
                )
            } catch (_: Exception) {
            }

            instance.updatedAt = LocalDateTime.now()
            processInstanceRepository.save(instance)
        }
    }

    private fun handleMessageIntermediateCatchEvent(
        instance: ProcessInstance,
        node: JsonNode
    ) {
        val nodeId = node.get("id").asText()
        val message = node.get("message")
            ?: throw IllegalArgumentException("MessageIntermediateCatchEvent $nodeId missing 'message' object")

        val messageName = message.get("name")?.asText()
            ?: throw IllegalArgumentException("MessageIntermediateCatchEvent $nodeId missing 'message.name'")

        val correlationKeys = message.get("correlationKeys")
        if (correlationKeys == null || !correlationKeys.isArray || correlationKeys.size() == 0) {
            throw IllegalArgumentException("MessageIntermediateCatchEvent $nodeId missing 'message.correlationKeys'")
        }

        val correlationKey = evaluateCorrelationKey(correlationKeys[0].asText(), instance)

        // Create message subscription
        messageSubscriptionService.subscribeToMessage(
            processInstanceId = instance.id,
            nodeId = nodeId,
            messageName = messageName,
            correlationKey = correlationKey,
            timeoutAt = null
        )
        timelineService.record(
            processInstanceId = instance.id,
            nodeId = nodeId,
            eventType = ProcessInstanceEventType.MESSAGE_WAITING,
            message = "Waiting for message '$messageName' with correlation key '$correlationKey'."
        )

        // Publish message expected event
        try {
            rabbitPublisher.publishMessageExpected(
                processInstanceId = instance.id,
                nodeId = nodeId,
                messageName = messageName,
                correlationKey = correlationKey,
                timeoutSeconds = null
            )
        } catch (_: Exception) {
        }

        // Persist instance updated timestamp; instance remains on this node until message arrival
        instance.updatedAt = LocalDateTime.now()
        processInstanceRepository.save(instance)
    }

    private fun handleMessageIntermediateThrowEvent(
        instance: ProcessInstance,
        node: JsonNode,
        definition: JsonNode
    ) {
        val nodeId = node.get("id").asText()
        val message = node.get("message")
            ?: throw IllegalArgumentException("MessageIntermediateThrowEvent $nodeId missing 'message' object")

        val messageName = message.get("name")?.asText()
            ?: throw IllegalArgumentException("MessageIntermediateThrowEvent $nodeId missing 'message.name'")

        val correlationKeys = message.get("correlationKeys")
        if (correlationKeys == null || !correlationKeys.isArray || correlationKeys.size() == 0) {
            throw IllegalArgumentException("MessageIntermediateThrowEvent $nodeId missing 'message.correlationKeys'")
        }

        val correlationKey = evaluateCorrelationKey(correlationKeys[0].asText(), instance)

        // Build payload from node configuration
        val payloadArray = message.get("payload")
        val payload = mutableMapOf<String, Any>()

        if (payloadArray != null && payloadArray.isArray) {
            payloadArray.forEach { payloadMapping ->
                val targetName = payloadMapping.get("targetName")?.asText()
                    ?: throw IllegalArgumentException("MessageIntermediateThrowEvent payload missing 'targetName'")

                val source = payloadMapping.get("source")?.asText()
                    ?: throw IllegalArgumentException("MessageIntermediateThrowEvent payload missing 'source'")

                val value = payloadMapping.get("value")?.asText()
                    ?: throw IllegalArgumentException("MessageIntermediateThrowEvent payload missing 'value'")

                // Map from process variable or static value
                val mappedValue = when (source) {
                    "variable" -> {
                        processVariableRepository.findByProcessInstanceIdAndName(instance.id, value)
                            ?.value?.asText() ?: value
                    }

                    "static" -> value
                    else -> value
                }

                payload[targetName] = mappedValue
            }
        }

        // Publish message to external system
        try {
            rabbitPublisher.publishMessageThrown(
                messageName = messageName,
                correlationKey = correlationKey,
                variables = payload
            )
            timelineService.record(
                processInstanceId = instance.id,
                nodeId = nodeId,
                eventType = ProcessInstanceEventType.MESSAGE_THROWN,
                message = "Message '$messageName' thrown with correlation key '$correlationKey'."
            )
        } catch (ex: Exception) {
            // Log exception but continue
        }

        // Advance to next node
        val nextNodeIds = getNextNodes(node, definition, instance)

        advanceProcess(instance, nextNodeIds, definition, node.get("id").asText())

        executeNextSteps(nextNodeIds, instance, definition)
    }

    /* =========================
       STATE MANAGEMENT
     ========================= */

    private fun advanceProcess(
        instance: ProcessInstance,
        nextNodeIds: List<String>,
        definition: JsonNode,
        completedNodeId: String
    ) {
        val waiting = nextNodeIds.isEmpty() &&
            NodeType.fromString(findNode(definition, completedNodeId).get("type").asText()) == NodeType.ParallelGateway
        ProcessTokenState.advance(instance, completedNodeId, nextNodeIds, waiting)
        // Record destinations without evaluating gateways or consuming join arrivals.
        nextNodeIds.filter { id ->
            NodeType.fromString(findNode(definition, id).get("type").asText()) !in
                setOf(NodeType.ExclusiveGateway, NodeType.ParallelGateway, NodeType.InclusiveGateway)
        }.forEach { id ->
            if (instance.nodeHistory.lastOrNull() != id) {
                instance.nodeHistory = instance.nodeHistory + id
                timelineService.record(
                    processInstanceId = instance.id,
                    nodeId = id,
                    eventType = ProcessInstanceEventType.NODE_ENTERED,
                    message = "Entered node '$id'."
                )
            }
        }
        instance.updatedAt = LocalDateTime.now()
        processInstanceRepository.save(instance)
        if (instance.currentNode.orEmpty().isEmpty() && !waiting) {
            finishProcess(instance)
        }
    }

    private fun completeTaskEntity(task: Task, assignee: String) {
        task.assignee = assignee
        task.status = TaskStatus.COMPLETED
        task.completedAt = LocalDateTime.now()
        task.dueDate?.let { due ->
            task.slaCompletedAt = java.time.Instant.now()
            task.completedWithinSla = !task.slaCompletedAt!!.isAfter(due)
        }
        taskRepository.save(task)
        historicVariableArchiver.archiveTaskVariables(task)
    }

    private fun toResponseDto(task: Task, asOf: java.time.Instant = java.time.Instant.now()): TaskResponseDto {
        val taskVariables = taskVariableRepository.findByTaskId(task.id)
        val historicTaskVariables = if (taskVariables.isEmpty() && task.status == TaskStatus.COMPLETED) {
            historicTaskVariableRepository.findByTaskId(task.id)
        } else {
            emptyList()
        }
        val variables = if (taskVariables.isNotEmpty()) {
            taskVariables.associate { it.name to objectMapper.convertValue(it.value, Any::class.java) }
        } else {
            historicTaskVariables.associate { it.name to objectMapper.convertValue(it.value, Any::class.java) }
        }
        val formId = task.formId?.let { formService.getById(it)?.formId }

        return TaskResponseDto(
            id = task.id,
            title = task.title,
            name = task.title ?: "Task ${task.id}",
            description = task.title,
            processInstanceId = task.processInstanceId,
            nodeId = task.nodeId,
            assignee = task.assignee,
            candidateUsers = task.candidateUsers,
            candidateGroups = task.candidateGroups,
            status = task.status,
            createdAt = task.createdAt,
            completedAt = task.completedAt,
            formDbId = task.formId,
            formId = formId,
            variables = variables,
            dueDate = task.dueDate,
            slaStatus = SlaPolicy.status(task.dueDate, task.slaRiskAt, task.status == TaskStatus.COMPLETED, asOf),
            slaTimeZone = task.slaTimeZone,
            completedWithinSla = task.completedWithinSla
        )
    }

    private fun resolveUserTaskForm(node: JsonNode) =
        node.get("config")?.get("formId")?.asText()?.trim()?.takeIf { it.isNotEmpty() }?.let { configuredFormRef ->
            formService.getLatestVersionByFormId(configuredFormRef)
                ?: configuredFormRef.toLongOrNull()?.let(formService::getById)
                ?: formService.getLatestVersionByName(configuredFormRef)
        } ?: formService.getLatestVersionByName(node.get("id").asText())

    private fun finishProcess(instance: ProcessInstance, endNodeId: String? = null) {
        if (endNodeId != null) {
            instance.currentNode = instance.currentNode.orEmpty().filter { it != endNodeId }
            if (instance.currentNode.orEmpty().isNotEmpty()) {
                processInstanceRepository.save(instance)
                return
            }
        }
        if (instance.status == ProcessStatus.COMPLETED) return
        instance.status = ProcessStatus.COMPLETED
        instance.currentNode = emptyList()
        instance.updatedAt = LocalDateTime.now()
        processInstanceRepository.save(instance)
        historicVariableArchiver.archiveProcessInstanceVariables(instance.id)
        metricsService.recordProcessCompleted()
        timelineService.record(
            processInstanceId = instance.id,
            eventType = ProcessInstanceEventType.PROCESS_COMPLETED,
            message = "Process instance completed."
        )
    }

    /* =========================
       VARIABLE MANAGEMENT
     ========================= */

    private fun persistTaskVariables(task: Task, variables: Map<String, Any?>) {
        variables.forEach { (key, value) ->
            val valueNode = objectMapper.valueToTree<JsonNode>(value)
            val existingVariables = taskVariableRepository.findAllByTaskIdAndNameOrderByIdDesc(task.id, key)
            val latest = existingVariables.firstOrNull()

            if (latest != null) {
                latest.value = valueNode
                taskVariableRepository.save(latest)
                existingVariables.drop(1).forEach { taskVariableRepository.delete(it) }
            } else {
                taskVariableRepository.save(
                    TaskVariable(
                        taskId = task.id,
                        processInstanceId = task.processInstanceId,
                        name = key,
                        value = valueNode
                    )
                )
            }
        }
    }

    private fun syncNoFormTaskVariablesToProcess(
        task: Task,
        instance: ProcessInstance,
        variables: Map<String, Any?>
    ) {
        if (task.formId != null) return

        variables.forEach { (key, value) ->
            val valueNode = objectMapper.valueToTree<JsonNode>(value)
            val existingVariable = processVariableRepository.findByProcessInstanceIdAndName(instance.id, key)

            if (existingVariable != null) {
                existingVariable.value = valueNode
                processVariableRepository.save(existingVariable)
            } else {
                processVariableRepository.save(
                    ProcessVariable(
                        processInstanceId = instance.id,
                        name = key,
                        value = valueNode
                    )
                )
            }
        }
    }

    private fun applyTaskOutputs(
        task: Task,
        node: JsonNode,
        instance: ProcessInstance
    ) {
        val outputs = node.get("config")?.get("outputs") ?: return

        outputs.forEach { output ->
            val target = output.get("target")?.asText()
                ?: throw IllegalArgumentException("Output missing 'target'")

            if (target != "variable") return@forEach

            val processVarName = output.get("value")?.asText()
                ?: throw IllegalArgumentException("Output missing 'value' (process variable name)")

            val sourceName = output.get("sourceName")?.asText()

            val finalValue: JsonNode = if (!sourceName.isNullOrBlank()) {
                val taskVar = taskVariableRepository
                    .findAllByTaskIdAndNameOrderByIdDesc(task.id, sourceName)
                    .firstOrNull()
                    ?: return@forEach
                taskVar.value
            } else {
                parseStaticValue(output.get("value"))
            }

            val existingVar =
                processVariableRepository.findByProcessInstanceIdAndName(instance.id, processVarName)

            if (existingVar != null) {
                existingVar.value = finalValue
                processVariableRepository.save(existingVar)
            } else {
                processVariableRepository.save(
                    ProcessVariable(
                        processInstanceId = instance.id,
                        name = processVarName,
                        value = finalValue
                    )
                )
            }
        }
    }

    private fun applyTaskInputs(
        task: Task,
        node: JsonNode,
        instance: ProcessInstance
    ) {
        val inputs = node.get("config")?.get("inputs") ?: return

        inputs.forEach { input ->
            val targetName = input.get("targetName").asText()
            val source = input.get("source").asText()
            val valueNode = input.get("value")

            val value: JsonNode = when (source) {
                "variable" -> {
                    val varName = valueNode.asText()
                    val processVar =
                        processVariableRepository.findByProcessInstanceIdAndName(instance.id, varName)
                            ?: throw IllegalArgumentException("Process variable '$varName' not found")
                    processVar.value
                }

                "static" -> parseStaticValue(valueNode)

                else -> throw IllegalArgumentException("Invalid input source '$source'")
            }

            taskVariableRepository.save(
                TaskVariable(
                    taskId = task.id,
                    processInstanceId = task.processInstanceId,
                    name = targetName,
                    value = value
                )
            )
        }
    }

    /* =========================
       HELPERS
     ========================= */

    private fun getActiveTask(taskId: Long): Task {
        val task = taskRepository.findById(taskId)
            .orElseThrow { IllegalArgumentException("Task not found") }

        if (task.status == TaskStatus.COMPLETED) {
            throw IllegalStateException("Task already completed")
        }

        return task
    }

    private fun getActiveTaskForUpdate(taskId: Long): Task {
        val task = taskRepository.findByIdForUpdate(taskId)
            .orElseThrow { IllegalArgumentException("Task not found") }

        if (task.status == TaskStatus.COMPLETED) {
            throw IllegalStateException("Task already completed")
        }

        return task
    }

    private fun isTaskVisibleForUser(task: Task, username: String, groups: Set<String>): Boolean {
        if (task.assignee != null) return task.assignee == username
        val userEligible = task.candidateUsers.isEmpty() || task.candidateUsers.contains(username)
        val groupEligible = task.candidateGroups.isEmpty() || task.candidateGroups.any { groups.contains(it) }
        return userEligible && groupEligible
    }

    private fun authorizeTaskInteraction(task: Task, username: String, groups: Set<String>) {
        if (!isTaskVisibleForUser(task, username, groups)) {
            throw AccessDeniedException("User is not allowed to interact with this task")
        }
    }

    private fun getProcessInstance(instanceId: Long): ProcessInstance =
        processInstanceRepository.findByIdForUpdate(instanceId)
            ?: throw IllegalArgumentException("Process instance not found")

    private fun taskCompletionIncidentMessage(errorMessage: String): String =
        "Task was completed, but process execution failed and an incident was recorded: $errorMessage"

    private fun parseDefinition(definitionJson: String): JsonNode =
        BpmnXmlCodec.parseDefinition(definitionJson, objectMapper)

    private fun findNode(definition: JsonNode, nodeId: String): JsonNode =
        definition.get("nodes")
            .find { it.get("id").asText() == nodeId }
            ?: throw IllegalArgumentException("Node '$nodeId' not found")

    private fun evaluateCorrelationKey(template: String, instance: ProcessInstance): String {
        val regex = Regex("\\$\\{([^}]+)\\}")
        val evaluated = regex.replace(template) { match ->
            readVariableAsCorrelationKey(instance, match.groupValues[1])
        }

        return if (evaluated == template && !template.contains("\${")) {
            val processVar = processVariableRepository.findByProcessInstanceIdAndName(instance.id, template)
            if (processVar == null) template else readVariableAsCorrelationKey(instance, template)
        } else {
            evaluated
        }
    }

    private fun readVariableAsCorrelationKey(instance: ProcessInstance, varName: String): String {
        val processVar = processVariableRepository.findByProcessInstanceIdAndName(instance.id, varName)
        return when {
            processVar == null || processVar.value.isNull -> varName
            processVar.value.isTextual -> processVar.value.asText()
            processVar.value.isNumber -> processVar.value.toString()
            processVar.value.isBoolean -> processVar.value.asBoolean().toString()
            else -> processVar.value.toString()
        }
    }

    private fun getNextNodes(node: JsonNode, definition: JsonNode, instance: ProcessInstance): List<String> {
        return gatewayService.getNextNodes(node, definition, instance)
    }

    private fun evaluateCondition(condition: String, instance: ProcessInstance): Boolean {
        return gatewayService.evaluateCondition(condition, instance)
    }

    private fun isEndEvent(nodeId: String, definition: JsonNode): Boolean {
        val node = findNode(definition, nodeId)
        return NodeType.fromString(node.get("type").asText()) == NodeType.EndEvent
    }

    private fun parseStaticValue(valueNode: JsonNode): JsonNode =
        if (valueNode.isTextual) objectMapper.readTree(valueNode.asText()) else valueNode
}

class TaskCompletionIncidentException(
    message: String,
    cause: Throwable
) : IllegalStateException(message, cause)
