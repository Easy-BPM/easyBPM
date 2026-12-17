package com.easy.bpm.service.process

import com.fasterxml.jackson.databind.ObjectMapper
import com.easy.bpm.util.BpmnXmlCodec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class EventBasedGatewayGraphValidatorTest {
    private val mapper = ObjectMapper()

    @Test
    fun `accepts exclusive gateway with distinct message and timer catches`() {
        val definition = mapper.readTree(graph())
        EventBasedGatewayGraphValidator.validate(definition)
    }

    @Test
    fun `rejects conditions and targets that are not supported catch events`() {
        val conditional = mapper.readTree(graph().replace("\"condition\":null", "\"condition\":\"ready\""))
        assertThrows(IllegalArgumentException::class.java) { EventBasedGatewayGraphValidator.validate(conditional) }
        val taskTarget = mapper.readTree(graph().replace("\"TimerEvent\"", "\"UserTask\""))
        assertThrows(IllegalArgumentException::class.java) { EventBasedGatewayGraphValidator.validate(taskTarget) }
    }

    @Test
    fun `requires positive timer duration and preserves native xml gateway mode`() {
        val badTimer = mapper.readTree(graph().replace("\"timeoutSeconds\":30", "\"timeoutSeconds\":0"))
        assertThrows(IllegalArgumentException::class.java) { EventBasedGatewayGraphValidator.validate(badTimer) }
        val parsed = BpmnXmlCodec.xmlToInternalJson("""<bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL"><bpmn:process id="p"><bpmn:eventBasedGateway id="g" eventGatewayType="Exclusive" instantiate="false"/></bpmn:process></bpmn:definitions>""", mapper)
        val gateway = parsed.path("nodes").first()
        assertEquals("Exclusive", gateway.path("eventGatewayType").asText())
        assertEquals(false, gateway.path("instantiate").asBoolean())
    }

    private fun graph() = """{"processId":"race","nodes":[
        {"id":"g","type":"EventBasedGateway","eventGatewayType":"Exclusive","instantiate":false},
        {"id":"m","type":"MessageIntermediateCatchEvent","message":{"name":"invoice","correlationKeys":["invoiceId"]}},
        {"id":"t","type":"TimerEvent","properties":{"timeoutSeconds":30}},
        {"id":"m2","type":"EndEvent"},{"id":"t2","type":"EndEvent"}],
        "flows":[{"id":"in","from":"s","to":"g","condition":null},
        {"id":"fm","from":"g","to":"m","condition":null},{"id":"ft","from":"g","to":"t","condition":null},
        {"id":"nextm","from":"m","to":"m2","condition":null},{"id":"nextt","from":"t","to":"t2","condition":null}]}"""
}
