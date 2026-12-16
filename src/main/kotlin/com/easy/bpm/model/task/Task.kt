package com.easy.bpm.model.task

import com.easy.bpm.enum.TaskStatus
import jakarta.persistence.*
import java.time.LocalDateTime

@Entity
data class Task(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @Column(name = "process_instance_id", nullable = false)
    val processInstanceId: Long,

    val title: String? = null,

    val nodeId: String,
    var assignee: String? = null,

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "task_candidate_user", joinColumns = [JoinColumn(name = "task_id")])
    @Column(name = "username", nullable = false)
    var candidateUsers: MutableSet<String> = mutableSetOf(),

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "task_candidate_group", joinColumns = [JoinColumn(name = "task_id")])
    @Column(name = "group_code", nullable = false)
    var candidateGroups: MutableSet<String> = mutableSetOf(),

    @Enumerated(EnumType.STRING)
    var status: TaskStatus = TaskStatus.PENDING,

    val createdAt: LocalDateTime = LocalDateTime.now(),
    var completedAt: LocalDateTime? = null,

    val formId: Long? = null,
    var dueDate: java.time.Instant? = null,
    var slaRiskAt: java.time.Instant? = null,
    var slaTimeZone: String? = null,
    @Column(columnDefinition = "TEXT")
    var slaPolicy: String? = null,
    var slaCompletedAt: java.time.Instant? = null,
    var completedWithinSla: Boolean? = null,
    @Column(nullable = false)
    var assignmentVersion: Long = 0,
    @org.hibernate.annotations.Formula("case when due_date is null then 1 else 0 end")
    val dueDateMissing: Int = 0,
    @get:com.fasterxml.jackson.annotation.JsonIgnore
    @Column(name = "execution_token_id")
    val executionTokenId: java.util.UUID? = null
)

