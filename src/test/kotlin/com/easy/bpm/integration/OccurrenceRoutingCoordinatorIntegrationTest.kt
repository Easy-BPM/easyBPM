package com.easy.bpm.integration

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.process.ProcessDefinition
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.repository.process.ProcessInstanceRepository
import com.easy.bpm.service.process.GatewayService
import com.easy.bpm.service.process.tokens.*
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
