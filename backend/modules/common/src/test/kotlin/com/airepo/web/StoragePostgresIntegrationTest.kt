package com.airepo.storage

import com.airepo.domain.CheckStatus
import com.airepo.domain.CustomCriterion
import com.airepo.domain.RepositorySource
import com.airepo.domain.SourceType
import com.airepo.storage.service.ProjectCheckService
import com.airepo.testsupport.AbstractPostgresContainerTest
import org.junit.jupiter.api.Tag
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.domain.EntityScan
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Tag("container")
class StoragePostgresIntegrationTest : AbstractPostgresContainerTest() {

    @SpringBootApplication(scanBasePackages = ["com.airepo.storage"])
    @EntityScan(basePackages = ["com.airepo.storage.entity"])
    @EnableJpaRepositories(basePackages = ["com.airepo.storage.repository"])
    class StorageTestApp

    @Test
    fun `полный цикл ProjectCheckService и JPQL transition работают поверх PostgreSQL`() {
        SpringApplicationBuilder(StorageTestApp::class.java)
            .web(WebApplicationType.NONE)
            .properties(
                "spring.datasource.url=$jdbcUrl",
                "spring.datasource.username=$dbUsername",
                "spring.datasource.password=$dbPassword",
                "spring.datasource.driver-class-name=org.postgresql.Driver",
                "spring.jpa.hibernate.ddl-auto=create-drop",
            )
            .run()
            .use { ctx ->
                val service = ctx.getBean(ProjectCheckService::class.java)
                val custom = listOf(CustomCriterion("Тесты", "0-10", "Проверить покрытие"))

                val check = service.create(
                    source = RepositorySource(SourceType.ARCHIVE, "repo.zip"),
                    archive = byteArrayOf(1, 2, 3),
                    customCriteria = custom,
                )

                assertTrue(service.start(check.id))
                assertFalse(service.start(check.id))

                service.finish(check.id, """{"checkId":${check.id}}""")

                val done = service.findById(check.id)
                assertNotNull(done)
                assertEquals(CheckStatus.DONE, done.status)
                assertNull(done.archive)
                assertEquals("""{"checkId":${check.id}}""", done.reportJson)
                assertEquals(custom, service.findCustomCriteria(check.id))
                assertEquals(1, service.findByStatus(CheckStatus.DONE).size)
            }
    }
}