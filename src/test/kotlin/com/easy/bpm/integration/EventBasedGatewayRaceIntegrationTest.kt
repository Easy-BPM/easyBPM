package com.easy.bpm.integration

import com.easy.bpm.service.process.tokens.EventBasedGatewayRace
import com.easy.bpm.service.process.tokens.ExecutionTokenLedger
import com.easy.bpm.service.process.tokens.OccurrenceWorkStore
import com.easy.bpm.service.process.tokens.TokenDestination
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class EventBasedGatewayRaceIntegrationTest {
    @Test
    fun `message and timer contenders commit only one durable winner`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { postgres ->
            postgres.start()
            val dataSource = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
            Flyway.configure().dataSource(dataSource).load().migrate()
            val jdbc = JdbcTemplate(dataSource)
            val tx = TransactionTemplate(DataSourceTransactionManager(dataSource))
            val definition = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('event-race',1,'{}') RETURNING id", Long::class.java)!!
            val process = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, definition)!!
            val ledger = ExecutionTokenLedger(jdbc)
            val work = OccurrenceWorkStore(jdbc)
            val (activation, contenders) = tx.execute {
                val source = ledger.initialize(process, UUID.randomUUID(), listOf(TokenDestination("race", null))).tokenIds.single()
                val activationId = UUID.randomUUID()
                jdbc.update("INSERT INTO process_event_gateway_activation(id,process_instance_id,gateway_node_id,source_token_id) VALUES (?,?,?,?)", activationId, process, "race", source)
                val tokens = ledger.advance(process, UUID.randomUUID(), listOf(source), listOf(TokenDestination("message-catch", "message-flow"), TokenDestination("timer-catch", "timer-flow")), activationId).tokenIds
                val operationIds = tokens.mapIndexed { index, token ->
                    val operation = UUID.randomUUID()
                    work.schedule(process, token, operation, "EXECUTE")
                    jdbc.update("UPDATE process_execution_work SET entered_at=clock_timestamp() WHERE process_instance_id=? AND id=?", process, operation)
                    if (index == 0) jdbc.update("INSERT INTO message_subscription(process_instance_id,node_id,message_name,correlation_key,status,execution_token_id) VALUES (?,?,'invoice','order-1','AWAITING',?)", process, "message-catch", token)
                    else jdbc.update("INSERT INTO message_subscription(process_instance_id,node_id,message_name,correlation_key,status,timeout_at,execution_token_id) VALUES (?,?,'__internal.timer__','timer-$token','AWAITING',clock_timestamp(),?)", process, "timer-catch", token)
                    token
                }
                activationId to operationIds
            }!!
            val ready = CountDownLatch(2)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val results = contenders.map { token -> pool.submit<com.easy.bpm.service.process.tokens.EventRaceClaim> {
                    ready.countDown(); start.await()
                    tx.execute {
                        jdbc.queryForObject("SELECT id FROM process_instance WHERE id=? FOR UPDATE", Long::class.java, process)
                        EventBasedGatewayRace(jdbc).claim(process, token)
                    }!!
                } }
                ready.await(); start.countDown()
                val claims = results.map { it.get() }.toSet()
                assertEquals(setOf(com.easy.bpm.service.process.tokens.EventRaceClaim.WON, com.easy.bpm.service.process.tokens.EventRaceClaim.LOST), claims)
                assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_event_gateway_activation WHERE id=? AND state='WON'", Long::class.java, activation))
                assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_execution_token WHERE process_instance_id=? AND event_gateway_activation_id=? AND status='ACTIVE'", Long::class.java, process, activation))
                assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM message_subscription WHERE process_instance_id=? AND status='CANCELLED'", Long::class.java, process))
                assertEquals(1L, jdbc.queryForObject("SELECT count(*) FROM process_execution_outbox WHERE process_instance_id=? AND state='CANCELLED'", Long::class.java, process))
            } finally {
                pool.shutdownNow()
            }
        }
    }
}
