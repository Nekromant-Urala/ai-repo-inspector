package com.airepo.analyzer.security

import com.airepo.analyzer.AnalysisContext
import com.airepo.domain.CriterionResult
import com.airepo.domain.RepositorySource
import com.airepo.domain.Severity
import com.airepo.domain.SourceType
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SecurityAnalyzerTest {

    private val analyzer = SecurityAnalyzer()

    private fun analyze(root: Path): CriterionResult =
        analyzer.analyze(
            AnalysisContext(
                rootDir = root,
                source = RepositorySource(SourceType.GIT_URL, "https://github.com/test/repo"),
            ),
        )

    private fun withProject(files: Map<String, String>, block: (Path) -> Unit) {
        val dir = Files.createTempDirectory("security-analyzer-test-")
        try {
            files.forEach { (path, content) ->
                val file = dir.resolve(path)
                Files.createDirectories(file.parent)
                Files.writeString(file, content)
            }
            block(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // ---------- 0. Контракт ----------

    @Test
    fun `criterionId и criterionName соответствуют контракту`() {
        withProject(emptyMap()) { dir ->
            val result = analyze(dir)
            assertEquals("security", result.criterionId)
            assertEquals("Безопасность", result.criterionName)
        }
    }

    // ---------- 1. Чистый проект ----------

    @Test
    fun `проект без секретов получает score 100 и не содержит findings`() {
        withProject(
            mapOf(
                "src/Main.kt" to "fun main() { println(\"hello\") }\n",
                "README.md" to "# Project\n\nNo secrets here.\n",
            ),
        ) { dir ->
            val result = analyze(dir)
            assertEquals(100.0, result.score)
            assertTrue(result.findings.isEmpty())
            assertContains(result.summary, "не обнаружены")
        }
    }

    @Test
    fun `пустой проект получает score 100`() {
        withProject(emptyMap()) { dir ->
            val result = analyze(dir)
            assertEquals(100.0, result.score)
            assertTrue(result.findings.isEmpty())
        }
    }

    // ---------- 2. Паттерны ----------

    @Test
    fun `api key в двойных кавычках обнаруживается`() {
        withProject(mapOf("config.yml" to "api_key: 'abcdefgh12345678'\n")) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertEquals(Severity.ERROR, result.findings[0].severity)
            assertContains(result.findings[0].message, "секрет")
        }
    }

    @Test
    fun `password в одинарных кавычках обнаруживается`() {
        withProject(mapOf("application.yml" to "password: 'supersecret123'\n")) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertEquals(Severity.ERROR, result.findings[0].severity)
        }
    }

    @Test
    fun `token с двоеточием обнаруживается`() {
        withProject(mapOf("settings.properties" to "token: \"AbCdEfGh12345678\"\n")) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertEquals(Severity.ERROR, result.findings[0].severity)
        }
    }

    @Test
    fun `secret без кавычек не обнаруживается`() {
        withProject(mapOf("config.kt" to "val secret = abcdefgh12345678\n")) { dir ->
            val result = analyze(dir)
            assertTrue(result.findings.isEmpty())
            assertEquals(100.0, result.score)
        }
    }

    @Test
    fun `aws_access_key_id обнаруживается`() {
        withProject(mapOf("aws.conf" to "aws_access_key_id = AKIAIOSFODNN7EXAMPLE\n")) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertEquals(Severity.ERROR, result.findings[0].severity)
        }
    }

    @Test
    fun `RSA private key обнаруживается`() {
        withProject(
            mapOf(
                "id_rsa" to """
                    -----BEGIN RSA PRIVATE KEY-----
                    MIIEowIBAAKCAQEAfakefakefake
                    -----END RSA PRIVATE KEY-----
                """.trimIndent(),
            ),
        ) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertEquals(Severity.ERROR, result.findings[0].severity)
            assertContains(result.findings[0].message, "BE***EY")
        }
    }

    @Test
    fun `OPENSSH private key обнаруживается`() {
        withProject(
            mapOf("id_ed25519" to "-----BEGIN OPENSSH PRIVATE KEY-----\nfake\n-----END OPENSSH PRIVATE KEY-----\n"),
        ) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertEquals(Severity.ERROR, result.findings[0].severity)
        }
    }

    @Test
    fun `EC private key обнаруживается`() {
        withProject(
            mapOf("key.pem" to "-----BEGIN EC PRIVATE KEY-----\nfake\n-----END EC PRIVATE KEY-----\n"),
        ) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertEquals(Severity.ERROR, result.findings[0].severity)
        }
    }

    @Test
    fun `openai-style ключ sk- обнаруживается`() {
        withProject(mapOf("app.kt" to """val key = "sk-abcdefghijklmnopqrstuvwxyz1234"""")) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertEquals(Severity.ERROR, result.findings[0].severity)
        }
    }

    @Test
    fun `github PAT ghp_ обнаруживается`() {
        withProject(mapOf("deploy.sh" to "GH_TOKEN=ghp_1234567890abcdefghijklmnopqrstuvwxyz\n")) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertEquals(Severity.ERROR, result.findings[0].severity)
        }
    }

    // ---------- 3. Один файл — один finding ----------

    @Test
    fun `несколько секретов в одном файле дают один finding`() {
        withProject(
            mapOf(
                "config.yml" to """
                    api_key: 'abcdefgh12345678'
                    token: 'zyxwvuts87654321'
                """.trimIndent(),
            ),
        ) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
        }
    }

    // ---------- 4. Маскировка и строка ----------

    @Test
    fun `секрет маскируется в сообщении`() {
        withProject(mapOf("config.yml" to "api_key: 'abcdefgh12345678'\n")) { dir ->
            val result = analyze(dir)
            val message = result.findings[0].message
            assertFalse(message.contains("abcdefgh12345678"), "Секрет не должен светиться целиком: $message")
            assertContains(message, "***")
        }
    }

    @Test
    fun `номер строки указывает на строку с секретом`() {
        withProject(
            mapOf(
                "config.yml" to """
                    line1
                    line2
                    api_key: 'abcdefgh12345678'
                    line4
                """.trimIndent(),
            ),
        ) { dir ->
            val result = analyze(dir)
            assertEquals(3, result.findings[0].line)
        }
    }

    @Test
    fun `file в finding — относительный путь от корня`() {
        withProject(mapOf("src/main/config.yml" to "api_key: 'abcdefgh12345678'\n")) { dir ->
            val result = analyze(dir)
            val file = result.findings[0].file
            assertTrue(file != null)
            assertTrue(file!!.endsWith("config.yml"), "file=$file")
            assertFalse(file.startsWith("/"), "Ожидался относительный путь: $file")
        }
    }

    // ---------- 5. Исключения ----------

    @Test
    fun `бинарные расширения не сканируются`() {
        withProject(
            mapOf(
                "logo.png" to "api_key: 'abcdefgh12345678'",
                "app.jar" to "token: 'zyxwvuts87654321'",
            ),
        ) { dir ->
            val result = analyze(dir)
            assertTrue(result.findings.isEmpty())
        }
    }

    @Test
    fun `gitignore не сканируется`() {
        withProject(mapOf(".gitignore" to "api_key: 'abcdefgh12345678'\n")) { dir ->
            val result = analyze(dir)
            assertTrue(result.findings.isEmpty())
        }
    }

    @Test
    fun `env example не сканируется`() {
        withProject(mapOf(".env.example" to "api_key: 'abcdefgh12345678'\n")) { dir ->
            val result = analyze(dir)
            assertTrue(result.findings.isEmpty())
        }
    }

    // ---------- 6. Вложенные файлы ----------

    @Test
    fun `секрет во вложенном файле обнаруживается`() {
        withProject(mapOf("a/b/c/config.yml" to "password: 'supersecret123'\n")) { dir ->
            val result = analyze(dir)
            assertEquals(1, result.findings.size)
            assertContains(result.findings[0].file!!, "config.yml")
        }
    }

    // ---------- 7. Score ----------

    @Test
    fun `каждый секрет снижает score на 15 баллов`() {
        withProject(
            mapOf(
                "a.yml" to "api_key: 'abcdefgh12345678'\n",
                "b.yml" to "password: 'supersecret123'\n",
            ),
        ) { dir ->
            val result = analyze(dir)
            assertEquals(2, result.findings.size)
            assertEquals(70.0, result.score)
        }
    }

    @Test
    fun `score не уходит ниже нуля`() {
        val files = (1..10).associate { i ->
            "file$i.yml" to "api_key: 'abcdefgh1234$i'\n"
        }
        withProject(files) { dir ->
            val result = analyze(dir)
            assertEquals(10, result.findings.size)
            assertEquals(0.0, result.score)
        }
    }

    @Test
    fun `score всегда в диапазоне 0 до 100`() {
        val files = (1..5).associate { i ->
            "file$i.yml" to "api_key: 'abcdefgh1234$i'\n"
        }
        withProject(files) { dir ->
            val result = analyze(dir)
            assertTrue(result.score in 0.0..100.0)
        }
    }

    // ---------- 8. Summary ----------

    @Test
    fun `summary без секретов сообщает об отсутствии`() {
        withProject(mapOf("Main.kt" to "fun main() {}\n")) { dir ->
            val result = analyze(dir)
            assertContains(result.summary, "не обнаружены")
        }
    }

    @Test
    fun `summary с секретами сообщает количество`() {
        withProject(
            mapOf(
                "a.yml" to "api_key: 'abcdefgh12345678'\n",
                "b.yml" to "password: 'supersecret123'\n",
            ),
        ) { dir ->
            val result = analyze(dir)
            assertContains(result.summary, "2")
        }
    }
}