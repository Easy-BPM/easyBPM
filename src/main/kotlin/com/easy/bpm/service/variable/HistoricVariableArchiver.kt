package com.easy.bpm.service.variable

import com.easy.bpm.model.task.Task
import com.easy.bpm.model.variable.HistoricTaskVariable
import com.easy.bpm.repository.variable.HistoricTaskVariableRepository
import com.easy.bpm.repository.variable.TaskVariableRepository
import jakarta.persistence.EntityManager
import org.springframework.jdbc.core.JdbcTemplate
import jakarta.transaction.Transactional
import org.springframework.stereotype.Service

@Service
class HistoricVariableArchiver(
    private val taskVariableRepository: TaskVariableRepository,
    private val historicTaskVariableRepository: HistoricTaskVariableRepository,
    private val jdbc: JdbcTemplate,
    private val entityManager: EntityManager
) {
    private val parallelCounterPattern = Regex("^__pg_.+_arrivals$")
    private fun isParallelCounter(name: String) = parallelCounterPattern.matches(name)

    @Transactional
    fun archiveTaskVariables(task: Task): Int {
        val variables = taskVariableRepository.findByTaskId(task.id)
        if (variables.isEmpty()) return 0

        historicTaskVariableRepository.saveAll(
            variables.map { variable ->
                HistoricTaskVariable(
                    id = variable.id,
                    taskId = variable.taskId,
                    processInstanceId = variable.processInstanceId,
                    name = variable.name,
                    value = variable.value
                )
            }
        )

        taskVariableRepository.deleteByTaskId(task.id)
        return variables.size
    }

    @Transactional
    fun archiveProcessInstanceVariables(processInstanceId: Long): ArchivedVariableCounts {
        // Copy jsonb directly in PostgreSQL. Hydrating JSONB as JsonNode first can turn a
        // high-precision decimal into a DoubleNode before it reaches the historic table.
        entityManager.flush()
        val processVariables = jdbc.queryForObject("SELECT count(*) FROM process_variable WHERE process_instance_id=?", Long::class.java, processInstanceId) ?: 0L
        jdbc.update("""DELETE FROM historic_process_variable h
            WHERE h.process_instance_id=? AND (h.name ~ '^__pg_.+_arrivals$' OR EXISTS (
                SELECT 1 FROM process_variable p WHERE p.process_instance_id=h.process_instance_id AND p.name=h.name))""", processInstanceId)
        jdbc.update("""INSERT INTO historic_process_variable(id,process_instance_id,name,value)
            SELECT id,process_instance_id,name,value FROM process_variable
            WHERE process_instance_id=? AND name !~ '^__pg_.+_arrivals$'""", processInstanceId)
        jdbc.update("DELETE FROM process_variable WHERE process_instance_id=?", processInstanceId)

        return ArchivedVariableCounts(
            processVariables = processVariables.toInt(),
            taskVariables = 0
        )
    }
}

data class ArchivedVariableCounts(
    val processVariables: Int,
    val taskVariables: Int
)
