package com.airepo.analyzer.git

import com.airepo.analyzer.AnalysisContext
import com.airepo.domain.CriterionResult
import com.airepo.domain.RepositorySource
import com.airepo.domain.Severity
import com.airepo.domain.SourceType
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.MergeCommand
import org.eclipse.jgit.lib.PersonIdent
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import java.util.TimeZone
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GitHistoryAnalyzerTest {

    private val analyzer = GitHistoryAnalyzer()

    // ------------------------------------------------------------------ helpers

    private fun analyze(root: Path): CriterionResult =
        analyzer.analyze(
            AnalysisContext(
                rootDir = root,
                source = RepositorySource(
                    type = SourceType.GIT_URL,
                    value = "https://github.com/test/repo",
                ),
            ),
        )

    private class GitTestRepo(val dir: Path) : AutoCloseable {

        private val git: Git = Git.init()
            .setDirectory(dir.toFile())
            .setInitialBranch("main")
            .call()

        private var commitCounter = 0

        fun commit(
            message: String,
            authorName: String = "Alice",
            authorEmail: String = "alice@example.com",
            files: Map<String, String> = mapOf("file$commitCounter.txt" to "content $commitCounter"),
            dayOffset: Int = 0,
        ): GitTestRepo {
            commitCounter++
            files.forEach { (path, content) ->
                val file = dir.resolve(path)
                Files.createDirectories(file.parent)
                Files.writeString(file, content)
            }
            git.add().addFilepattern(".").call()
            // 2023-11-14 22:13:20 UTC + смещение по дням
            val date = Date(1_700_000_000_000L + dayOffset * 86_400_000L)
            val ident = PersonIdent(authorName, authorEmail, date, TimeZone.getTimeZone("UTC"))
            git.commit()
                .setMessage(message)
                .setAuthor(ident)
                .setCommitter(ident)
                .call()
            return this
        }

        fun branch(name: String): GitTestRepo {
            git.branchCreate().setName(name).call()
            return this
        }

        fun checkout(name: String): GitTestRepo {
            git.checkout().setName(name).call()
            return this
        }

        /** Merge с --no-ff, чтобы merge-коммит реально появился. */
        fun mergeNoFf(branchName: String, message: String = "Merge branch '$branchName'"): GitTestRepo {
            git.merge()
                .include(git.repository.resolve("refs/heads/$branchName"))
                .setFastForward(MergeCommand.FastForwardMode.NO_FF)
                .setCommit(true)
                .setMessage(message)
                .call()
            return this
        }

        fun markShallow(): GitTestRepo {
            // Анализатор проверяет только Files.exists(.git/shallow), содержимое не важно.
            Files.writeString(dir.resolve(".git/shallow"), "deadbeef\n")
            return this
        }

        override fun close() {
            git.close()
        }
    }

    private fun withGitRepo(block: (GitTestRepo) -> Unit) {
        val dir = Files.createTempDirectory("git-analyzer-test-")
        try {
            GitTestRepo(dir).use { block(it) }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ tests

    // ---------- 0. Без .git ----------

    @Test
    fun `без git возвращает score 0 и INFO про отсутствие истории`() {
        val dir = Files.createTempDirectory("no-git-")
        try {
            val result = analyze(dir)

            assertEquals("git", result.criterionId)
            assertEquals("История коммитов и вклад участников", result.criterionName)
            assertEquals(0.0, result.score)
            assertContains(result.summary, "без .git")
            assertEquals(1, result.findings.size)
            assertEquals(Severity.INFO, result.findings[0].severity)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // ---------- 1. Пустой репозиторий ----------

    @Test
    fun `пустой репозиторий без коммитов даёт score 0 и INFO`() {
        withGitRepo { repo ->
            val result = analyze(repo.dir)

            assertEquals(0.0, result.score)
            assertContains(result.summary, "нет коммитов")
            assertTrue(result.findings.any { it.message.contains("История Git пуста") })
        }
    }

    // ---------- 2. Shallow clone ----------

    @Test
    fun `shallow clone добавляет WARNING про shallow`() {
        withGitRepo { repo ->
            repo.commit("feat: initial commit with a proper message")
            repo.markShallow()

            val result = analyze(repo.dir)

            assertTrue(
                result.findings.any {
                    it.severity == Severity.WARNING && it.message.contains("shallow")
                },
                "Ожидался WARNING про shallow clone",
            )
        }
    }

    // ---------- 3. Один коммит ----------

    @Test
    fun `единственный коммит даёт WARNING и score 85`() {
        withGitRepo { repo ->
            repo.commit("feat: initial commit with a proper message")

            val result = analyze(repo.dir)

            assertTrue(
                result.findings.any {
                    it.severity == Severity.WARNING && it.message.contains("всего 1 коммит")
                },
                "Ожидался WARNING про единственный коммит",
            )
            // 1 коммит: messageScore=35, conventionScore=15,
            // depthScore=2, branchingScore=5, activityScore=3, balanceScore=25 → 85.0
            assertEquals(85.0, result.score)
        }
    }

    // ---------- 4. Качество сообщений ----------

    @Test
    fun `бессмысленные сообщения штрафуются`() {
        withGitRepo { repo ->
            repo.commit("fix")
            repo.commit("update")
            repo.commit("123")
            repo.commit(".")

            val result = analyze(repo.dir)

            assertTrue(
                result.findings.any { it.message.contains("неинформативных сообщений") },
                "Ожидался WARNING о неинформативных сообщениях",
            )
            assertTrue(result.score < 50.0, "score=${result.score}")
        }
    }

    @Test
    fun `сообщения короче 10 символов считаются плохими`() {
        withGitRepo { repo ->
            repo.commit("abc")
            repo.commit("short")

            val result = analyze(repo.dir)

            assertTrue(result.findings.any { it.message.contains("неинформативных сообщений") })
        }
    }

    @Test
    fun `сообщение из одних цифр считается плохим`() {
        withGitRepo { repo ->
            repo.commit("12345")
            repo.commit("67890")

            val result = analyze(repo.dir)

            assertTrue(result.findings.any { it.message.contains("неинформативных сообщений") })
        }
    }

    // ---------- 5. Conventional Commits ----------

    @Test
    fun `conventional commits не дают INFO про несоответствие`() {
        withGitRepo { repo ->
            repo.commit("feat: add login")
            repo.commit("fix(api): handle null")
            repo.commit("docs(readme): update installation")
            repo.commit("chore!: drop old node version")

            val result = analyze(repo.dir)

            assertFalse(
                result.findings.any { it.message.contains("не соответствуют Conventional Commits") },
                "Не ожидался INFO про Conventional Commits",
            )
        }
    }

    @Test
    fun `не-conventional сообщения дают INFO`() {
        withGitRepo { repo ->
            repo.commit("Add login feature")
            repo.commit("Fixed the bug in API")

            val result = analyze(repo.dir)

            assertTrue(
                result.findings.any { it.message.contains("не соответствуют Conventional Commits") },
                "Ожидался INFO про Conventional Commits",
            )
        }
    }

    // ---------- 6. Вклад участников ----------

    @Test
    fun `боты исключаются из статистики`() {
        withGitRepo { repo ->
            repo.commit("feat: normal work by Alice", authorName = "Alice", authorEmail = "alice@example.com")
            repo.commit(
                "chore: bump deps",
                authorName = "dependabot[bot]",
                authorEmail = "49699333+dependabot[bot]@users.noreply.github.com",
            )
            repo.commit(
                "chore: another bump",
                authorName = "renovate[bot]",
                authorEmail = "renovate@example.com",
            )
            repo.commit("feat: more work by Alice", authorName = "Alice", authorEmail = "alice@example.com")

            val result = analyze(repo.dir)

            val contributorFindings = result.findings.filter { it.message.startsWith("Участник") }
            assertEquals(1, contributorFindings.size, "Ожидался только один участник")
            assertContains(contributorFindings[0].message, "Alice")
            assertFalse(contributorFindings[0].message.contains("dependabot"))
            assertFalse(contributorFindings[0].message.contains("renovate"))
        }
    }

    @Test
    fun `соло-проект даёт INFO про одного участника`() {
        withGitRepo { repo ->
            repo.commit("feat: one", authorName = "Solo", authorEmail = "solo@example.com")
            repo.commit("feat: two", authorName = "Solo", authorEmail = "solo@example.com")
            repo.commit("feat: three", authorName = "Solo", authorEmail = "solo@example.com")

            val result = analyze(repo.dir)

            assertTrue(result.findings.any { it.message.contains("только 1 участник") })
        }
    }

    @Test
    fun `перекос вклада больше 80 процентов даёт WARNING`() {
        withGitRepo { repo ->
            repeat(10) { i ->
                repo.commit(
                    "feat: alice commit $i with a long enough message",
                    authorName = "Alice",
                    authorEmail = "alice@example.com",
                )
            }
            repo.commit(
                "feat: bob commit with a long enough message",
                authorName = "Bob",
                authorEmail = "bob@example.com",
            )

            val result = analyze(repo.dir)

            assertTrue(
                result.findings.any {
                    it.severity == Severity.WARNING && it.message.contains("общего вклада")
                },
                "Ожидался WARNING про перекос вклада",
            )
        }
    }

    @Test
    fun `сбалансированный вклад не даёт WARNING про перекос`() {
        withGitRepo { repo ->
            repeat(5) { i ->
                repo.commit(
                    "feat: alice commit $i with a long enough message",
                    authorName = "Alice",
                    authorEmail = "alice@example.com",
                )
            }
            repeat(5) { i ->
                repo.commit(
                    "feat: bob commit $i with a long enough message",
                    authorName = "Bob",
                    authorEmail = "bob@example.com",
                )
            }

            val result = analyze(repo.dir)

            assertFalse(
                result.findings.any {
                    it.severity == Severity.WARNING && it.message.contains("общего вклада")
                },
                "Не ожидался WARNING про перекос вклада",
            )
        }
    }

    // ---------- 7. Ветки и merge ----------

    @Test
    fun `merge-коммит появляется в summary как merge 1`() {
        withGitRepo { repo ->
            repo.commit("feat: init with a proper message")
            repo.branch("feature")
            repo.checkout("feature")
            repo.commit("feat: feature work with a proper message", files = mapOf("feature.txt" to "feature\n"))
            repo.checkout("main")
            repo.mergeNoFf("feature")

            val result = analyze(repo.dir)

            assertContains(result.summary, "merge: 1")
        }
    }

    @Test
    fun `несколько веток повышают branchCount`() {
        withGitRepo { repo ->
            repo.commit("feat: init with a proper message")
            repo.branch("feature")
            repo.checkout("feature")
            repo.commit("feat: feature work with a proper message", files = mapOf("feature.txt" to "feature\n"))

            val result = analyze(repo.dir)

            assertContains(result.summary, "веток: 2")
        }
    }

    @Test
    fun `одна ветка без merge и 10+ коммитов даёт WARNING`() {
        withGitRepo { repo ->
            repeat(10) { i ->
                repo.commit("feat: commit number $i with a proper message")
            }

            val result = analyze(repo.dir)

            assertTrue(
                result.findings.any {
                    it.severity == Severity.WARNING && it.message.contains("одной ветке")
                },
                "Ожидался WARNING про одну ветку",
            )
        }
    }

    // ---------- 8. Активность по дням ----------

    @Test
    fun `все коммиты в один день дают WARNING при 10+ коммитах`() {
        withGitRepo { repo ->
            repeat(10) { i ->
                repo.commit("feat: commit $i with a proper message", dayOffset = 0)
            }

            val result = analyze(repo.dir)

            assertTrue(
                result.findings.any {
                    it.severity == Severity.WARNING && it.message.contains("в один день")
                },
                "Ожидался WARNING про один день",
            )
        }
    }

    @Test
    fun `коммиты в разные дни не дают WARNING про один день`() {
        withGitRepo { repo ->
            repeat(10) { i ->
                repo.commit("feat: commit $i with a proper message", dayOffset = i)
            }

            val result = analyze(repo.dir)

            assertFalse(
                result.findings.any {
                    it.severity == Severity.WARNING && it.message.contains("в один день")
                },
                "Не ожидался WARNING про один день",
            )
            assertContains(result.summary, "активных дней: 10")
        }
    }

    // ---------- 9. Игнорируемые файлы ----------

    @Test
    fun `lock-файлы не учитываются в строках изменений`() {
        withGitRepo { repo ->
            repo.commit(
                "feat: add lock file",
                files = mapOf("package-lock.json" to "x".repeat(10_000)),
            )
            repo.commit(
                "feat: add source file",
                files = mapOf("src/Main.kt" to "fun main() {}\n"),
            )

            val result = analyze(repo.dir)

            assertTrue(result.score > 0.0)
            assertTrue(result.findings.any { it.message.contains("Участник") })
        }
    }

    @Test
    fun `бинарные расширения игнорируются`() {
        withGitRepo { repo ->
            repo.commit("feat: add image", files = mapOf("logo.png" to "fake-binary-data"))
            repo.commit("feat: add code", files = mapOf("Main.kt" to "fun main() {}\n"))

            val result = analyze(repo.dir)

            assertTrue(result.score > 0.0)
        }
    }

    // ---------- 10. Итоговый score ----------

    @Test
    fun `score всегда в диапазоне 0 до 100`() {
        withGitRepo { repo ->
            repeat(20) { i ->
                repo.commit(
                    "feat: commit $i with a proper message",
                    authorName = if (i % 2 == 0) "Alice" else "Bob",
                    authorEmail = if (i % 2 == 0) "alice@example.com" else "bob@example.com",
                    dayOffset = i,
                )
            }

            val result = analyze(repo.dir)

            assertTrue(result.score in 0.0..100.0, "score=${result.score}")
        }
    }

    @Test
    fun `идеальный репозиторий получает высокий score`() {
        withGitRepo { repo ->
            repeat(15) { i ->
                repo.commit(
                    "feat: commit $i with a proper message",
                    authorName = if (i % 2 == 0) "Alice" else "Bob",
                    authorEmail = if (i % 2 == 0) "alice@example.com" else "bob@example.com",
                    dayOffset = i,
                )
            }
            repo.branch("feature")
            repo.checkout("feature")
            repo.commit(
                "feat: feature branch work with a proper message",
                authorName = "Alice",
                authorEmail = "alice@example.com",
                dayOffset = 20,
            )

            val result = analyze(repo.dir)

            assertTrue(result.score >= 90.0, "score=${result.score}")
            assertFalse(
                result.findings.any { it.severity == Severity.WARNING || it.severity == Severity.ERROR },
                "Не ожидались WARNING/ERROR в идеальном репозитории",
            )
        }
    }

    @Test
    fun `criterionId и criterionName соответствуют контракту`() {
        withGitRepo { repo ->
            repo.commit("feat: initial commit with a proper message")

            val result = analyze(repo.dir)

            assertEquals("git", result.criterionId)
            assertEquals("История коммитов и вклад участников", result.criterionName)
        }
    }
}