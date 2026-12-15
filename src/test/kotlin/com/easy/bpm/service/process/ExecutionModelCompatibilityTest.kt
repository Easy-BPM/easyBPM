package com.easy.bpm.service.process

import com.easy.bpm.enum.ProcessStatus
import com.easy.bpm.model.process.ProcessDefinition
import com.easy.bpm.model.process.ProcessInstance
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ExecutionModelCompatibilityTest {
    @Test fun `ordinary construction stays legacy and internal version never enters API JSON`() {
        val definition = ProcessDefinition(key="compatibility", definitionJson="<xml/>")
        val legacy = ProcessInstance(processDefinition=definition, status=ProcessStatus.ACTIVE)
        assertEquals(1, legacy.executionModelVersion)
        assertEquals("1", ProcessInstance::class.java.getDeclaredField("executionModelVersion").getAnnotation(org.hibernate.annotations.ColumnDefault::class.java).value)
        val mapper = ObjectMapper().findAndRegisterModules()
        for (instance in listOf(legacy, legacy.copy(executionModelVersion=2))) {
            assertFalse(mapper.valueToTree<JsonNode>(instance).has("executionModelVersion"))
        }
    }
}
