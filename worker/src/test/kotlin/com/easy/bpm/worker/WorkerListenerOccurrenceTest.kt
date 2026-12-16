package com.easy.bpm.worker

import com.easy.bpm.ai.service.CredentialVault
import com.easy.bpm.handler.AITaskHandler
import com.easy.bpm.handler.AgentProcessCallHandler
import com.easy.bpm.handler.CodeTaskHandler
import com.easy.bpm.model.worker.WorkerRequest
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.repository.worker.WorkerRequestRepository
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.*
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

class WorkerListenerOccurrenceTest : FunSpec({
    val rabbit = mockk<RabbitTemplate>(relaxed = true)
    val requests = mockk<WorkerRequestRepository>()
    val jdbc = mockk<JdbcTemplate>()
    val listener = WorkerListener(
        rabbit, requests, jdbc, ObjectMapper(), mockk<AITaskHandler>(relaxed = true),
        mockk<CodeTaskHandler>(relaxed = true), mockk<AgentProcessCallHandler>(relaxed = true),
        mockk<ProcessInstanceRepository>(relaxed = true), mockk<CredentialVault>(relaxed = true)
    )

    beforeEach {
        clearAllMocks()
    }

    test("stale occurrence request is discarded before external work starts") {
        val process = 42L
        val node = "http"
        val token = UUID.randomUUID()
        val operation = UUID.randomUUID()
        val fence = UUID.randomUUID()
        val requestSlot = slot<WorkerRequest>()
        every { requests.findByIdempotencyKey(any()) } returns null
        every { requests.save(capture(requestSlot)) } answers { firstArg() }
        every { jdbc.queryForObject(any<String>(), Long::class.java, *anyVararg()) } returns 0L

        listener.onRequest(mapOf(
            "processInstanceId" to process,
            "nodeId" to node,
            "workType" to "HTTP",
            "properties" to mapOf("url" to "http://127.0.0.1:1/should-not-run"),
            "executionTokenId" to token.toString(),
            "operationId" to operation.toString(),
            "attempt" to 1,
            "fence" to fence.toString()
        ))

        requestSlot.captured.executionTokenId shouldBe token
        requestSlot.captured.status.name shouldBe "DLQ"
        verify(exactly = 0) { rabbit.convertAndSend(any<String>(), any<String>(), any<Any>()) }
    }

    test("partially supplied occurrence identity is rejected") {
        shouldThrow<IllegalArgumentException> {
            listener.onRequest(mapOf(
                "processInstanceId" to 42L,
                "nodeId" to "http",
                "executionTokenId" to UUID.randomUUID().toString()
            ))
        }
        verify(exactly = 0) { requests.findByIdempotencyKey(any()) }
    }
})
