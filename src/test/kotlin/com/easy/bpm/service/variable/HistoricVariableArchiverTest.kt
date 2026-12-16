package com.easy.bpm.service.variable

import com.easy.bpm.model.process.ProcessDefinition
import com.easy.bpm.model.process.ProcessInstance
import com.easy.bpm.model.task.Task
import com.easy.bpm.model.variable.HistoricTaskVariable
import com.easy.bpm.model.variable.TaskVariable
import com.easy.bpm.repository.variable.HistoricTaskVariableRepository
import com.easy.bpm.repository.variable.TaskVariableRepository
import com.fasterxml.jackson.databind.ObjectMapper
import com.easy.bpm.enum.ProcessStatus
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.persistence.EntityManager
import org.springframework.jdbc.core.JdbcTemplate

class HistoricVariableArchiverTest : FunSpec() {
    init {
        val taskVariableRepository = mockk<TaskVariableRepository>()
        val historicTaskVariableRepository = mockk<HistoricTaskVariableRepository>()
        val jdbc = mockk<JdbcTemplate>(relaxed = true)
        val entityManager = mockk<EntityManager>(relaxed = true)
        val archiver = HistoricVariableArchiver(
            taskVariableRepository,
            historicTaskVariableRepository,
            jdbc,
            entityManager
        )
        val objectMapper = ObjectMapper()

        test("should archive process variables before deleting process runtime rows") {
            every { jdbc.queryForObject(any<String>(), Long::class.java, 100L) } returns 1L

            val counts = archiver.archiveProcessInstanceVariables(100)

            counts.processVariables shouldBe 1
            counts.taskVariables shouldBe 0
            verify { jdbc.update(match<String> { it.contains("INSERT INTO historic_process_variable") && it.contains("SELECT id,process_instance_id,name,value FROM process_variable") }, 100L) }
            verify { jdbc.update("DELETE FROM process_variable WHERE process_instance_id=?", 100L) }
            verify { entityManager.flush() }
        }

        test("should archive a completed task and remove only that task runtime variables") {
            val definition = ProcessDefinition(id = 1, key = "approval", definitionJson = "{}")
            val instance = ProcessInstance(id = 100, processDefinition = definition, status = ProcessStatus.ACTIVE)
            val task = Task(id = 200, processInstanceId = instance.id, nodeId = "review")
            val taskVariable = TaskVariable(
                id = 33,
                taskId = task.id,
                processInstanceId = task.processInstanceId,
                name = "decision",
                value = objectMapper.valueToTree("approve")
            )

            every { taskVariableRepository.findByTaskId(task.id) } returns listOf(taskVariable)
            every { historicTaskVariableRepository.saveAll(any<Iterable<HistoricTaskVariable>>()) } answers {
                firstArg<Iterable<HistoricTaskVariable>>().toList()
            }
            every { taskVariableRepository.deleteByTaskId(task.id) } returns 1

            val archived = archiver.archiveTaskVariables(task)

            archived shouldBe 1
            verify {
                historicTaskVariableRepository.saveAll(match<Iterable<HistoricTaskVariable>> {
                    val archivedTaskVariable = it.single()
                    archivedTaskVariable.id == 33L &&
                        archivedTaskVariable.taskId == 200L &&
                        archivedTaskVariable.processInstanceId == 100L
                })
                taskVariableRepository.deleteByTaskId(task.id)
            }
        }

        test("replaces same-name history and purges internal counters without parsing JSON values") {
            every { jdbc.queryForObject(any<String>(), Long::class.java, 900L) } returns 2L
            archiver.archiveProcessInstanceVariables(900)
            verify { jdbc.update(match<String> { it.contains("DELETE FROM historic_process_variable") && it.contains("__pg_.+_arrivals") }, 900L) }
            verify { jdbc.update(match<String> { it.contains("INSERT INTO historic_process_variable") && it.contains("name !~") }, 900L) }
            verify { jdbc.update("DELETE FROM process_variable WHERE process_instance_id=?", 900L) }
        }
    }
}
