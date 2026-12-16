package com.easy.bpm.integration

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.process.ProcessDefinition
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.repository.task.TaskRepository
import com.easy.bpm.model.task.Task
import com.easy.bpm.service.process.ProcessInstanceTimelineService
import com.easy.bpm.service.variable.HistoricVariableArchiver
import com.easy.bpm.service.process.GatewayService
import com.easy.bpm.service.process.tokens.*
import com.easy.bpm.service.process.ProcessWorkerCallbackService
import com.easy.bpm.service.process.ProcessNavigator
import com.easy.bpm.service.process.ProcessExecutionEngine
import com.easy.bpm.service.process.ServiceTaskOutputMapper
import com.easy.bpm.service.process.ProcessVariableManager
import com.easy.bpm.service.process.handler.ProcessWorkerCallbackHandler
import com.easy.bpm.service.metrics.MetricsService
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.UUID

class OccurrenceRoutingCoordinatorIntegrationTest {
    @Test fun `duplicate model two task completion cannot create another downstream occurrence`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            Flyway.configure().dataSource(data).load().migrate()
            val jdbc = JdbcTemplate(data)
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val mapper = ObjectMapper()
            val xml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="duplicate-task">
                <userTask id="review"/><endEvent id="done"/><sequenceFlow id="next" sourceRef="review" targetRef="done"/>
                </process></definitions>"""
            val definitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('duplicate-task',1,?) RETURNING id", Long::class.java, xml)!!
            val process = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[\"review\"]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, definitionId)!!
            val instance = ProcessInstance(id = process, processDefinition = ProcessDefinition(id = definitionId, key = "duplicate-task", definitionJson = xml), status = ProcessStatus.ACTIVE, currentNode = listOf("review"), executionModelVersion = 2)
            val repository = mockk<ProcessInstanceRepository>()
            every { repository.findByIdForUpdate(process) } answers { jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, process); instance }
            every { repository.save(any()) } answers { firstArg() }
            val ledger = ExecutionTokenLedger(jdbc)
            val work = OccurrenceWorkStore(jdbc)
            val notifications = OccurrenceNotifications(jdbc, mapper)
            val taskRepository = mockk<TaskRepository>()
            val token = tx.execute {
                val id = ledger.initialize(process, UUID.randomUUID(), listOf(TokenDestination("review", null))).tokenIds.single()
                val operation = UUID.randomUUID()
                work.schedule(process, id, operation, "EXECUTE")
                jdbc.update("UPDATE process_execution_work SET entered_at=clock_timestamp() WHERE id=?", operation)
                id
            }!!
            val taskId = jdbc.queryForObject("INSERT INTO task(process_instance_id,node_id,status,created_at,execution_token_id) VALUES (?,'review','PENDING',now(),?) RETURNING id", Long::class.java, process, token)!!
            val task = Task(id = taskId, processInstanceId = process, nodeId = "review", executionTokenId = token)
            every { taskRepository.findByIdForUpdate(taskId) } returns java.util.Optional.of(task)
            val timeline = mockk<ProcessInstanceTimelineService>(relaxed = true)
            val routing = OccurrenceRoutingCoordinator(repository, mapper, mockk<GatewayService>(), ledger, work, jdbc,
                taskRepository, mockk<HistoricVariableArchiver>(relaxed = true), timeline, mockk<MetricsService>(relaxed = true))
            val completion = OccurrenceTaskCompletion(repository, taskRepository, mapper, ledger, routing, notifications, timeline, jdbc)
            val first = tx.execute { completion.tryComplete(taskId, "reviewer", emptyMap(), { }, { _, _, _ -> }, { t -> t.status = com.easy.bpm.enum.TaskStatus.COMPLETED }) }
            assertTrue(first!!)
            assertEquals(1, ledger.marking(process).count { it.nodeId == "done" })
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND node_id='done'", Long::class.java, process))
            val duplicate = assertThrows(IllegalStateException::class.java) {
                tx.execute { completion.tryComplete(taskId, "reviewer", emptyMap(), { }, { _, _, _ -> }, { }) }
            }
            assertTrue(duplicate.message.orEmpty().contains("already completed"))
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND node_id='done'", Long::class.java, process))
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_execution_work WHERE process_instance_id=? AND execution_token_id IN (SELECT id FROM process_execution_token WHERE node_id='done')", Long::class.java, process))
        }
    }

    @Test fun `duplicate model two worker result is idempotent by occurrence attempt and fence`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            Flyway.configure().dataSource(data).load().migrate()
            val jdbc = JdbcTemplate(data)
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val mapper = ObjectMapper()
            val xml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="duplicate-worker">
                <serviceTask id="http"/><endEvent id="done"/><sequenceFlow id="next" sourceRef="http" targetRef="done"/></process></definitions>"""
            val definitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('duplicate-worker',1,?) RETURNING id", Long::class.java, xml)!!
            val process = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[\"http\"]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, definitionId)!!
            val instance = ProcessInstance(id = process, processDefinition = ProcessDefinition(id = definitionId, key = "duplicate-worker", definitionJson = xml), status = ProcessStatus.ACTIVE, currentNode = listOf("http"), executionModelVersion = 2)
            val repository = mockk<ProcessInstanceRepository>()
            every { repository.findByIdForUpdate(process) } answers { jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, process); instance }
            every { repository.save(any()) } answers { firstArg() }
            val ledger = ExecutionTokenLedger(jdbc)
            val work = OccurrenceWorkStore(jdbc)
            val token = tx.execute { ledger.initialize(process, UUID.randomUUID(), listOf(TokenDestination("http", null))).tokenIds.single() }!!
            val operation = UUID.randomUUID()
            val fence = UUID.randomUUID()
            tx.execute {
                work.schedule(process, token, operation, "EXECUTE")
                jdbc.update("UPDATE process_execution_work SET state='RUNNING',attempt=1,fence=?,entered_at=now(),lease_until=now()+interval '2 minutes' WHERE id=?", fence, operation)
            }
            val routing = OccurrenceRoutingCoordinator(repository, mapper, mockk<GatewayService>(), ledger, work, jdbc,
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
            val callback = ProcessWorkerCallbackService(mockk<MetricsService>(relaxed = true), mockk<ProcessNavigator>(), mockk<ProcessExecutionEngine>(),
                mockk<ProcessWorkerCallbackHandler>(), repository, jdbc, routing, mockk<OccurrenceFailureService>(), mapper,
                mockk(relaxed = true), mockk(relaxed = true))
            repeat(2) { tx.execute { callback.handleOccurrenceResult(process, "http", token, operation, 1, fence, mapOf("ok" to "true"), null) } }
            assertEquals(1, ledger.marking(process).count { it.nodeId == "done" })
            assertEquals("SUCCEEDED", jdbc.queryForObject("SELECT state FROM process_execution_work WHERE id=?", String::class.java, operation))
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND node_id='done'", Long::class.java, process))
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_execution_work WHERE process_instance_id=? AND state='SUCCEEDED'", Long::class.java, process))
        }
    }

    @Test fun `model two error boundary resolves only its occurrence and releases a waiting join`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            Flyway.configure().dataSource(data).load().migrate()
            val jdbc = JdbcTemplate(data)
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val mapper = ObjectMapper()
            val xml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:easy="https://easybpm.local/bpmn/extensions"><process id="boundary-join">
                <serviceTask id="failed"/><boundaryEvent id="recovery" attachedToRef="failed"><extensionElements><easy:node>{"type":"ErrorBoundaryEvent","attachedTo":"failed"}</easy:node></extensionElements></boundaryEvent>
                <serviceTask id="other"/><inclusiveGateway id="join"/><endEvent id="done"/>
                <sequenceFlow id="failed-in" sourceRef="failed" targetRef="join"/>
                <sequenceFlow id="recovery-in" sourceRef="recovery" targetRef="join"/>
                <sequenceFlow id="other-in" sourceRef="other" targetRef="join"/>
                <sequenceFlow id="exit" sourceRef="join" targetRef="done"/>
                </process></definitions>"""
            val definitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('boundary-join',1,?) RETURNING id", Long::class.java, xml)!!
            val process = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, definitionId)!!
            val instance = ProcessInstance(id = process, processDefinition = ProcessDefinition(id = definitionId, key = "boundary-join", definitionJson = xml), status = ProcessStatus.ACTIVE, executionModelVersion = 2)
            val repository = mockk<ProcessInstanceRepository>()
            every { repository.findByIdForUpdate(process) } answers {
                jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, process)
                instance
            }
            every { repository.save(any()) } answers { firstArg() }
            val ledger = ExecutionTokenLedger(jdbc)
            val work = OccurrenceWorkStore(jdbc)
            val tokens = tx.execute {
                val ids = ledger.initialize(process, UUID.randomUUID(), listOf(TokenDestination("failed", null), TokenDestination("join", "other-in"))).tokenIds
                ids.forEach { work.schedule(process, it, UUID.randomUUID(), "EXECUTE") }
                ids
            }!!
            val failed = ledger.marking(process).single { it.nodeId == "failed" }.id
            val sibling = ledger.marking(process).single { it.nodeId == "join" }.id
            val operation = jdbc.queryForObject("SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=?", UUID::class.java, process, failed)!!
            val coordinator = OccurrenceRoutingCoordinator(repository, mapper, mockk<GatewayService>(), ledger, work, jdbc,
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

            val recovered = tx.execute { coordinator.errorBoundary(process, failed, operation, "recovery") }!!
            assertTrue(recovered.fired)
            val recoveryArrival = ledger.marking(process).single { it.nodeId == "join" && it.id != sibling }.id
            tx.execute { OccurrenceJoinScanner(repository, mapper, work, coordinator, ledger, jdbc).scan(process, 8) }

            assertEquals(1, ledger.marking(process).count { it.nodeId == "done" })
            assertTrue(ledger.marking(process).none { it.id == recoveryArrival || it.id == sibling })
            assertEquals(2, tokens.size)
            assertEquals("CONSUMED", jdbc.queryForObject("SELECT status FROM process_execution_token WHERE id=?", String::class.java, failed))
        }
    }

    @Test fun `postgres OR journeys wait for selected arrivals and recover after service reconstruction`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            Flyway.configure().dataSource(data).load().migrate()
            val jdbc = JdbcTemplate(data)
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val mapper = ObjectMapper()
            val owners = mutableMapOf<Long, ProcessInstance>()
            val repository = mockk<ProcessInstanceRepository>()
            every { repository.findByIdForUpdate(any()) } answers {
                val id = firstArg<Long>()
                jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, id)
                owners[id]
            }
            every { repository.save(any()) } answers { firstArg() }
            val trueConditions = java.util.concurrent.atomic.AtomicReference(setOf("take-a", "take-b", "to-join"))
            val gateway = mockk<GatewayService>()
            every { gateway.evaluateCondition(any(), any()) } answers { firstArg<String>() in trueConditions.get() }
            val ledger = ExecutionTokenLedger(jdbc)
            val work = OccurrenceWorkStore(jdbc)
            fun coordinator() = OccurrenceRoutingCoordinator(repository, mapper, gateway, ledger, work, jdbc,
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
            fun scanner() = OccurrenceJoinScanner(repository, mapper, work, coordinator(), ledger, jdbc)
            val xml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="or-journey">
                <inclusiveGateway id="split" default="default-c"/><serviceTask id="a"/><serviceTask id="b"/><exclusiveGateway id="choose-b"/>
                <endEvent id="outside"/><inclusiveGateway id="join"/><endEvent id="done"/><endEvent id="joined-extra"/>
                <inclusiveGateway id="outer" default="outer-default"/><inclusiveGateway id="inner" default="inner-default"/>
                <serviceTask id="nested-a"/><serviceTask id="nested-b"/><inclusiveGateway id="nested-join"/><endEvent id="nested-done"/>
                <inclusiveGateway id="loop-gate" default="loop-exit"/><serviceTask id="loop-task"/><endEvent id="loop-done"/>
                <sequenceFlow id="take-a" sourceRef="split" targetRef="a"><conditionExpression>take-a</conditionExpression></sequenceFlow>
                <sequenceFlow id="take-b" sourceRef="split" targetRef="b"><conditionExpression>take-b</conditionExpression></sequenceFlow>
                <sequenceFlow id="default-c" sourceRef="split" targetRef="outside"/>
                <sequenceFlow id="a-join" sourceRef="a" targetRef="join"/>
                <sequenceFlow id="b-choose" sourceRef="b" targetRef="choose-b"/>
                <sequenceFlow id="to-join" sourceRef="choose-b" targetRef="join"><conditionExpression>to-join</conditionExpression></sequenceFlow>
                <sequenceFlow id="to-outside" sourceRef="choose-b" targetRef="outside"/>
                <sequenceFlow id="join-done" sourceRef="join" targetRef="done"/>
                <sequenceFlow id="join-extra" sourceRef="join" targetRef="joined-extra"><conditionExpression>join-extra</conditionExpression></sequenceFlow>
                <sequenceFlow id="outer-inner" sourceRef="outer" targetRef="inner"><conditionExpression>outer-inner</conditionExpression></sequenceFlow>
                <sequenceFlow id="outer-default" sourceRef="outer" targetRef="outside"/>
                <sequenceFlow id="inner-a" sourceRef="inner" targetRef="nested-a"><conditionExpression>inner-a</conditionExpression></sequenceFlow>
                <sequenceFlow id="inner-b" sourceRef="inner" targetRef="nested-b"><conditionExpression>inner-b</conditionExpression></sequenceFlow>
                <sequenceFlow id="inner-default" sourceRef="inner" targetRef="outside"/>
                <sequenceFlow id="nested-a-join" sourceRef="nested-a" targetRef="nested-join"/>
                <sequenceFlow id="nested-b-join" sourceRef="nested-b" targetRef="nested-join"/>
                <sequenceFlow id="nested-done-flow" sourceRef="nested-join" targetRef="nested-done"/>
                <sequenceFlow id="loop-next" sourceRef="loop-gate" targetRef="loop-task"><conditionExpression>loop-next</conditionExpression></sequenceFlow>
                <sequenceFlow id="loop-exit" sourceRef="loop-gate" targetRef="loop-done"/>
                <sequenceFlow id="loop-back" sourceRef="loop-task" targetRef="loop-gate"/>
                </process></definitions>"""

            fun newProcess(suffix: String): Long {
                val definitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES (?,1,?) RETURNING id", Long::class.java, "or-$suffix", xml)!!
                val id = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, definitionId)!!
                owners[id] = ProcessInstance(id = id, processDefinition = ProcessDefinition(id = definitionId, key = "or-$suffix", definitionJson = xml), status = ProcessStatus.ACTIVE, executionModelVersion = 2)
                return id
            }
            fun start(id: Long): List<UUID> = tx.execute {
                val token = ledger.initialize(id, UUID.randomUUID(), listOf(TokenDestination("split", null))).tokenIds.single()
                work.schedule(id, token, UUID.randomUUID(), "EXECUTE")
                token
            }!!.let { token ->
                tx.execute { coordinator().advance(id, token, jdbc.queryForObject("SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=?", UUID::class.java, id, token)!!) }!!.tokenIds
            }
            fun advance(id: Long, token: UUID) = tx.execute {
                val operation = jdbc.queryForObject("SELECT id FROM process_execution_work WHERE process_instance_id=? AND execution_token_id=? AND kind='EXECUTE' AND state='PENDING'", UUID::class.java, id, token)
                    ?: error("Expected pending execution work for $token")
                coordinator().advance(id, token, operation)
            }!!

            // Both selected branches arrive in reverse order. The first waits; a fresh set
            // of service objects then resumes from the PostgreSQL marking after the second.
            val both = newProcess("both")
            val selected = start(both)
            assertEquals(2, selected.size)
            val a = selected.single { ledger.marking(both).firstOrNull { t -> t.id == it }?.incomingFlowId == "take-a" }
            val b = selected.single { it != a }
            val bAtChoice = advance(both, b).tokenIds.single()
            assertEquals("choose-b", ledger.marking(both).single { it.id == bAtChoice }.nodeId)
            val bAtJoin = advance(both, bAtChoice).tokenIds.single()
            assertEquals("join", ledger.marking(both).single { it.id == bAtJoin }.nodeId)
            tx.execute { work.markingChanged(both) }
            assertTrue(tx.execute { scanner().scan(both, 8) }!! >= 1)
            assertEquals(1, ledger.marking(both).count { it.nodeId == "join" })
            assertTrue(ledger.marking(both).any { it.nodeId == "a" })
            advance(both, a)
            tx.execute { work.markingChanged(both) }
            val restartedLedger = ExecutionTokenLedger(jdbc)
            val restartedWork = OccurrenceWorkStore(jdbc)
            fun restartedCoordinator() = OccurrenceRoutingCoordinator(repository, mapper, gateway, restartedLedger, restartedWork, jdbc,
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
            val restartedScanner = OccurrenceJoinScanner(repository, mapper, restartedWork, restartedCoordinator(), restartedLedger, jdbc)
            assertTrue(tx.execute { restartedScanner.scan(both, 8) }!! >= 1)
            assertEquals(1, restartedLedger.marking(both).count { it.nodeId == "done" })
            assertTrue(restartedLedger.marking(both).none { it.nodeId == "join" })

            // Two independent task completions start together; the process row lock
            // must serialize arrivals and the join must create one downstream firing.
            val concurrent = newProcess("concurrent")
            val concurrentBranches = start(concurrent)
            val startGate = java.util.concurrent.CountDownLatch(1)
            val readyGate = java.util.concurrent.CountDownLatch(2)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            val arrivals = try {
                concurrentBranches.map { branch -> pool.submit<com.easy.bpm.service.process.tokens.OccurrenceAdvance> {
                    readyGate.countDown()
                    check(startGate.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    advance(concurrent, branch)
                } }
            } finally {
                check(readyGate.await(5, java.util.concurrent.TimeUnit.SECONDS))
                startGate.countDown()
            }
            val arrivalResults = try { arrivals.map { it.get(20, java.util.concurrent.TimeUnit.SECONDS) } }
                finally { pool.shutdownNow() }
            assertTrue(arrivalResults.all { it.fired })
            ledger.marking(concurrent).filter { it.nodeId == "choose-b" }.forEach { advance(concurrent, it.id) }
            val concurrentScanner = OccurrenceJoinScanner(repository, mapper, work, coordinator(), ledger, jdbc)
            tx.execute { concurrentScanner.scan(concurrent, 8) }
            assertEquals(1, ledger.marking(concurrent).count { it.nodeId == "done" })
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_execution_work w JOIN process_execution_token t ON t.id=w.execution_token_id WHERE w.process_instance_id=? AND t.node_id='done'", Long::class.java, concurrent))

            // No matching nondefault route selects the native default flow.
            trueConditions.set(emptySet())
            val defaulted = newProcess("default")
            val defaultOutput = start(defaulted).single()
            assertEquals("outside", ledger.marking(defaulted).single { it.id == defaultOutput }.nodeId)

            // One extra arrival on the same incoming flow remains a distinct
            // occurrence and produces a second join firing after reconstruction.
            trueConditions.set(setOf("join-extra"))
            val surplus = newProcess("surplus")
            val surplusTokens = tx.execute {
                val tokens = ledger.initialize(surplus, UUID.randomUUID(), listOf(
                    TokenDestination("join", "a-join"), TokenDestination("join", "a-join"), TokenDestination("join", "to-join")
                )).tokenIds
                tokens.forEach { work.schedule(surplus, it, UUID.randomUUID(), "EXECUTE") }
                work.markingChanged(surplus)
                tokens
            }!!
            val surplusScanner = OccurrenceJoinScanner(repository, mapper, work, coordinator(), ledger, jdbc)
            tx.execute { surplusScanner.scan(surplus, 8) }
            assertEquals(2, ledger.marking(surplus).count { it.nodeId == "done" })
            assertEquals(2, ledger.marking(surplus).count { it.nodeId == "joined-extra" })
            assertEquals(3L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND node_id='join' AND status='CONSUMED'", Long::class.java, surplus))
            assertEquals(3, surplusTokens.size)

            // Nested inclusive splits converge through their own join scope.
            trueConditions.set(setOf("outer-inner", "inner-a", "inner-b"))
            val nested = newProcess("nested")
            val outerToken = tx.execute { ledger.initialize(nested, UUID.randomUUID(), listOf(TokenDestination("outer", null))).tokenIds.single().also { work.schedule(nested, it, UUID.randomUUID(), "EXECUTE") } }!!
            val innerToken = advance(nested, outerToken).tokenIds.single()
            val nestedBranches = advance(nested, innerToken).tokenIds
            assertEquals(2, nestedBranches.size)
            val firstNestedArrival = advance(nested, nestedBranches.first()).tokenIds.single()
            tx.execute { work.markingChanged(nested); scanner().scan(nested, 8) }
            assertEquals(1, ledger.marking(nested).count { it.nodeId == "nested-join" })
            advance(nested, nestedBranches.last())
            tx.execute { work.markingChanged(nested); scanner().scan(nested, 8) }
            assertEquals(1, ledger.marking(nested).count { it.nodeId == "nested-done" })
            assertTrue(ledger.marking(nested).none { it.id == firstNestedArrival })

            // Two actual loop trips create distinct task occurrences; a third
            // gateway evaluation chooses the configured default exit.
            trueConditions.set(setOf("loop-next"))
            val looping = newProcess("loop")
            val loopGateway = tx.execute { ledger.initialize(looping, UUID.randomUUID(), listOf(TokenDestination("loop-gate", null))).tokenIds.single().also { work.schedule(looping, it, UUID.randomUUID(), "EXECUTE") } }!!
            val task1 = advance(looping, loopGateway).tokenIds.single()
            val gate2 = advance(looping, task1).tokenIds.single()
            val task2 = advance(looping, gate2).tokenIds.single()
            val gate3 = advance(looping, task2).tokenIds.single()
            trueConditions.set(emptySet())
            val loopExit = advance(looping, gate3).tokenIds.single()
            assertEquals("loop-done", ledger.marking(looping).single { it.id == loopExit }.nodeId)
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND node_id='loop-task' AND status='CONSUMED'", Long::class.java, looping))
            assertNotEquals(task1, task2)

            // Only A is activated; the inactive B incoming flow must not block the join.
            trueConditions.set(setOf("take-a"))
            val subset = newProcess("subset")
            val onlyA = start(subset).single()
            val aArrival = advance(subset, onlyA).tokenIds.single()
            tx.execute { work.markingChanged(subset) }
            tx.execute { scanner().scan(subset, 8) }
            assertEquals("done", ledger.marking(subset).single { it.id != aArrival }.nodeId)
            assertTrue(ledger.marking(subset).none { it.nodeId == "join" })

            // B is activated, but its XOR path ends elsewhere. The conservative join
            // waits while B can still reach it, then fires after that work resolves.
            trueConditions.set(setOf("take-a", "take-b"))
            val elsewhere = newProcess("elsewhere")
            val branches = start(elsewhere)
            val branchA = branches.single { ledger.marking(elsewhere).single { t -> t.id == it }.incomingFlowId == "take-a" }
            val branchB = branches.single { it != branchA }
            val aToJoin = advance(elsewhere, branchA).tokenIds.single()
            tx.execute { work.markingChanged(elsewhere); scanner().scan(elsewhere, 8) }
            assertEquals(1, ledger.marking(elsewhere).count { it.nodeId == "join" })
            val bToXor = advance(elsewhere, branchB).tokenIds.single()
            assertEquals("choose-b", ledger.marking(elsewhere).single { it.id == bToXor }.nodeId)
            val bOutside = advance(elsewhere, bToXor).tokenIds.single()
            assertEquals("outside", ledger.marking(elsewhere).single { it.id == bOutside }.nodeId)
            tx.execute { work.markingChanged(elsewhere); scanner().scan(elsewhere, 8) }
            assertEquals(1, ledger.marking(elsewhere).count { it.nodeId == "done" })
            assertTrue(ledger.marking(elsewhere).none { it.id == aToJoin })
        }
    }

    @Test fun `atomic routing creates recoverable same-node work and replays without reevaluation`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            Flyway.configure().dataSource(data).load().migrate()
            val jdbc = JdbcTemplate(data)
            val xml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="route">
                <startEvent id="start"/><inclusiveGateway id="or"/><userTask id="human"/>
                <sequenceFlow id="entry" sourceRef="start" targetRef="or"/>
                <sequenceFlow id="a" sourceRef="or" targetRef="human"><conditionExpression>left</conditionExpression></sequenceFlow>
                <sequenceFlow id="b" sourceRef="or" targetRef="human"><conditionExpression>right</conditionExpression></sequenceFlow>
                </process></definitions>"""
            val definitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('route',1,?) RETURNING id", Long::class.java, xml)!!
            val process = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, definitionId)!!
            val definition = ProcessDefinition(id = definitionId, key = "route", definitionJson = xml)
            val instance = ProcessInstance(id = process, processDefinition = definition, status = ProcessStatus.ACTIVE, executionModelVersion = 2)
            val repository = mockk<ProcessInstanceRepository>()
            every { repository.findByIdForUpdate(process) } answers {
                jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, process)
                instance
            }
            every { repository.save(any()) } answers { firstArg() }
            val gateway = mockk<GatewayService>()
            every { gateway.evaluateCondition("left", any()) } returns true
            every { gateway.evaluateCondition("right", any()) } throws IllegalArgumentException("secret-canary")
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val ledger = ExecutionTokenLedger(jdbc)
            val work = OccurrenceWorkStore(jdbc)
            val token = tx.execute { ledger.initialize(process, UUID.randomUUID(), listOf(TokenDestination("or", "entry"))) }!!.tokenIds.single()
            val operation = UUID.randomUUID()
            tx.execute { work.schedule(process, token, operation, "EXECUTE") }
            fun coordinator() = OccurrenceRoutingCoordinator(repository, ObjectMapper(), gateway, ledger, work, jdbc,
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
            assertEquals("CONDITION_FAILED", assertThrows(TokenLedgerException::class.java) { tx.execute { coordinator().advance(process, token, operation) } }.code)
            assertEquals(listOf(token), ledger.marking(process).map { it.id })
            assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_execution_work", Long::class.java))
            every { gateway.evaluateCondition("right", any()) } returns true
            val result = tx.execute { coordinator().advance(process, token, operation) }!!
            assertTrue(result.fired)
            assertEquals(2, result.tokenIds.size)
            assertEquals(setOf("a", "b"), ledger.marking(process).map { it.incomingFlowId }.toSet())
            assertEquals(listOf("human"), instance.currentNode)
            assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM process_execution_work WHERE state='PENDING'", Long::class.java))
            assertEquals(2, work.dueDispatches().size)
            every { gateway.evaluateCondition(any(), any()) } throws IllegalStateException("changed variables must not be evaluated")
            val replay = tx.execute { coordinator().complete(process, token, operation) { _, _ -> error("replay must not reapply output mappings") } }!!
            assertTrue(replay.replay)
            assertEquals(result.tokenIds.sorted(), replay.tokenIds.sorted())
            assertEquals(2, ledger.marking(process).size)
            for (gatewayType in listOf("inclusiveGateway", "parallelGateway")) {
                val joinXml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="join">
                    <userTask id="left"/><userTask id="right"/><$gatewayType id="join"/><endEvent id="end"/>
                    <sequenceFlow id="left-in" sourceRef="left" targetRef="join"/>
                    <sequenceFlow id="right-in" sourceRef="right" targetRef="join"/>
                    <sequenceFlow id="exit" sourceRef="join" targetRef="end"><conditionExpression>blocked-canary</conditionExpression></sequenceFlow>
                    </process></definitions>"""
                val joinDefinitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES (?,1,?) RETURNING id", Long::class.java, gatewayType, joinXml)!!
                val owner = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, joinDefinitionId)!!
                val joinInstance = ProcessInstance(id = owner, processDefinition = ProcessDefinition(id = joinDefinitionId, key = gatewayType, definitionJson = joinXml), status = ProcessStatus.ACTIVE, executionModelVersion = 2)
                every { repository.findByIdForUpdate(owner) } answers {
                    jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, owner)
                    joinInstance
                }
                tx.execute { ledger.initialize(owner, UUID.randomUUID(), listOf(TokenDestination("join", "left-in"), TokenDestination("right", null))) }
                val arrival = ledger.marking(owner).single { it.nodeId == "join" }.id
                val upstream = ledger.marking(owner).single { it.nodeId == "right" }.id
                val joinOperation = UUID.randomUUID()
                tx.execute { work.schedule(owner, arrival, joinOperation, "EXECUTE") }
                every { gateway.evaluateCondition("blocked-canary", any()) } throws IllegalStateException("must not evaluate blocked split")
                assertFalse(tx.execute { coordinator().advance(owner, arrival, joinOperation) }!!.fired)
                verify(exactly = 0) { gateway.evaluateCondition("blocked-canary", any()) }
                tx.execute {
                    val created = ledger.advance(owner, UUID.randomUUID(), listOf(upstream), if (gatewayType == "parallelGateway") listOf(TokenDestination("join", "right-in")) else emptyList())
                    created.tokenIds.forEach { work.schedule(owner, it, UUID.randomUUID(), "EXECUTE") }
                }
                every { gateway.evaluateCondition("blocked-canary", any()) } returns true
                tx.execute { work.markingChanged(owner) }
                val scanner = OccurrenceJoinScanner(repository, ObjectMapper(), work, coordinator(), ledger, jdbc)
                assertEquals(1, tx.execute { scanner.scan(owner, 1) })
                assertTrue(ledger.marking(owner).all { it.nodeId == "end" })
                assertNotNull(tx.execute { work.pendingPass(owner) })
                assertEquals(1, tx.execute { scanner.scan(owner, 1) })
                assertNull(tx.execute { work.pendingPass(owner) })
                clearMocks(gateway, answers = true, recordedCalls = true)
            }
            val cycleXml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="cycle">
                <startEvent id="start"/><inclusiveGateway id="a"/><inclusiveGateway id="b"/><endEvent id="end"/>
                <sequenceFlow id="entry" sourceRef="start" targetRef="a"/>
                <sequenceFlow id="loop" sourceRef="a" targetRef="a"/>
                <sequenceFlow id="unused" sourceRef="b" targetRef="end"/>
                </process></definitions>"""
            val cycleDefinition = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('cycle',1,?) RETURNING id", Long::class.java, cycleXml)!!
            val cycleOwner = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, cycleDefinition)!!
            val cycleInstance = ProcessInstance(id = cycleOwner, processDefinition = ProcessDefinition(id = cycleDefinition, key = "cycle", definitionJson = cycleXml), status = ProcessStatus.ACTIVE, executionModelVersion = 2)
            every { repository.findByIdForUpdate(cycleOwner) } answers {
                jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, cycleOwner)
                cycleInstance
            }
            tx.execute {
                val first = ledger.initialize(cycleOwner, UUID.randomUUID(), listOf(TokenDestination("a", "entry"))).tokenIds.single()
                work.schedule(cycleOwner, first, UUID.randomUUID(), "EXECUTE")
                work.markingChanged(cycleOwner)
            }
            repeat(2) {
                val scanner = OccurrenceJoinScanner(repository, ObjectMapper(), OccurrenceWorkStore(jdbc), coordinator(), ledger, jdbc)
                assertEquals(4, tx.execute { scanner.scan(cycleOwner, 4) })
                assertEquals("a", tx.execute { work.pendingPass(cycleOwner) }!!.cursor)
                assertEquals(1, ledger.marking(cycleOwner).size)
            }
            // Each bounded four-node scan consumes four loop arrivals across two transactions.
            assertEquals(8L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND status='CONSUMED'", Long::class.java, cycleOwner))

            val splitXml = """<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="split-only">
                <startEvent id="start"/><inclusiveGateway id="split"/><endEvent id="left"/><endEvent id="right"/>
                <sequenceFlow id="entry" sourceRef="start" targetRef="split"/><sequenceFlow id="left-flow" sourceRef="split" targetRef="left"/><sequenceFlow id="right-flow" sourceRef="split" targetRef="right"/>
                </process></definitions>"""
            val splitDefinitionId = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('split-only',1,?) RETURNING id", Long::class.java, splitXml)!!
            val splitOwner = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, splitDefinitionId)!!
            val splitInstance = ProcessInstance(id = splitOwner, processDefinition = ProcessDefinition(id = splitDefinitionId, key = "split-only", definitionJson = splitXml), status = ProcessStatus.ACTIVE, executionModelVersion = 2)
            every { repository.findByIdForUpdate(splitOwner) } answers {
                jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, splitOwner)
                splitInstance
            }
            val splitToken = tx.execute {
                val token = ledger.initialize(splitOwner, UUID.randomUUID(), listOf(TokenDestination("split", "entry"))).tokenIds.single()
                work.schedule(splitOwner, token, UUID.randomUUID(), "EXECUTE")
                work.markingChanged(splitOwner)
                token
            }!!
            val splitScanner = OccurrenceJoinScanner(repository, ObjectMapper(), work, coordinator(), ledger, jdbc)
            assertEquals(0, tx.execute { splitScanner.scan(splitOwner, 16) })
            assertEquals(listOf(splitToken), ledger.marking(splitOwner).map { it.id })
            assertNull(tx.execute { work.pendingPass(splitOwner) })
        }
    }
}
