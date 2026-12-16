package com.easy.bpm.service.process

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.process.ProcessDefinition
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.model.process.ProcessInstanceEventType
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.metrics.MetricsService
import com.easy.bpm.service.process.tokens.OccurrenceProcessAdmission
import com.easy.bpm.service.process.tokens.OccurrenceStartDispatcher
import com.easy.bpm.service.process.tokens.OccurrenceGraphSupport
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.UUID

class ProcessInstanceStarterTest : FunSpec() {
    init {
        val repository = mockk<ProcessInstanceRepository>()
        val objectMapper = ObjectMapper()
        val metricsService = mockk<MetricsService>(relaxed = true)
        val timelineService = mockk<ProcessInstanceTimelineService>(relaxed = true)
        val variableManager = mockk<ProcessVariableManager>()
        val navigator = mockk<ProcessNavigator>()
        val executionEngine = mockk<ProcessExecutionEngine>()
        val starter = ProcessInstanceStarter(
            repository,
            objectMapper,
            metricsService,
            timelineService,
            variableManager,
            navigator,
            executionEngine
        )

        beforeEach {
            io.mockk.clearAllMocks()
        }

        test("should create active instance and execute start nodes") {
            val definitionJson = unitTestBpmnXml(
                "simple",
                """[
                    {"id": "start", "type": "StartEvent", "next": ["task"]},
                    {"id": "task", "type": "HumanTask"}
                ]"""
            )
            val definition = ProcessDefinition(id = 1, key = "simple", processName = "Simple", definitionJson = definitionJson)
            val savedInstance = ProcessInstance(
                id = 50,
                processDefinition = definition,
                status = ProcessStatus.ACTIVE,
                currentNode = emptyList()
            )

            every { repository.save(any<ProcessInstance>()) } returns savedInstance
            justRun { variableManager.initializeProcessVariables(savedInstance, any()) }
            every { navigator.getStartNodes(savedInstance, any(), null) } returns listOf("task")
            justRun { executionEngine.executeNodes(listOf("task"), savedInstance, any()) }

            val result = starter.startWithDefinition(definition)

            result.status shouldBe ProcessStatus.ACTIVE
            result.currentNode shouldBe listOf("task")
            result.nodeHistory shouldContain "task"
            verify {
                timelineService.record(
                    processInstanceId = 50,
                    eventType = ProcessInstanceEventType.PROCESS_STARTED,
                    message = "Process instance started."
                )
                executionEngine.executeNodes(listOf("task"), savedInstance, any())
            }
        }

        test("new regular starts admit a durable model-2 start occurrence") {
            val definitionJson = unitTestBpmnXml(
                "occurrence-start",
                """[
                    {"id":"start","type":"StartEvent","next":["task"]},
                    {"id":"task","type":"HumanTask"}
                ]"""
            )
            val definition = ProcessDefinition(id = 2, key = "occurrence-start", processName = "Occurrence", definitionJson = definitionJson)
            val admission = mockk<OccurrenceProcessAdmission>()
            val dispatcher = mockk<OccurrenceStartDispatcher>()
            val starterWithOccurrences = ProcessInstanceStarter(
                repository, objectMapper, metricsService, timelineService, variableManager, navigator, executionEngine,
                admission, dispatcher, true
            )
            val saved = slot<ProcessInstance>()
            val operation = UUID.randomUUID()
            every { admission.validateDefinition(any()) } answers { Unit }
            every { repository.save(capture(saved)) } answers { firstArg<ProcessInstance>().copy(id = 51) }
            justRun { variableManager.initializeProcessVariables(any(), any()) }
            every { navigator.getStartNodes(any(), any(), null) } returns listOf("task")
            every { admission.initializeStart(any(), null) } answers {
                firstArg<ProcessInstance>().apply { currentNode = listOf("start"); nodeHistory = listOf("start") }
                operation
            }
            every { dispatcher.executeInitialPrefix(51, operation, any()) } returns 1

            val result = starterWithOccurrences.startWithDefinition(definition)

            saved.captured.executionModelVersion shouldBe 2
            result.executionModelVersion shouldBe 2
            result.currentNode shouldBe listOf("start")
            verify(exactly = 1) { admission.initializeStart(result, null) }
            verify(exactly = 1) { dispatcher.executeInitialPrefix(51, operation, 100) }
            verify(exactly = 0) { executionEngine.executeNodes(any(), any(), any()) }
        }

        test("unsupported node types are rejected before model-2 instance admission") {
            val definitionJson = unitTestBpmnXml(
                "occurrence-unsupported",
                """[
                    {"id":"start","type":"StartEvent","next":["script"]},
                    {"id":"script","type":"ScriptTask"}
                ]"""
            )
            val definition = ProcessDefinition(id = 3, key = "occurrence-unsupported", processName = "Unsupported", definitionJson = definitionJson)
            val admission = mockk<OccurrenceProcessAdmission>()
            every { admission.validateDefinition(any()) } answers { OccurrenceGraphSupport.requireSupported(firstArg()) }
            val starterWithOccurrences = ProcessInstanceStarter(
                repository, objectMapper, metricsService, timelineService, variableManager, navigator, executionEngine,
                admission, mockk<OccurrenceStartDispatcher>(), true
            )

            val error = shouldThrow<IllegalArgumentException> { starterWithOccurrences.startWithDefinition(definition) }

            error.message shouldBe "Occurrence execution is unavailable for process node type(s): ScriptTask"
            verify(exactly = 0) { repository.save(any<ProcessInstance>()) }
        }
    }
}
