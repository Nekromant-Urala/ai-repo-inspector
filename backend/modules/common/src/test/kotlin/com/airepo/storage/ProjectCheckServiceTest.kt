package com.airepo.storage

import com.airepo.domain.CheckStatus
import com.airepo.domain.CustomCriterion
import com.airepo.domain.RepositorySource
import com.airepo.domain.SourceType
import com.airepo.storage.entity.CustomCriterionEntity
import com.airepo.storage.entity.ProjectCheckEntity
import com.airepo.storage.repository.CustomCriterionRepository
import com.airepo.storage.repository.ProjectCheckRepository
import com.airepo.storage.service.ProjectCheckService
import java.lang.reflect.Proxy
import java.util.Optional
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectCheckServiceTest {

    private fun createService(): ProjectCheckService {
        val checkSeq = AtomicLong(1L)
        val checks = linkedMapOf<Long, ProjectCheckEntity>()
        val criterionSeq = AtomicLong(1L)
        val criteria = mutableListOf<CustomCriterionEntity>()

        fun assignId(target: Any, idValue: Long) {
            val field = target::class.java.getDeclaredField("id")
            field.isAccessible = true
            if (field.getLong(target) == 0L) {
                field.setLong(target, idValue)
            }
        }

        val checkRepo = Proxy.newProxyInstance(
            ProjectCheckRepository::class.java.classLoader,
            arrayOf(ProjectCheckRepository::class.java),
        ) { _, method, args ->
            when (method.name) {
                "save" -> {
                    val entity = args[0] as ProjectCheckEntity
                    if (entity.id == 0L) assignId(entity, checkSeq.getAndIncrement())
                    checks[entity.id] = entity
                    entity
                }
                "findById" -> Optional.ofNullable(checks[args[0] as Long])
                "findAll" -> checks.values.toList()
                "transition" -> {
                    val id = args[0] as Long
                    val expected = args[1] as CheckStatus
                    val next = args[2] as CheckStatus
                    val entity = checks[id]
                    if (entity != null && entity.status == expected) {
                        entity.status = next
                        1
                    } else {
                        0
                    }
                }
                "toString" -> "InMemoryProjectCheckRepository"
                else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
            }
        } as ProjectCheckRepository

        val criterionRepo = Proxy.newProxyInstance(
            CustomCriterionRepository::class.java.classLoader,
            arrayOf(CustomCriterionRepository::class.java),
        ) { _, method, args ->
            when (method.name) {
                "save" -> {
                    val entity = args[0] as CustomCriterionEntity
                    if (entity.id == 0L) assignId(entity, criterionSeq.getAndIncrement())
                    criteria += entity
                    entity
                }
                "findByProjectCheckId" -> {
                    val checkId = args[0] as Long
                    criteria.filter { it.projectCheck.id == checkId }
                }
                "toString" -> "InMemoryCustomCriterionRepository"
                else -> throw UnsupportedOperationException("Unexpected call: ${method.name}")
            }
        } as CustomCriterionRepository

        return ProjectCheckService(checkRepo, criterionRepo)
    }

    @Test
    fun `create сохраняет задачу в статусе PENDING и связанные кастомные критерии`() {
        val service = createService()
        val archiveBytes = byteArrayOf(80, 75, 3, 4)
        val custom = listOf(
            CustomCriterion("Архитектура", "0-10", "Проверить слои"),
            CustomCriterion("Логи", "0-5", "Проверить формат логов"),
        )

        val created = service.create(
            source = RepositorySource(SourceType.GIT_URL, "https://github.com/owner/repo"),
            criteriaJson = "[]",
            archive = archiveBytes,
            customCriteria = custom,
        )

        assertTrue(created.id > 0)
        assertEquals(CheckStatus.PENDING, created.status)
        assertEquals(SourceType.GIT_URL, created.sourceType)
        assertEquals("https://github.com/owner/repo", created.sourceValue)
        assertEquals("[]", created.criteriaJson)
        assertContentEquals(archiveBytes, created.archive)
        assertEquals(custom, service.findCustomCriteria(created.id))
    }

    @Test
    fun `start переводит задачу из PENDING в RUNNING только один раз`() {
        val service = createService()
        val created = service.create(RepositorySource(SourceType.GIT_URL, "https://github.com/owner/repo"))

        assertTrue(service.start(created.id))
        assertEquals(CheckStatus.RUNNING, service.findById(created.id)?.status)
        assertFalse(service.start(created.id))
        assertFalse(service.start(999L))
    }

    @Test
    fun `finish сохраняет отчёт, переводит в DONE и очищает archive`() {
        val service = createService()
        val created = service.create(
            source = RepositorySource(SourceType.ARCHIVE, "demo.zip"),
            archive = byteArrayOf(1, 2, 3),
        )
        service.start(created.id)

        service.finish(created.id, """{"overallScore":90}""")

        val saved = service.findById(created.id)
        assertNotNull(saved)
        assertEquals(CheckStatus.DONE, saved.status)
        assertEquals("""{"overallScore":90}""", saved.reportJson)
        assertNull(saved.archive)

        assertFailsWith<NoSuchElementException> {
            service.finish(999L, "{}")
        }
    }

    @Test
    fun `updateStatus очищает archive при FAILED и бросает исключение при неизвестном id`() {
        val service = createService()
        val created = service.create(
            source = RepositorySource(SourceType.ARCHIVE, "demo.zip"),
            archive = byteArrayOf(9, 8, 7),
        )

        service.updateStatus(created.id, CheckStatus.RUNNING)
        assertNotNull(service.findById(created.id)?.archive)

        service.updateStatus(created.id, CheckStatus.FAILED)
        val failed = service.findById(created.id)
        assertEquals(CheckStatus.FAILED, failed?.status)
        assertNull(failed?.archive)

        assertFailsWith<IllegalArgumentException> {
            service.updateStatus(404L, CheckStatus.FAILED)
        }
    }

    @Test
    fun `findById и findByStatus корректно фильтруют задачи`() {
        val service = createService()
        val c1 = service.create(RepositorySource(SourceType.GIT_URL, "https://github.com/a/1"))
        val c2 = service.create(RepositorySource(SourceType.GIT_URL, "https://github.com/a/2"))
        service.start(c2.id)

        assertNull(service.findById(777L))
        assertEquals(listOf(c1.id), service.findByStatus(CheckStatus.PENDING).map { it.id })
        assertEquals(listOf(c2.id), service.findByStatus(CheckStatus.RUNNING).map { it.id })
        assertTrue(service.findByStatus(CheckStatus.DONE).isEmpty())
    }
}