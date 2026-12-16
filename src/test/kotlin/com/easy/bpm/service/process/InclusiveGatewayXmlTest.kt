package com.easy.bpm.service.process

import com.fasterxml.jackson.databind.ObjectMapper
import com.easy.bpm.util.BpmnXmlCodec
import com.easy.bpm.util.ParseXMLToJsonFormat
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class InclusiveGatewayXmlTest {
    private val mapper = ObjectMapper()

    @Test
    fun `native default reference and conditional flows are preserved in internal definition`() {
        val definition = BpmnXmlCodec.xmlToInternalJson(xml(default = "flow_fallback"), mapper)
        val gateway = definition.path("nodes").first { it.path("id").asText() == "route" }
        assertEquals("InclusiveGateway", gateway.path("type").asText())
        assertEquals("flow_fallback", gateway.path("defaultFlowId").asText())
        val conditional = definition.path("flows").first { it.path("id").asText() == "flow_match" }
        assertEquals("route", conditional.path("from").asText())
        assertEquals("matched", conditional.path("to").asText())
        assertEquals("\${approved} == true", conditional.path("condition").asText())
    }

    @Test
    fun `native default must identify exactly one outgoing flow`() {
        assertThrows<IllegalArgumentException> {
            BpmnXmlCodec.xmlToInternalJson(xml(default = "flow_elsewhere"), mapper)
        }
        assertThrows<IllegalArgumentException> {
            BpmnXmlCodec.xmlToInternalJson(xml(default = ""), mapper)
        }
    }

    @Test
    fun `legacy converter preserves default and flow ids and conditions`() {
        val converted = mapper.readTree(ParseXMLToJsonFormat.convertXmlToInternalJson(xml(default = "flow_fallback"), mapper))
            .path("process").path("definitionJson")
        val gateway = converted.path("nodes").first { it.path("id").asText() == "route" }
        assertEquals("flow_fallback", gateway.path("defaultFlowId").asText())
        val flow = converted.path("flows").first { it.path("id").asText() == "flow_match" }
        assertEquals("\${approved} == true", flow.path("condition").asText())
    }

    @Test
    fun `legacy converter rejects a default that is not its outgoing flow`() {
        assertThrows<IllegalArgumentException> {
            ParseXMLToJsonFormat.convertXmlToInternalJson(xml(default = "flow_elsewhere"), mapper)
        }
    }

    private fun xml(default: String) = """
        <?xml version="1.0" encoding="UTF-8"?>
        <bpmn:definitions xmlns:bpmn="http://www.omg.org/spec/BPMN/20100524/MODEL">
          <bpmn:process id="inclusive_process" name="Inclusive process">
            <bpmn:startEvent id="start" />
            <bpmn:inclusiveGateway id="route" default="$default" />
            <bpmn:endEvent id="matched" />
            <bpmn:endEvent id="fallback" />
            <bpmn:sequenceFlow id="flow_start" sourceRef="start" targetRef="route" />
            <bpmn:sequenceFlow id="flow_match" sourceRef="route" targetRef="matched">
              <bpmn:conditionExpression>${'$'}{approved} == true</bpmn:conditionExpression>
            </bpmn:sequenceFlow>
            <bpmn:sequenceFlow id="flow_fallback" sourceRef="route" targetRef="fallback" />
            <bpmn:sequenceFlow id="flow_elsewhere" sourceRef="start" targetRef="fallback" />
          </bpmn:process>
        </bpmn:definitions>
    """.trimIndent()
}
