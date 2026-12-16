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

class OccurrenceWorkStoreIntegrationTest {
    @Test fun `work dispatch survives rollback reconstruction lease races and newer marking`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
            val jdbc = JdbcTemplate(data)
            Flyway.configure().dataSource(data).target("50").load().migrate()
            val definition = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('work',1,'<xml/>') RETURNING id", Long::class.java)!!
            fun process(version: Int) = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,?) RETURNING id", Long::class.java, definition, version)!!
            val legacy = process(1)
            jdbc.update("INSERT INTO task(process_instance_id,node_id,status,created_at) VALUES (?,'human','PENDING',now())", legacy)
            jdbc.update("INSERT INTO message_subscription(process_instance_id,node_id,message_name,correlation_key) VALUES (?,'wait','message','key')", legacy)
            jdbc.update("INSERT INTO worker_request(process_instance_id,node_id,idempotency_key) VALUES (?,'service','legacy-key')", legacy)
            val legacyCall = process(1)
            val legacyChild = process(1)
            val callMapping = jdbc.queryForObject("""INSERT INTO call_activity_mapping(parent_instance_id,child_instance_id,call_activity_node_id,input_mappings,output_mappings)
                VALUES (?,?,'call','{"input":"childInput"}'::jsonb,'{"output":"parentOutput"}'::jsonb) RETURNING id""", Int::class.java, legacyCall, legacyChild)!!
            Flyway.configure().dataSource(data).load().migrate()
            assertEquals(1, jdbc.queryForObject("SELECT execution_model_version FROM process_instance WHERE id=?", Int::class.java, legacy))
            assertEquals(1, jdbc.queryForObject("SELECT execution_model_version FROM process_instance WHERE id=?", Int::class.java, legacyCall))
            assertEquals(1, jdbc.queryForObject("SELECT execution_model_version FROM process_instance WHERE id=?", Int::class.java, legacyChild))
            jdbc.update("UPDATE task SET assignee='legacy-user' WHERE process_instance_id=?", legacy)
            jdbc.update("UPDATE worker_request SET status='COMPLETED' WHERE process_instance_id=?", legacy)
            jdbc.update("UPDATE message_subscription SET status='RECEIVED' WHERE process_instance_id=?", legacy)
            assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM task WHERE process_instance_id=?", String::class.java, legacy))
            assertEquals("RECEIVED", jdbc.queryForObject("SELECT status FROM message_subscription WHERE process_instance_id=?", String::class.java, legacy))
            assertEquals("COMPLETED", jdbc.queryForObject("SELECT status FROM worker_request WHERE process_instance_id=?", String::class.java, legacy))
            assertNull(jdbc.queryForObject("SELECT execution_token_id FROM task WHERE process_instance_id=?", UUID::class.java, legacy))
            assertNull(jdbc.queryForObject("SELECT execution_token_id FROM message_subscription WHERE process_instance_id=?", UUID::class.java, legacy))
            assertNull(jdbc.queryForObject("SELECT execution_token_id FROM worker_request WHERE process_instance_id=?", UUID::class.java, legacy))
            assertEquals(callMapping, jdbc.queryForObject("SELECT id FROM call_activity_mapping WHERE parent_instance_id=? AND child_instance_id=?", Int::class.java, legacyCall, legacyChild))
            assertNull(jdbc.queryForObject("SELECT parent_execution_token_id FROM call_activity_mapping WHERE id=?", UUID::class.java, callMapping))
            assertEquals("{\"input\": \"childInput\"}", jdbc.queryForObject("SELECT input_mappings::text FROM call_activity_mapping WHERE id=?", String::class.java, callMapping))
            // The added nullable occurrence columns leave legacy completion timestamps writable.
            assertEquals(1, jdbc.update("UPDATE worker_request SET completed_at=now() WHERE process_instance_id=? AND idempotency_key=? AND status='COMPLETED'", legacy, "legacy-key"))
            assertEquals(1, jdbc.update("UPDATE message_subscription SET received_at=now() WHERE process_instance_id=? AND node_id='wait' AND status='RECEIVED'", legacy))
            val process = process(2)
            val tx = TransactionTemplate(DataSourceTransactionManager(data))
            val ledger = ExecutionTokenLedger(jdbc)
            var store = OccurrenceWorkStore(jdbc)
            val token = tx.execute { ledger.initialize(process, UUID.randomUUID(), listOf(TokenDestination("task", null))) }!!.tokenIds.single()
            assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) { jdbc.update("INSERT INTO task(process_instance_id,node_id,status,created_at) VALUES (?,'task','PENDING',now())", process) }
            assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) { jdbc.update("INSERT INTO task(process_instance_id,node_id,status,created_at,execution_token_id) VALUES (?,'task','PENDING',now(),?)", legacy, token) }
            val sibling = process(2)
            assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) { jdbc.update("INSERT INTO task(process_instance_id,node_id,status,created_at,execution_token_id) VALUES (?,'task','PENDING',now(),?)", sibling, token) }
            jdbc.update("INSERT INTO task(process_instance_id,node_id,status,created_at,execution_token_id) VALUES (?,'task','PENDING',now(),?)", process, token)
            jdbc.update("INSERT INTO message_subscription(process_instance_id,node_id,message_name,correlation_key,execution_token_id) VALUES (?,'task','message','key',?)", process, token)
            val operation = UUID.randomUUID()
            assertThrows(IllegalStateException::class.java) { tx.execute<Unit> { store.schedule(process, token, operation, "EXECUTE"); store.markingChanged(process); error("rollback") } }
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_execution_work", Long::class.java))
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_join_reevaluation", Long::class.java))
            tx.execute { store.schedule(process, token, operation, "EXECUTE"); store.markingChanged(process) }
            tx.execute { store.schedule(process, token, operation, "EXECUTE") }
            store = OccurrenceWorkStore(jdbc)
            val due = store.dueDispatches().single()
            val pool = Executors.newFixedThreadPool(2)
            val leases = try { (1..2).map { pool.submit<DispatchLease?> { tx.execute { store.lease(process, due.first) } } }.map { it.get(20, TimeUnit.SECONDS) } }
            finally { pool.shutdownNow() }
            val lease = leases.filterNotNull().single()
            jdbc.update("UPDATE process_execution_outbox SET lease_until=clock_timestamp()-INTERVAL '1 second' WHERE id=?", due.first)
            val redelivery = tx.execute { store.lease(process, due.first) }!!
            assertNotEquals(lease.leaseId, redelivery.leaseId)
            assertFalse(tx.execute { store.acknowledge(lease) }!!)
            assertTrue(tx.execute { store.acknowledge(redelivery) }!!)
            assertTrue(store.dueDispatches().isEmpty())
            jdbc.update("UPDATE process_execution_outbox SET available_at=clock_timestamp()-INTERVAL '1 second' WHERE id=?", due.first)
            assertEquals(listOf(process), store.unappliedProcesses())
            assertEquals(1, tx.execute { store.recoverUnapplied(process) })
            val recovered = tx.execute { store.lease(process, due.first) }!!
            tx.execute { store.acknowledge(recovered); store.materialized(process, operation) }
            jdbc.update("UPDATE process_execution_outbox SET available_at=clock_timestamp()-INTERVAL '1 second' WHERE id=?", due.first)
            assertEquals(0, tx.execute { store.recoverUnapplied(process) })
            val pass = tx.execute { store.pendingPass(process) }!!
            tx.execute { store.markingChanged(process) }
            assertFalse(tx.execute { store.checkpoint(process, pass, null) }!!)
            val current = tx.execute { store.pendingPass(process) }!!
            assertTrue(tx.execute { store.checkpoint(process, current, "join") }!!)
            assertEquals("join", tx.execute { store.pendingPass(process) }!!.cursor)
            assertTrue(tx.execute { store.checkpoint(process, current, null) }!!)
            assertNull(tx.execute { store.pendingPass(process) })
            tx.execute { store.markingChanged(process) }
            val scan = tx.execute { store.prepareScan(process, listOf("a", "b", "c")) }!!
            tx.execute { store.scanned(process, scan, "a"); store.markingChanged(process) }
            val rotated = tx.execute { store.prepareScan(process, listOf("a", "b", "c")) }!!
            assertEquals(listOf("b", "c", "a"), rotated.remaining)
            tx.execute { store.scanned(process, rotated, "b") }
            store = OccurrenceWorkStore(jdbc)
            val resumedScan = tx.execute { store.prepareScan(process, listOf("a", "b", "c")) }!!
            assertEquals(listOf("c", "a"), resumedScan.remaining)
            tx.execute { store.scanned(process, resumedScan, "c") }
            val lastScan = tx.execute { store.prepareScan(process, listOf("a", "b", "c")) }!!
            tx.execute { store.scanned(process, lastScan, "a") }
            assertNull(tx.execute { store.pendingPass(process) })
            assertThrows(TokenLedgerException::class.java) { tx.execute { store.schedule(legacy, token, UUID.randomUUID(), "EXECUTE") } }
            assertThrows(TokenLedgerException::class.java) { tx.execute { store.schedule(process(2), token, UUID.randomUUID(), "EXECUTE") } }
            val second = UUID.randomUUID()
            tx.execute { store.schedule(process, token, second, "EXTERNAL"); store.cancel(process) }
            assertNull(tx.execute { store.lease(process, store.dueDispatches().firstOrNull()?.first ?: UUID.randomUUID()) })
            // Existing process deletion explicitly clears tasks (the legacy task FK is not cascading).
            jdbc.update("DELETE FROM task WHERE process_instance_id=?", process)
            jdbc.update("DELETE FROM process_instance WHERE id=?", process)
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_execution_work", Long::class.java))
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_execution_outbox", Long::class.java))
            assertEquals(0L, jdbc.queryForObject("SELECT count(*) FROM process_join_reevaluation", Long::class.java))
        }
    }
}
