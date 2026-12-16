package com.easy.bpm.integration

import com.easy.bpm.messaging.AmqpConfig
import com.easy.bpm.messaging.OccurrenceNotificationPublisher
import com.easy.bpm.service.process.tokens.*
import com.fasterxml.jackson.databind.ObjectMapper
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.amqp.core.*
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory
import org.springframework.amqp.rabbit.core.RabbitAdmin
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.*
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.util.UUID

class OccurrenceNotificationBrokerIntegrationTest {
    private class Broker : GenericContainer<Broker>(DockerImageName.parse("rabbitmq:3.13-alpine"))

    @Test fun `unroutable publication remains recoverable and confirmed duplicates retain task identity`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            Broker().withExposedPorts(5672).withEnv("RABBITMQ_DEFAULT_USER", "test-user")
                .withEnv("RABBITMQ_DEFAULT_PASS", "test-password")
                .waitingFor(Wait.forLogMessage(".*Server startup complete.*\\n", 1)).use { broker ->
                    pg.start(); broker.start()
                    val data = DriverManagerDataSource(pg.jdbcUrl, pg.username, pg.password)
                    Flyway.configure().dataSource(data).load().migrate()
                    val jdbc = JdbcTemplate(data)
                    val tx = TransactionTemplate(DataSourceTransactionManager(data))
                    val mapper = ObjectMapper()
                    val definition = jdbc.queryForObject("INSERT INTO process_definition(process_id,version,definition_json) VALUES ('notification',1,'<xml/>') RETURNING id", Long::class.java)!!
                    val process = jdbc.queryForObject("INSERT INTO process_instance(process_definition_id,status,current_nodes,node_history,execution_model_version) VALUES (?,'ACTIVE','[]'::jsonb,'[]'::jsonb,2) RETURNING id", Long::class.java, definition)!!
                    val tokens = tx.execute { ExecutionTokenLedger(jdbc).initialize(process, UUID.randomUUID(), listOf(TokenDestination("human", null), TokenDestination("throw", null))) }!!.tokenIds
                    val token = jdbc.query("SELECT id FROM process_execution_token WHERE process_instance_id=? AND node_id='human'", { rs, _ -> rs.getObject(1, UUID::class.java) }, process).single()
                    val throwToken = tokens.single { it != token }
                    val operation = UUID.randomUUID()
                    val throwOperation = UUID.randomUUID()
                    val notifications = OccurrenceNotifications(jdbc, mapper)
                    val payload = mapOf("taskId" to 101L, "processInstanceId" to process, "nodeId" to "human", "title" to "Review", "formDbId" to null, "formId" to null)
                    tx.execute { OccurrenceWorkStore(jdbc).schedule(process, token, operation, "EXECUTE"); notifications.enqueue(process, token, operation, "TASK_CREATED", payload) }
                    tx.execute { notifications.enqueue(process, token, operation, "TASK_CREATED", payload) }
                    val thrown = mapOf("messageName" to "invoice-ready", "correlationKey" to "invoice-42", "variables" to mapOf("count" to 7, "approved" to true))
                    tx.execute { OccurrenceWorkStore(jdbc).schedule(process, throwToken, throwOperation, "EXECUTE"); notifications.enqueue(process, throwToken, throwOperation, "MESSAGE_THROWN", thrown) }
                    val connection = CachingConnectionFactory(broker.host, broker.getMappedPort(5672)).apply {
                        username = "test-user"
                        setPassword("test-password")
                        setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED)
                        setPublisherReturns(true)
                    }
                    try {
                        val admin = RabbitAdmin(connection)
                        val exchange = TopicExchange(AmqpConfig.EXCHANGE)
                        admin.declareExchange(exchange)
                        val publisher = OccurrenceNotificationPublisher(notifications, mapper, connection, jdbc)
                        publisher.publishPending()
                        assertEquals("LEASED", jdbc.queryForObject("SELECT state FROM process_occurrence_notification WHERE kind='TASK_CREATED'", String::class.java))
                        val queue = Queue("test-task-created", false)
                        admin.declareQueue(queue)
                        admin.declareBinding(BindingBuilder.bind(queue).to(exchange).with(AmqpConfig.TASK_CREATED_ROUTING_KEY))
                        jdbc.update("UPDATE process_occurrence_notification SET lease_until=clock_timestamp()-INTERVAL '1 second'")
                        publisher.publishPending()
                        assertEquals("SENT", jdbc.queryForObject("SELECT state FROM process_occurrence_notification WHERE kind='TASK_CREATED'", String::class.java))
                        val rabbit = RabbitTemplate(connection).apply { messageConverter = Jackson2JsonMessageConverter(mapper) }
                        val delivered = rabbit.receiveAndConvert(queue.name, 2000) as Map<*, *>
                        assertEquals("101", delivered["taskId"].toString())
                        assertEquals("LEASED", jdbc.query("SELECT state FROM process_occurrence_notification WHERE kind='MESSAGE_THROWN'", { rs, _ -> rs.getString(1) }).single())
                        val messageQueue = Queue("test-message-thrown", false)
                        admin.declareQueue(messageQueue)
                        admin.declareBinding(BindingBuilder.bind(messageQueue).to(exchange).with(AmqpConfig.MESSAGE_EVENTS_ROUTING_KEY))
                        jdbc.update("UPDATE process_occurrence_notification SET lease_until=clock_timestamp()-INTERVAL '1 second' WHERE kind='MESSAGE_THROWN'")
                        publisher.publishPending()
                        val emitted = rabbit.receiveAndConvert(messageQueue.name, 2000) as Map<*, *>
                        assertEquals("invoice-ready", emitted["messageName"])
                        assertEquals("invoice-42", emitted["correlationKey"])
                        val emittedVariables = emitted["variables"] as Map<*, *>
                        assertEquals(7, (emittedVariables["count"] as Number).toInt())
                        assertEquals(true, emittedVariables["approved"])
                        publisher.publishPending()
                        assertNull(rabbit.receiveAndConvert(messageQueue.name, 100))
                        // Simulate publication followed by a crash before durable acknowledgement.
                        jdbc.update("UPDATE process_occurrence_notification SET state='LEASED',lease_id=?,lease_until=clock_timestamp()-INTERVAL '1 second' WHERE kind='MESSAGE_THROWN'", UUID.randomUUID())
                        publisher.publishPending()
                        val duplicate = rabbit.receiveAndConvert(messageQueue.name, 2000) as Map<*, *>
                        assertEquals(emitted, duplicate)
                        assertEquals(2L, jdbc.queryForObject("SELECT count(*) FROM process_occurrence_notification", Long::class.java))
                    } finally { connection.destroy() }
                }
        }
    }
}
