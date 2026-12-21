package com.airepo.agent

import com.airepo.domain.CustomCriterion
import kotlin.test.Test
import kotlin.test.assertEquals

class AgentResultParserExtendedTest {

    private val parser = AgentResultParser()

    @Test
    fun `parseSelectedFiles извлекает пути из JSON с files, paths и обычного массива`() {
        assertEquals(
            listOf("src/Main.kt", "README.md"),
            parser.parseSelectedFiles("""```json
{"files":["./src\\Main.kt","/README.md","src/Main.kt"]}
```"""),
        )
        assertEquals(
            listOf("build.gradle.kts"),
            parser.parseSelectedFiles("""{"paths":["build.gradle.kts"]}"""),
        )
        assertEquals(
            listOf("a.kt", "b.kt"),
            parser.parseSelectedFiles("""["a.kt","b.kt"]"""),
        )
    }

    @Test
    fun `parseSelectedFiles поддерживает текстовый маркированный список как fallback`() {
        val raw = """
            1. `src/App.kt`
            - ./docs/guide.md
            * "/test/AppTest.kt",
        """.trimIndent()

        assertEquals(
            listOf("src/App.kt", "docs/guide.md", "test/AppTest.kt"),
            parser.parseSelectedFiles(raw),
        )
    }

    @Test
    fun `parseDescription использует regex-fallback для обрезанного JSON с экранированием`() {
        val broken = """{"description":"Строка \"один\"\nСтрока два""""
        assertEquals("Строка \"один\"\nСтрока два", parser.parseDescription(broken))
    }

    @Test
    fun `parseBatchDescriptions сопоставляет критерии по имени и индексу`() {
        val criteria = listOf(
            CustomCriterion("Архитектура", "0-10", "слои"),
            CustomCriterion("Логи", "0-5", "уровни"),
        )

        val fromResults = """{"results":[{"name":"архитектура","description":"Ок"},{"name":"unknown","description":"Мало логов"}]}"""
        assertEquals(
            mapOf("Архитектура" to "Ок", "Логи" to "Мало логов"),
            parser.parseBatchDescriptions(fromResults, criteria),
        )

        val fromMap = """{"Архитектура":"Хорошо","Логи":"Отлично"}"""
        assertEquals(
            mapOf("Архитектура" to "Хорошо", "Логи" to "Отлично"),
            parser.parseBatchDescriptions(fromMap, criteria),
        )
    }

    @Test
    fun `parseStrings извлекает списки из обернутых объектов и массивов объектов`() {
        val wrapped = """{"recommendations":["Добавить тесты","Добавить тесты","Обновить README"]}"""
        assertEquals(listOf("Добавить тесты", "Обновить README"), parser.parseStrings(wrapped))

        val objects = """{"todos":[{"task":"Закрыть порт"},{"description":"Спрятать токен"}]}"""
        assertEquals(listOf("Закрыть порт", "Спрятать токен"), parser.parseStrings(objects))
    }
}