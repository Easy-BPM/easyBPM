package com.easy.bpm.messaging

import com.easy.bpm.service.process.tokens.OccurrenceNotifications
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.amqp.rabbit.connection.ConnectionFactory
import org.springframework.amqp.rabbit.connection.CorrelationData
import org.springframework.amqp.rabbit.core.RabbitTemplate
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

/** Publication happens outside process transactions. Expired leases recover after crashes. */
@Component
@ConditionalOnBean(ConnectionFactory::class)
class OccurrenceNotificationPublisher(
    private val notifications: OccurrenceNotifications,
    private val mapper: ObjectMapper,
    connectionFactory: ConnectionFactory,
    private val jdbc: JdbcTemplate
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val rabbit = RabbitTemplate(connectionFactory).apply {
        messageConverter = Jackson2JsonMessageConverter(mapper)
        setMandatory(true)
    }

    @Scheduled(fixedDelay = 1000, initialDelayString = "\${easybpm.occurrences.initial-delay-ms:10000}")
    fun publishPending() {
        // Legacy Hibernate-only environments have no model-2 scheduling tables or work.
        if (jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM process_instance WHERE execution_model_version=2)", Boolean::class.java) != true) return
        for ((id, process) in notifications.due(16)) {
            try {
                val notification = notifications.lease(process, id) ?: continue
                val route = when (notification.kind) {
                    "TASK_CREATED" -> AmqpConfig.TASK_CREATED_ROUTING_KEY
                    "TASK_COMPLETED" -> AmqpConfig.TASK_COMPLETED_ROUTING_KEY
                    "MESSAGE_EXPECTED" -> AmqpConfig.MESSAGE_EXPECTED_ROUTING_KEY
                    "MESSAGE_THROWN" -> AmqpConfig.MESSAGE_EVENTS_ROUTING_KEY
                    else -> error("INVALID_NOTIFICATION")
                }
                val correlation = CorrelationData(notification.id.toString())
                val payload = mapper.readValue(notification.payload, Map::class.java)
                rabbit.convertAndSend(AmqpConfig.EXCHANGE, route, payload, correlation)
                val confirm = correlation.future.get(5, TimeUnit.SECONDS)
                if (!confirm.isAck || correlation.returned != null) break
                notifications.acknowledge(notification)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (_: Exception) {
                log.warn("Occurrence notification publication deferred")
                return
            }
        }
    }
}
