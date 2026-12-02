package com.easy.bpm.integration

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.DriverManager
import java.util.UUID

class ExtensionRuntimeMigrationIntegrationTest {
    @Test fun `V49 upgrades populated V48 with entry uniqueness and cascading cleanup`() {
        PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine")).use { pg ->
            pg.start()
            Flyway.configure().dataSource(pg.jdbcUrl, pg.username, pg.password).target("48").load().migrate()
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
                db.createStatement().use {
                    it.execute("INSERT INTO process_definition(id,process_id,process_name,version,definition_json) VALUES(9001,'existing','Existing',1,'<xml/>')")
                    it.execute("INSERT INTO process_instance(id,process_definition_id,status,created_at,updated_at) VALUES(9001,9001,'ACTIVE',now(),now())")
                }
            }
            assertEquals(1, Flyway.configure().dataSource(pg.jdbcUrl, pg.username, pg.password).target("49").load().migrate().migrationsExecuted)
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { db ->
                val id = UUID.randomUUID()
                fun insert(value: UUID) {
                    db.prepareStatement("INSERT INTO extension_invocation(id,process_instance_id,node_id,extension_id,extension_version,action_id,fingerprint,snapshot,attempt,state) VALUES(?,9001,'action','org.example.customer','1.0.0','transform','fingerprint','{}',1,'PENDING')").use { it.setObject(1,value); it.executeUpdate() }
                }
                insert(id)
                assertThrows(java.sql.SQLException::class.java) { insert(UUID.randomUUID()) }
                db.createStatement().use { sql ->
                    sql.execute("INSERT INTO extension_invocation_attempt(invocation_id,attempt,state) VALUES('$id',1,'PENDING')")
                    sql.execute("INSERT INTO extension_definition_binding(process_definition_id,node_id,descriptor,fingerprint) VALUES(9001,'action','{}','fingerprint')")
                    sql.executeQuery("SELECT status FROM process_instance WHERE id=9001").use { it.next(); assertEquals("ACTIVE", it.getString(1)) }
                    sql.execute("DELETE FROM process_instance WHERE id=9001")
                    for (table in listOf("extension_invocation", "extension_invocation_attempt")) sql.executeQuery("SELECT count(*) FROM $table").use { it.next(); assertEquals(0, it.getInt(1)) }
                    sql.execute("DELETE FROM process_definition WHERE id=9001")
                    sql.executeQuery("SELECT count(*) FROM extension_definition_binding").use { it.next(); assertEquals(0, it.getInt(1)) }
                }
            }
        }
    }
}
