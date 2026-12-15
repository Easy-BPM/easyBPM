package com.easy.bpm.integration

import com.easy.bpm.service.process.tokens.*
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ExecutionTokenLedgerIntegrationTest {
    @Test fun `populated upgrade durable joins ownership rollback concurrency and cleanup`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            val jdbc = JdbcTemplate(data)
            Flyway.configure().dataSource(data).target("49").load().migrate()
            val definition = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('tokens',1,'<xml/>') RETURNING id", Long::class.java)!!
            fun process(version: Int? = null): Long {
                val id = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb) RETURNING id", Long::class.java, definition)!!
                if (version != null) jdbc.update("UPDATE process_instance SET execution_model_version=? WHERE id=?", version, id)
                return id
            }
            val legacy = process()
            Flyway.configure().dataSource(data).load().migrate()
            assertEquals(1, jdbc.queryForObject("SELECT execution_model_version FROM process_instance WHERE id=?", Int::class.java, legacy))
            val ordinaryNew = process()
            assertEquals(1, jdbc.queryForObject("SELECT execution_model_version FROM process_instance WHERE id=?", Int::class.java, ordinaryNew))
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val ledger = ExecutionTokenLedger(jdbc)
            assertThrows(TokenLedgerException::class.java) { tx.execute { ledger.initialize(legacy, UUID.randomUUID(), emptyList()) } }
            assertThrows(TokenLedgerException::class.java) { tx.execute { ledger.advance(legacy, UUID.randomUUID(), listOf(UUID.randomUUID()), emptyList()) } }
            assertThrows(TokenLedgerException::class.java) { tx.execute { ledger.fireJoin(legacy, UUID.randomUUID(), "join", emptyList(), emptyList()) } }
            assertThrows(TokenLedgerException::class.java) { tx.execute { ledger.cancel(legacy) } }
            val id = process(2)
            for (invalid in listOf("bad\u0000name", "bad\uD800", "bad\uDC00")) {
                assertEquals("INVALID_DESTINATION", assertThrows(TokenLedgerException::class.java) { tx.execute { ledger.initialize(id, UUID.randomUUID(), listOf(TokenDestination(invalid, null))) } }.code)
            }
            val initial = UUID.randomUUID()
            val destinations = listOf(TokenDestination("join", "a"), TokenDestination("join", "b"), TokenDestination("join", "a"))
            val initialized = tx.execute { ledger.initialize(id, initial, destinations) }!!
            assertTrue(initialized.applied)
            val replayed = tx.execute { ledger.initialize(id, initial, destinations) }!!
            assertFalse(replayed.applied)
            assertEquals(initialized.tokenIds, replayed.tokenIds)
            assertThrows(TokenLedgerException::class.java) { tx.execute { ledger.initialize(id, initial, emptyList()) } }
            val flows = listOf(ExecutionFlow("a", "left", "join"), ExecutionFlow("b", "right", "join"), ExecutionFlow("out1", "join", "work"), ExecutionFlow("out2", "join", "work"))
            val firing = UUID.randomUUID()
            val downstream = listOf(TokenDestination("work", "out1"), TokenDestination("work", "out2"))
            val pool = Executors.newFixedThreadPool(2)
            try {
                val results = (1..2).map { pool.submit<JoinFiring> { tx.execute { ledger.fireJoin(id, firing, "join", flows, downstream) }!! } }.map { it.get(20, TimeUnit.SECONDS) }
                assertEquals(1, results.count { !it.replay })
                assertEquals(results[0].tokenIds, results[1].tokenIds)
                assertEquals(2, results[0].tokenIds.size)
            } finally { pool.shutdownNow() }
            val reconstructed = ExecutionTokenLedger(jdbc)
            assertEquals(3, reconstructed.marking(id).size)
            val before = reconstructed.marking(id).map { it.id }.toSet()
            assertThrows(TokenLedgerException::class.java) { tx.execute { reconstructed.advance(id, UUID.randomUUID(), listOf(before.first(), UUID.randomUUID()), emptyList()) } }
            assertEquals(before, reconstructed.marking(id).map { it.id }.toSet())
            val other = process(2)
            assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) {
                jdbc.update("INSERT INTO process_execution_token(id,process_instance_id,node_id,incoming_flow_id,birth_transition_id,status) VALUES (?,?,'invalid',null,?,'ACTIVE')", UUID.randomUUID(), other, initial)
            }
            assertThrows(TokenLedgerException::class.java) { tx.execute { reconstructed.advance(other, UUID.randomUUID(), listOf(before.first()), emptyList()) } }
            assertThrows(TokenLedgerException::class.java) { tx.execute { reconstructed.initialize(other, initial, destinations) } }
            val raceOwners = listOf(process(2), process(2))
            val sharedKey = UUID.randomUUID()
            val racePool = Executors.newFixedThreadPool(2)
            try {
                val outcomes = raceOwners.map { owner -> racePool.submit<String> {
                    try { tx.execute { ledger.initialize(owner, sharedKey, listOf(TokenDestination("客户😀", "流😀"))) }; "SUCCESS" }
                    catch (failure: TokenLedgerException) { failure.code }
                } }.map { it.get(20, TimeUnit.SECONDS) }
                assertEquals(1, outcomes.count { it == "SUCCESS" })
                assertTrue(outcomes.all { it in setOf("SUCCESS", "TRANSITION_CONFLICT", "TRANSITION_SCOPE_MISMATCH") })
                assertEquals(1, raceOwners.sumOf { ledger.marking(it).size })
            } finally { racePool.shutdownNow() }
            val waiting = process(2)
            tx.execute { ledger.initialize(waiting, UUID.randomUUID(), listOf(TokenDestination("join", "a"), TokenDestination("right", null))) }
            val waitingKey = UUID.randomUUID()
            assertFalse(tx.execute { ledger.fireJoin(waiting, waitingKey, "join", flows, downstream) }!!.fired)
            val upstream = ledger.marking(waiting).single { it.nodeId == "right" }
            tx.execute { ledger.advance(waiting, UUID.randomUUID(), listOf(upstream.id), emptyList()) }
            val resumed = tx.execute { ledger.fireJoin(waiting, waitingKey, "join", flows, downstream) }!!
            assertTrue(resumed.fired)
            jdbc.update("UPDATE process_instance SET status='COMPLETED' WHERE id=?", waiting)
            assertEquals(resumed.tokenIds, tx.execute { ledger.fireJoin(waiting, waitingKey, "join", flows, downstream) }!!.tokenIds)
            assertThrows(TokenLedgerException::class.java) { tx.execute { ledger.fireJoin(waiting, UUID.randomUUID(), "join", flows, downstream) } }
            jdbc.update("DELETE FROM process_instance WHERE id=?", id)
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=?", Long::class.java, id))
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_token_transition_source WHERE process_instance_id=?", Long::class.java, id))
        }
    }
}
