package com.easy.bpm.integration

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.messaging.RabbitPublisher
import com.easy.bpm.model.process.*
import com.easy.bpm.model.task.Task
import com.easy.bpm.repository.process.*
import com.easy.bpm.repository.task.TaskRepository
import com.easy.bpm.repository.message.MessageSubscriptionRepository
import com.easy.bpm.service.form.FormService
import com.easy.bpm.service.message.MessageSubscriptionService
import com.easy.bpm.service.process.*
import com.easy.bpm.service.process.handler.*
import com.easy.bpm.service.process.tokens.*
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.*
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.UUID

class OccurrenceNodeEntryIntegrationTest {
    @Test fun `same-node human message timer occurrences materialize once with transactional notifications`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            Flyway.configure().dataSource(data).load().migrate()
            val jdbc = JdbcTemplate(data)
            val mapper = ObjectMapper()
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val xml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:easy="https://easybpm.local/bpmn/extensions"><process id="waits">
                <userTask id="human" name="Review"/>
                <endEvent id="end"/><sequenceFlow id="human-end" sourceRef="human" targetRef="end"/>
                <sequenceFlow id="message-end" sourceRef="message" targetRef="end"/><sequenceFlow id="timer-end" sourceRef="timer" targetRef="end"/>
                <intermediateCatchEvent id="message"><extensionElements><easy:node>{"type":"MessageEvent","properties":{"messageName":"signal","correlationKey":"key"}}</easy:node></extensionElements></intermediateCatchEvent>
                <intermediateCatchEvent id="timer"><extensionElements><easy:node>{"type":"TimerEvent","properties":{"timeoutSeconds":60}}</easy:node></extensionElements></intermediateCatchEvent>
                </process></definitions>"""
            val definitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('waits',1,?) RETURNING id", Long::class.java, xml)!!
            val process = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, definitionId)!!
            val instance = ProcessInstance(id = process, processDefinition = ProcessDefinition(id = definitionId, key = "waits", definitionJson = xml), status = ProcessStatus.ACTIVE, executionModelVersion = 2)
            val instances = mockk<ProcessInstanceRepository>()
            every { instances.findByIdForUpdate(process) } answers { jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, process); instance }
            every { instances.save(any()) } answers {
                val saved = firstArg<ProcessInstance>()
                jdbc.update("UPDATE process_instance SET status=?,current_nodes=CAST(? AS jsonb),error_node_id=?,error_message=? WHERE id=?", saved.status.name, mapper.writeValueAsString(saved.currentNode), saved.errorNodeId, saved.errorMessage, saved.id)
                saved
            }
            val taskRepository = mockk<TaskRepository>()
            every { taskRepository.save(any()) } answers {
                val task = firstArg<Task>()
                if (task.id == 0L) {
                    val id = jdbc.queryForObject("INSERT INTO task(process_instance_id,node_id,status,created_at,execution_token_id,title) VALUES (?,?,'PENDING',now(),?,?) RETURNING id", Long::class.java, task.processInstanceId, task.nodeId, task.executionTokenId, task.title)!!
                    task.copy(id = id)
                } else {
                    jdbc.update("UPDATE task SET status=?,assignee=?,completed_at=? WHERE id=?", task.status.name, task.assignee, task.completedAt, task.id)
                    task
                }
            }
            every { taskRepository.findByIdForUpdate(any()) } answers {
                val id = firstArg<Long>()
                java.util.Optional.ofNullable(jdbc.query("SELECT * FROM task WHERE id=? FOR UPDATE", { rs, _ ->
                    Task(id = id, processInstanceId = rs.getLong("process_instance_id"), nodeId = rs.getString("node_id"),
                        assignee = rs.getString("assignee"), status = com.easy.bpm.enum.TaskStatus.valueOf(rs.getString("status")),
                        executionTokenId = rs.getObject("execution_token_id", UUID::class.java),
                        candidateUsers = jdbc.query("SELECT username FROM task_candidate_user WHERE task_id=?", { row, _ -> row.getString(1) }, id).toMutableSet())
                }, id).singleOrNull())
            }
            val subscriptionRepository = mockk<MessageSubscriptionRepository>()
            fun subscription(id: Long) = jdbc.query("SELECT * FROM message_subscription WHERE id=? FOR UPDATE", { rs, _ ->
                com.easy.bpm.model.message.MessageSubscription(id = rs.getLong("id"), processInstanceId = rs.getLong("process_instance_id"),
                    nodeId = rs.getString("node_id"), messageName = rs.getString("message_name"), correlationKey = rs.getString("correlation_key"),
                    status = com.easy.bpm.enum.MessageSubscriptionStatus.valueOf(rs.getString("status")), timeoutAt = rs.getTimestamp("timeout_at")?.toLocalDateTime(),
                    executionTokenId = rs.getObject("execution_token_id", UUID::class.java), executionAttempt = rs.getInt("execution_attempt"))
            }, id).singleOrNull()
            every { subscriptionRepository.findByIdForUpdate(any()) } answers { subscription(firstArg()) }
            every { subscriptionRepository.findFirstByMessageNameAndCorrelationKeyAndStatusOrderByIdAsc(any(), any(), any()) } answers {
                jdbc.query("SELECT id FROM message_subscription WHERE message_name=? AND correlation_key=? AND status=? AND execution_token_id IS NULL ORDER BY id LIMIT 1 FOR UPDATE", { rs, _ -> rs.getLong(1) }, firstArg<String>(), secondArg<String>(), thirdArg<com.easy.bpm.enum.MessageSubscriptionStatus>().name).singleOrNull()?.let { subscription(it) }
            }
            every { subscriptionRepository.deleteById(any()) } answers { jdbc.update("DELETE FROM message_subscription WHERE id=?", firstArg<Long>()); Unit }
            every { subscriptionRepository.save(any()) } answers {
                val subscription = firstArg<com.easy.bpm.model.message.MessageSubscription>()
                if (subscription.id == 0L) {
                    val id = jdbc.queryForObject("INSERT INTO message_subscription(process_instance_id,node_id,message_name,correlation_key,timeout_at,execution_token_id,execution_attempt) VALUES (?,?,?,?,?,?,?) RETURNING id", Long::class.java, subscription.processInstanceId, subscription.nodeId, subscription.messageName, subscription.correlationKey, subscription.timeoutAt, subscription.executionTokenId, subscription.executionAttempt)!!
                    subscription.copy(id = id)
                } else {
                    jdbc.update("UPDATE message_subscription SET status=?,received_at=?,message_payload=CAST(? AS jsonb) WHERE id=?", subscription.status.name, subscription.receivedAt, mapper.writeValueAsString(subscription.messagePayload), subscription.id)
                    subscription
                }
            }
            val events = mockk<ProcessInstanceEventRepository>()
            every { events.save(any()) } answers {
                val event = firstArg<ProcessInstanceEvent>()
                jdbc.update("INSERT INTO process_instance_event(process_instance_id,node_id,event_type,message,details,actor) VALUES (?,?,?,?,?,?)", event.processInstanceId, event.nodeId, event.eventType.name, event.message, event.details, event.actor)
                event
            }
            val timeline = ProcessInstanceTimelineService(events)
            val variables = mockk<ProcessVariableManager>(relaxed = true)
            every { variables.evaluateCorrelationKey(any(), any()) } returns "key"
            val rabbit = mockk<RabbitPublisher>(relaxed = true)
            val notifications = OccurrenceNotifications(jdbc, mapper)
            val forms = mockk<FormService>(relaxed = true)
            every { forms.getLatestVersionByName(any()) } returns null
            val users = ProcessUserTaskHandler(forms, taskRepository, rabbit, mockk(relaxed = true), variables, timeline, notifications = notifications)
            val subscriptionService = MessageSubscriptionService(subscriptionRepository, jdbc)
            val messages = ProcessMessageNodeHandler(subscriptionService, rabbit, instances, mockk(relaxed = true), variables, timeline, notifications)
            val ledger = ExecutionTokenLedger(jdbc)
            val work = OccurrenceWorkStore(jdbc)
            val occurrenceArchive = mockk<com.easy.bpm.service.variable.HistoricVariableArchiver>(relaxed = true)
            val routing = OccurrenceRoutingCoordinator(instances, mapper, mockk(), ledger, work, jdbc, taskRepository, occurrenceArchive, timeline, mockk(relaxed = true))
            fun entry() = OccurrenceNodeEntry(instances, mapper, users, messages, routing, ledger, work, jdbc,
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
            val initial = tx.execute { ledger.initialize(process, UUID.randomUUID(), listOf("human", "human", "message", "message", "timer", "timer").map { TokenDestination(it, null) }) }!!
            val legacyOwner = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history) VALUES (?,'ACTIVE','[\"message\"]'::jsonb,'[]'::jsonb) RETURNING id", Long::class.java, definitionId)!!
            val legacyInstance = ProcessInstance(id = legacyOwner, processDefinition = instance.processDefinition, status = ProcessStatus.ACTIVE, currentNode = listOf("message"))
            every { instances.findByIdForUpdate(legacyOwner) } answers { jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, legacyOwner); legacyInstance }
            jdbc.update("INSERT INTO message_subscription(process_instance_id,node_id,message_name,correlation_key) VALUES (?,'message','signal','key')", legacyOwner)
            val operations = initial.tokenIds.map { token -> UUID.randomUUID().also { operation -> tx.execute { work.schedule(process, token, operation, "EXECUTE") } } }
            val humanToken = ledger.marking(process).first { it.nodeId == "human" }.id
            val failedOperation = initial.tokenIds.zip(operations).single { it.first == humanToken }.second
            every { variables.applyTaskInputs(any(), any(), any()) } throws IllegalArgumentException("mapping-canary")
            assertThrows(IllegalArgumentException::class.java) { tx.execute { entry().enter(process, failedOperation) } }
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM task", Long::class.java))
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_occurrence_notification", Long::class.java))
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_instance_event", Long::class.java))
            every { variables.applyTaskInputs(any(), any(), any()) } just Runs
            operations.forEach { operation -> assertTrue(tx.execute { entry().enter(process, operation) }!!) }
            operations.forEach { operation -> assertFalse(tx.execute { entry().enter(process, operation) }!!) }
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM task WHERE process_instance_id=?", Long::class.java, process))
            assertEquals(4L, jdbc.queryForObject("SELECT count(*) FROM message_subscription WHERE process_instance_id=?", Long::class.java, process))
            assertEquals(2L, jdbc.queryForObject("SELECT count(DISTINCT correlation_key) FROM message_subscription WHERE node_id='timer'", Long::class.java))
            assertEquals(4, notifications.due().size)
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM process_occurrence_notification n JOIN message_subscription s ON n.payload->>'subscriptionId'=s.id::text AND n.process_instance_id=s.process_instance_id AND n.execution_token_id=s.execution_token_id WHERE n.kind='MESSAGE_EXPECTED'", Long::class.java))
            assertEquals(6L, jdbc.queryForObject("SELECT count(*) FROM process_instance_event", Long::class.java))
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM process_instance_event WHERE details LIKE '%taskId=%'", Long::class.java))
            assertTrue(ledger.marking(process).all { it.status == "WAITING" })
            verify(exactly = 0) { rabbit.publishTaskCreated(any()) }
            verify(exactly = 0) { rabbit.publishMessageExpected(any(), any(), any(), any(), any()) }
            val notification = notifications.due().first()
            val lease = tx.execute { notifications.lease(process, notification.first) }!!
            assertNotNull(mapper.readTree(lease.payload).get("processInstanceId"))
            jdbc.update("UPDATE process_occurrence_notification SET lease_until=clock_timestamp()-INTERVAL '1 second' WHERE id=?", lease.id)
            val replay = tx.execute { notifications.lease(process, lease.id) }!!
            assertEquals(lease.payload, replay.payload)
            assertFalse(tx.execute { notifications.acknowledge(lease) }!!)
            assertTrue(tx.execute { notifications.acknowledge(replay) }!!)
            assertEquals(4L, jdbc.queryForObject("SELECT count(*) FROM process_occurrence_notification", Long::class.java))
            val completion = OccurrenceTaskCompletion(instances, taskRepository, mapper, ledger, routing, notifications, timeline, jdbc)
            val engine = mockk<ProcessExecutionEngine>(relaxed = true)
            val archive = mockk<com.easy.bpm.service.variable.HistoricVariableArchiver>(relaxed = true)
            val tasks = com.easy.bpm.service.task.TaskService(taskRepository, instances, mockk(relaxed = true), mockk(relaxed = true),
                mockk(relaxed = true), forms, mapper, rabbit, mockk(relaxed = true), subscriptionService,
                mockk(relaxed = true), mockk(relaxed = true), timeline, mockk(relaxed = true), archive, engine, occurrenceCompletion = completion)
            val taskId = jdbc.queryForObject("SELECT min(id) FROM task WHERE process_instance_id=?", Long::class.java, process)!!
            jdbc.update("INSERT INTO task_candidate_user(task_id,username) VALUES (?,'allowed')", taskId)
            assertThrows(org.springframework.security.access.AccessDeniedException::class.java) { tx.execute { tasks.completeTask(taskId, "denied", emptySet(), emptyMap()) } }
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            val results = try { (1..2).map { pool.submit<String> {
                try { tx.execute { tasks.completeTask(taskId, "allowed", emptySet(), emptyMap()) }; "COMPLETED" }
                catch (_: IllegalStateException) { "DUPLICATE" }
            } }.map { it.get(20, java.util.concurrent.TimeUnit.SECONDS) } } finally { pool.shutdownNow() }
            assertEquals(listOf("COMPLETED", "DUPLICATE"), results.sorted())
            assertEquals(1, ledger.marking(process).count { it.nodeId == "human" })
            assertEquals(1, ledger.marking(process).count { it.nodeId == "end" })
            assertEquals(5L, jdbc.queryForObject("SELECT count(*) FROM process_occurrence_notification", Long::class.java))
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_instance_event WHERE event_type='TASK_COMPLETED' AND actor='allowed'", Long::class.java))
            verify(exactly = 1) { archive.archiveTaskVariables(any()) }
            verify(exactly = 0) { engine.executeNodes(any(), any(), any()) }
            val delivery = OccurrenceMessageDelivery(instances, subscriptionRepository, variables, mapper, ledger, routing, timeline, mockk(relaxed = true), jdbc)
            val navigator = mockk<ProcessNavigator>(relaxed = true)
            every { navigator.getNextNodes(any(), any(), any()) } returns listOf("end")
            val legacyReceived = ProcessMessageReceivedHandler(instances, subscriptionService, mapper, variables, navigator, mockk(relaxed = true), timeline)
            val runtime = ProcessMessageRuntimeService(instances, mapper, navigator, engine, legacyReceived, mockk(), timeline, mockk(), delivery)
            val deliveryPool = java.util.concurrent.Executors.newFixedThreadPool(2)
            try {
                (1..2).map { deliveryPool.submit { tx.execute { runtime.handleMessageReceived("signal", "key", mapOf("flag" to true)) } } }
                    .forEach { it.get(20, java.util.concurrent.TimeUnit.SECONDS) }
            } finally { deliveryPool.shutdownNow() }
            verify(exactly = 1) { engine.executeNodes(any(), legacyInstance, any()) }
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM message_subscription WHERE process_instance_id=? AND node_id='message' AND status='AWAITING'", Long::class.java, process))
            val inboxRepository = mockk<com.easy.bpm.repository.message.MessageEventInboxRepository>()
            every { inboxRepository.findByMessageId(any()) } answers {
                jdbc.query("SELECT * FROM message_event_inbox WHERE message_id=?", { rs, _ ->
                    com.easy.bpm.model.message.MessageEventInbox(id = rs.getLong("id"), messageId = rs.getString("message_id"), messageName = rs.getString("message_name"), correlationKey = rs.getString("correlation_key"), status = com.easy.bpm.enum.MessageEventInboxStatus.valueOf(rs.getString("status")))
                }, firstArg<String>()).singleOrNull()
            }
            every { inboxRepository.save(any()) } answers {
                val inbox = firstArg<com.easy.bpm.model.message.MessageEventInbox>()
                if (inbox.id == 0L) {
                    val id = jdbc.queryForObject("INSERT INTO message_event_inbox(message_id,message_name,correlation_key,payload) VALUES (?,?,?,CAST(? AS jsonb)) RETURNING id", Long::class.java, inbox.messageId, inbox.messageName, inbox.correlationKey, mapper.writeValueAsString(inbox.payload))!!
                    inbox.copy(id = id)
                } else {
                    jdbc.update("UPDATE message_event_inbox SET status=?,processed_at=?,error_message=? WHERE id=?", inbox.status.name, inbox.processedAt, inbox.errorMessage, inbox.id)
                    inbox
                }
            }
            val processService = mockk<ProcessService>()
            every { processService.handleMessageReceived(any(), any(), any()) } answers {
                val name = firstArg<String>(); val key = secondArg<String>(); val payload = thirdArg<Map<String, Any>?>()
                tx.execute { runtime.handleMessageReceived(name, key, payload) }; Unit
            }
            val inbox = com.easy.bpm.service.message.MessageEventInboxService(inboxRepository, processService)
            val duplicatePool = java.util.concurrent.Executors.newFixedThreadPool(2)
            val accepted = try { (1..2).map { duplicatePool.submit<Boolean> { inbox.acceptExternalMessage("same-event", "signal", "key", mapOf("flag" to false)).duplicate } }.map { it.get(20, java.util.concurrent.TimeUnit.SECONDS) } }
            finally { duplicatePool.shutdownNow() }
            assertEquals(1, accepted.count { it })
            assertTrue(inbox.acceptExternalMessage("same-event", "signal", "key", mapOf("flag" to false)).duplicate)
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM process_instance_event WHERE process_instance_id=? AND event_type='MESSAGE_RECEIVED'", Long::class.java, process))
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM message_subscription WHERE process_instance_id=? AND node_id='message' AND status='RECEIVED'", Long::class.java, process))
            val timeouts = OccurrenceTimerTimeouts(instances, subscriptionRepository, mapper, ledger, routing, timeline, jdbc)
            val timerId = jdbc.queryForObject("SELECT min(id) FROM message_subscription WHERE process_instance_id=? AND node_id='timer'", Long::class.java, process)!!
            jdbc.update("UPDATE message_subscription SET timeout_at=localtimestamp-INTERVAL '1 second' WHERE id=?", timerId)
            val timerPool = java.util.concurrent.Executors.newFixedThreadPool(2)
            val expiries = try { (1..2).map { timerPool.submit<Boolean?> { tx.execute { timeouts.tryTimeout(timerId) } } }.map { it.get(20, java.util.concurrent.TimeUnit.SECONDS) } }
            finally { timerPool.shutdownNow() }
            assertEquals(1, expiries.count { it == true })
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_instance_event WHERE process_instance_id=? AND event_type='TIMER_TRIGGERED'", Long::class.java, process))
            val staleTimer = jdbc.queryForObject("SELECT id FROM message_subscription WHERE process_instance_id=? AND node_id='timer' AND status='AWAITING'", Long::class.java, process)!!
            jdbc.update("UPDATE process_execution_token SET status='CANCELLED' WHERE id=(SELECT execution_token_id FROM message_subscription WHERE id=?)", staleTimer)
            jdbc.update("UPDATE message_subscription SET timeout_at=localtimestamp-INTERVAL '1 second' WHERE id=?", staleTimer)
            assertFalse(tx.execute { timeouts.tryTimeout(staleTimer) }!!)
        }
    }
}
