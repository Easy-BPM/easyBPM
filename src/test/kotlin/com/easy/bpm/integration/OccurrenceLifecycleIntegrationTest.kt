package com.easy.bpm.integration

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.incident.Incident
import com.easy.bpm.model.incident.IncidentEvent
import com.easy.bpm.model.incident.IncidentSource
import com.easy.bpm.model.incident.IncidentStatus
import com.easy.bpm.model.process.ProcessDefinition
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.repository.incident.IncidentEventRepository
import com.easy.bpm.repository.incident.IncidentRepository
import com.easy.bpm.repository.task.TaskRepository
import com.easy.bpm.repository.variable.ProcessVariableRepository
import com.easy.bpm.repository.variable.TaskVariableRepository
import com.easy.bpm.repository.worker.WorkerRequestRepository
import com.easy.bpm.service.message.MessageSubscriptionService
import com.easy.bpm.service.metrics.MetricsService
import com.easy.bpm.service.process.ProcessInstanceLifecycleManager
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import com.easy.bpm.service.process.GatewayService
import com.easy.bpm.service.process.tokens.*
import com.easy.bpm.service.incident.OccurrenceIncidentRetryService
import com.easy.bpm.service.process.handler.ProcessUserTaskHandler
import com.easy.bpm.service.variable.HistoricVariableArchiver
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.UUID

class OccurrenceLifecycleIntegrationTest {
    @Test fun `failed occurrence can be retried by identity without losing a waiting join arrival`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            Flyway.configure().dataSource(data).load().migrate()
            val jdbc = JdbcTemplate(data)
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val mapper = ObjectMapper()
            val xml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="retry-join">
                <serviceTask id="failed-node"/><serviceTask id="other-node"/><inclusiveGateway id="join"/><endEvent id="done"/>
                <sequenceFlow id="failed-in" sourceRef="failed-node" targetRef="join"/>
                <sequenceFlow id="waiting-in" sourceRef="other-node" targetRef="join"/>
                <sequenceFlow id="exit" sourceRef="join" targetRef="done"/>
                </process></definitions>"""
            val definitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('retry-join',1,?) RETURNING id", Long::class.java, xml)!!
            val process = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, definitionId)!!
            val instance = ProcessInstance(id = process, processDefinition = ProcessDefinition(id = definitionId, key = "retry-join", definitionJson = xml), status = ProcessStatus.ACTIVE, executionModelVersion = 2)
            val repository = mockk<ProcessInstanceRepository>()
            every { repository.findByIdForUpdate(process) } answers {
                jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, process)
                instance
            }
            every { repository.findById(process) } returns java.util.Optional.of(instance)
            every { repository.save(any()) } answers {
                val saved = firstArg<ProcessInstance>()
                jdbc.update("UPDATE process_instance SET status=?,current_nodes=CAST(? AS jsonb),error_node_id=?,error_message=? WHERE id=?",
                    saved.status.name, mapper.writeValueAsString(saved.currentNode), saved.errorNodeId, saved.errorMessage, saved.id)
                saved
            }
            val ledger = ExecutionTokenLedger(jdbc)
            val work = OccurrenceWorkStore(jdbc)
            val notifications = OccurrenceNotifications(jdbc, mapper)
            val operation = UUID.randomUUID()
            val siblingOperation = UUID.randomUUID()
            tx.execute {
                ledger.initialize(process, UUID.randomUUID(), listOf(TokenDestination("failed-node", null), TokenDestination("join", "waiting-in")))
                val marking = ledger.marking(process)
                val failed = marking.single { it.nodeId == "failed-node" }.id
                val waiting = marking.single { it.nodeId == "join" }.id
                jdbc.update("UPDATE process_instance SET current_nodes='[\"failed-node\",\"join\"]'::jsonb WHERE id=?", process)
                work.schedule(process, failed, operation, "EXECUTE")
                work.schedule(process, waiting, siblingOperation, "EXECUTE")
            }
            val failedOccurrence = ledger.marking(process).single { it.nodeId == "failed-node" }.id
            val waitingOccurrence = ledger.marking(process).single { it.nodeId == "join" }.id
            val failure = OccurrenceFailureService(repository, work, mockk<ProcessInstanceTimelineService>(relaxed = true), jdbc,
                ledger, notifications, mockk<TaskRepository>(relaxed = true), mockk<HistoricVariableArchiver>(relaxed = true))

            val incidentId = tx.execute { failure.fail(process, failedOccurrence, operation, "ROUTE_TEMPORARY_FAILURE", IncidentSource.PROCESS_ENGINE) }!!
            assertEquals(ProcessStatus.FAILED, instance.status)
            assertEquals(setOf(failedOccurrence, waitingOccurrence), ledger.marking(process).map { it.id }.toSet())
            assertFalse(tx.execute { OccurrenceJoinScanner(repository, mapper, work,
                OccurrenceRoutingCoordinator(repository, mapper, mockk<GatewayService>(), ledger, work, jdbc,
                    mockk<TaskRepository>(relaxed = true), mockk<HistoricVariableArchiver>(relaxed = true),
                    mockk<ProcessInstanceTimelineService>(relaxed = true), mockk<MetricsService>(relaxed = true)), ledger, jdbc)
                .scan(process, 8) > 0 }!!)

            val incident = Incident(id = incidentId, processInstanceId = process, nodeId = "failed-node", source = IncidentSource.PROCESS_ENGINE,
                message = "ROUTE_TEMPORARY_FAILURE", externalReferenceId = "work:$operation:attempt:1", executionTokenId = failedOccurrence)
            val incidentRepository = mockk<IncidentRepository>()
            every { incidentRepository.save(any()) } answers { firstArg() }
            val incidentEvents = mockk<IncidentEventRepository>()
            every { incidentEvents.save(any()) } answers { firstArg<IncidentEvent>() }
            val retry = OccurrenceIncidentRetryService(incidentRepository, incidentEvents, repository, ledger, work,
                mockk<ProcessInstanceTimelineService>(relaxed = true), jdbc)
            tx.execute { retry.retry(incident, "operator") }
            assertEquals(ProcessStatus.ACTIVE, instance.status)
            assertEquals("PENDING", jdbc.queryForObject("SELECT state FROM process_execution_work WHERE id=?", String::class.java, operation))
            assertEquals(2, jdbc.queryForObject("SELECT attempt FROM process_execution_work WHERE id=?", Int::class.java, operation))
            assertEquals("PENDING", jdbc.queryForObject("SELECT state FROM process_execution_work WHERE id=?", String::class.java, siblingOperation))
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM process_execution_outbox WHERE process_instance_id=? AND state='PENDING'", Long::class.java, process))
            assertEquals(IncidentStatus.ACKNOWLEDGED, incident.status)
            tx.execute { retry.retry(incident, "operator") }
            assertEquals(2, jdbc.queryForObject("SELECT attempt FROM process_execution_work WHERE id=?", Int::class.java, operation))

            val timeline = mockk<ProcessInstanceTimelineService>(relaxed = true)
            val coordinator = OccurrenceRoutingCoordinator(repository, mapper, mockk<GatewayService>(), ledger, work, jdbc,
                mockk<TaskRepository>(relaxed = true), mockk<HistoricVariableArchiver>(relaxed = true), timeline, mockk<MetricsService>(relaxed = true))
            val resumed = tx.execute { coordinator.advance(process, failedOccurrence, operation) }!!
            assertTrue(resumed.fired)
            tx.execute { OccurrenceJoinScanner(repository, mapper, work, coordinator, ledger, jdbc).scan(process, 8) }
            assertEquals(1, ledger.marking(process).count { it.nodeId == "done" })
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND node_id='join' AND status IN ('ACTIVE','WAITING')", Long::class.java, process))
        }
    }

    @Test fun `move stop and delete invalidate only durable model two work`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            Flyway.configure().dataSource(data).load().migrate()
            val jdbc = JdbcTemplate(data)
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val mapper = ObjectMapper()
            val xml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="lifecycle">
                <serviceTask id="source"/><serviceTask id="target"/><endEvent id="end"/>
                <sequenceFlow id="source-target" sourceRef="source" targetRef="target"/><sequenceFlow id="target-end" sourceRef="target" targetRef="end"/>
                </process></definitions>"""
            val definitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('lifecycle',1,?) RETURNING id", Long::class.java, xml)!!
            val process = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[\"source\"]'::jsonb,'[\"source\"]'::jsonb,2) RETURNING id", Long::class.java, definitionId)!!
            val instance = ProcessInstance(id = process, processDefinition = ProcessDefinition(id = definitionId, key = "lifecycle", definitionJson = xml), status = ProcessStatus.ACTIVE, currentNode = listOf("source"), nodeHistory = listOf("source"), executionModelVersion = 2)
            val repository = mockk<ProcessInstanceRepository>()
            every { repository.findByIdForUpdate(process) } answers {
                jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, process)
                instance
            }
            every { repository.save(any()) } answers {
                val saved = firstArg<ProcessInstance>()
                jdbc.update("UPDATE process_instance SET status=?,current_nodes=CAST(? AS jsonb),node_history=CAST(? AS jsonb) WHERE id=?",
                    saved.status.name, mapper.writeValueAsString(saved.currentNode), mapper.writeValueAsString(saved.nodeHistory), saved.id)
                saved
            }
            every { repository.delete(any()) } answers { jdbc.update("DELETE FROM process_instance WHERE id=?", process); Unit }
            val ledger = ExecutionTokenLedger(jdbc)
            val work = OccurrenceWorkStore(jdbc)
            val notifications = OccurrenceNotifications(jdbc, mapper)
            val taskRepository = mockk<TaskRepository>(relaxed = true)
            val archiver = mockk<HistoricVariableArchiver>(relaxed = true)
            val manager = ProcessInstanceLifecycleManager(
                repository, mockk<ProcessVariableRepository>(relaxed = true), mockk<TaskVariableRepository>(relaxed = true),
                taskRepository, mockk<WorkerRequestRepository>(relaxed = true), mapper,
                mockk<MessageSubscriptionService>(relaxed = true), mockk<MetricsService>(relaxed = true),
                mockk<ProcessInstanceTimelineService>(relaxed = true), mockk<ProcessUserTaskHandler>(relaxed = true), archiver,
                occurrenceLedger = ledger, occurrenceWork = work, occurrenceNotifications = notifications, jdbc = jdbc
            )
            val token = tx.execute {
                val value = ledger.initialize(process, UUID.randomUUID(), listOf(TokenDestination("source", null))).tokenIds.single()
                work.schedule(process, value, UUID.randomUUID(), "EXECUTE")
                value
            }!!
            val sourceOperation = jdbc.queryForObject("SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=?", UUID::class.java, process, token)!!

            val moved = tx.execute { manager.moveProcessNode(process, "source", "target") }!!
            assertEquals(listOf("target"), moved.currentNode)
            assertEquals("CONSUMED", jdbc.queryForObject("SELECT status FROM process_execution_token WHERE id=?", String::class.java, token))
            assertEquals("CANCELLED", jdbc.queryForObject("SELECT state FROM process_execution_work WHERE id=?", String::class.java, sourceOperation))
            val targetToken = ledger.marking(process).single().id
            val targetOperation = jdbc.queryForObject("SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=?", UUID::class.java, process, targetToken)!!

            val stopped = tx.execute { manager.stopProcessInstance(process) }!!
            assertEquals(ProcessStatus.CANCELLED, stopped.status)
            assertTrue(ledger.marking(process).isEmpty())
            assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM process_execution_token WHERE id=?", String::class.java, targetToken))
            assertEquals("CANCELLED", jdbc.queryForObject("SELECT state FROM process_execution_work WHERE id=?", String::class.java, targetOperation))

            val coordinator = OccurrenceRoutingCoordinator(repository, mapper, mockk<GatewayService>(), ledger, work, jdbc,
                taskRepository, archiver, mockk<ProcessInstanceTimelineService>(relaxed = true), mockk<MetricsService>(relaxed = true))
            val stale = assertThrows(TokenLedgerException::class.java) { tx.execute { coordinator.advance(process, targetToken, targetOperation) } }
            assertEquals("STALE_SOURCE", stale.code)

            tx.execute { manager.deleteProcessInstance(process) }
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_instance WHERE id=?", Long::class.java, process))
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=?", Long::class.java, process))
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_execution_work WHERE process_instance_id=?", Long::class.java, process))
        }
    }
}
