package com.airepo.analyzer.git

import com.airepo.analyzer.AnalysisContext
import com.airepo.analyzer.CriterionAnalyzers
import com.airepo.domain.CriterionResult
import com.airepo.domain.Finding
import com.airepo.domain.Severity
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.diff.DiffFormatter
import org.eclipse.jgit.diff.RawTextComparator
import org.eclipse.jgit.errors.MissingObjectException
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevSort
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.treewalk.CanonicalTreeParser
import org.eclipse.jgit.treewalk.EmptyTreeIterator
import org.eclipse.jgit.util.io.DisabledOutputStream
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/**
 * Критерий «История коммитов и вклад участников».
 *
 * Анализирует (до 500 последних коммитов по всем веткам):
 * - структуру git-дерева (ветки, merge-коммиты, регулярность по дням);
 * - вклад участников по коммитам и объёму изменённых строк (без lock-файлов и ботов);
 * - качество сообщений коммитов и соответствие Conventional Commits;
 * - наличие shallow clone (.git/shallow).
 */
@Component
class GitHistoryAnalyzer : CriterionAnalyzer {

    override val id: String = "git"
    override val name: String = "История коммитов и вклад участников"

    private val commitLimit = 500

    private val meaninglessMessages = setOf(
        "fix", "fixes", "fixed", "update", "upd", "test", "changes",
        "commit", "initial", "wip", "tmp", "temp", "asdf", "asd",
        "123", "1234", ".", "...",
        "исправил", "фикс", "правки", "тест", "обновление", "изменения",
    )

    // Поддерживает feat:, feat(scope):, fix(api)!: и т.д.
    private val conventionalRegex = Regex(
        """^(feat|fix|docs|style|refactor|perf|test|build|ci|chore|revert)(\([a-zA-Z0-9._/\-]+\))?!?: .+$""",
        RegexOption.IGNORE_CASE,
    )

    private val remotePrefixRegex = Regex("""^refs/remotes/[^/]+/""")

    private val ignoredFileNames = setOf(
        "package-lock.json",
        "yarn.lock",
        "pnpm-lock.yaml",
        "gradle.lockfile",
        "poetry.lock",
        "cargo.lock",
        "composer.lock",
        "gemfile.lock",
        "go.sum",
    )

    private val ignoredExtensions = setOf(
        ".min.js", ".min.css", ".map",
        ".png", ".jpg", ".jpeg", ".gif", ".ico", ".webp", ".svg",
        ".pdf", ".zip", ".tar", ".gz", ".jar", ".war",
        ".woff", ".woff2", ".ttf", ".eot",
    )

    override fun analyze(context: AnalysisContext): CriterionResult {
        val gitDirectory = context.rootDir.resolve(".git")

        if (!Files.exists(gitDirectory)) {
            return CriterionResult(
                criterionId = id,
                criterionName = name,
                score = 0.0,
                summary = "История недоступна: проект загружен без .git.",
                findings = listOf(
                    Finding(
                        severity = Severity.INFO,
                        message = "Для анализа истории загрузите репозиторий по ссылке GIT_URL, а не архивом.",
                    ),
                ),
            )
        }

        return try {
            Git.open(context.rootDir.toFile()).use { git ->
                val repository = git.repository
                val isShallow = Files.exists(repository.directory.toPath().resolve("shallow"))
                val branchNames = collectUniqueBranches(repository)

                val findings = mutableListOf<Finding>()

                if (isShallow) {
                    findings.add(
                        Finding(
                            severity = Severity.WARNING,
                            message = "Обнаружен shallow clone (.git/shallow): доступна только часть истории. " +
                                    "Проверьте модуль ingestion и уберите ограничение --depth 1.",
                        ),
                    )
                }

                RevWalk(repository).use { revWalk ->
                    val commits = collectCommitsAcrossBranches(repository, revWalk)

                    if (commits.isEmpty()) {
                        return CriterionResult(
                            criterionId = id,
                            criterionName = name,
                            score = 0.0,
                            summary = "В репозитории пока нет коммитов.",
                            findings = listOf(
                                Finding(
                                    severity = Severity.INFO,
                                    message = "История Git пуста, поэтому оценить её качество невозможно.",
                                ),
                            ),
                        )
                    }

                    val mergeCommits = commits.filter { it.parentCount > 1 }
                    val regularCommits = commits.filter { it.parentCount <= 1 }
                    val analyzedCommits = regularCommits.ifEmpty { commits }

                    // 1. Вклад участников (коммиты + изменённые строки)
                    val contributors = calculateContributors(repository, revWalk, commits)
                    val totalAuthoredCommits = contributors.values.sumOf { it.regularCommits }
                    val totalLineChanges = contributors.values.sumOf { it.totalLinesChanged }

                    val rankedContributors = contributors.values
                        .map { stats ->
                            val commitShare = if (totalAuthoredCommits > 0) {
                                stats.regularCommits * 100.0 / totalAuthoredCommits
                            } else {
                                0.0
                            }
                            val lineShare = if (totalLineChanges > 0) {
                                stats.totalLinesChanged * 100.0 / totalLineChanges
                            } else {
                                commitShare
                            }
                            val combinedShare = if (totalLineChanges > 0) {
                                commitShare * 0.4 + lineShare * 0.6
                            } else {
                                commitShare
                            }
                            RankedContributor(stats, commitShare, lineShare, combinedShare)
                        }
                        .sortedByDescending { it.combinedShare }

                    rankedContributors.forEach { entry ->
                        val s = entry.stats
                        val mergeSuffix = if (s.mergeCommits > 0) ", merge: ${s.mergeCommits}" else ""
                        findings.add(
                            Finding(
                                severity = Severity.INFO,
                                message = "Участник ${s.displayName}: общий вклад ${fmt(entry.combinedShare)}% " +
                                        "(${s.regularCommits} коммитов [${fmt(entry.commitShare)}%], " +
                                        "+${s.linesAdded}/-${s.linesDeleted} строк [${fmt(entry.lineShare)}%]$mergeSuffix).",
                            ),
                        )
                    }

                    // 2. Структура git-дерева и ритм разработки
                    val activeDays = commits
                        .map { Instant.ofEpochSecond(it.commitTime.toLong()).atZone(ZoneOffset.UTC).toLocalDate() }
                        .toSet()

                    findings.add(
                        Finding(
                            severity = Severity.INFO,
                            message = "Git-дерево: веток — ${branchNames.size}, коммитов — ${commits.size} " +
                                    "(из них merge: ${mergeCommits.size}), активных дней — ${activeDays.size}.",
                        ),
                    )

                    if (commits.size == 1 && !isShallow) {
                        findings.add(
                            Finding(
                                severity = Severity.WARNING,
                                message = "В репозитории всего 1 коммит — история разработки отсутствует " +
                                        "(возможно, проект залит целиком одним коммитом).",
                            ),
                        )
                    }

                    if (branchNames.size <= 1 && mergeCommits.isEmpty() && commits.size >= 10) {
                        findings.add(
                            Finding(
                                severity = Severity.WARNING,
                                message = "Вся разработка велась в одной ветке без ветвления и merge-коммитов.",
                            ),
                        )
                    }

                    if (commits.size >= 10 && activeDays.size == 1) {
                        findings.add(
                            Finding(
                                severity = Severity.WARNING,
                                message = "Все ${commits.size} коммитов сделаны в один день (${activeDays.first()}). " +
                                        "Разработка велась неравномерно.",
                            ),
                        )
                    }

                    // 3. Качество сообщений (merge-коммиты исключены, чтобы не давать ложных штрафов)
                    val badMessages = analyzedCommits.filter { commit ->
                        val message = commit.shortMessage.trim()
                        val normalized = message.lowercase(Locale.ROOT)
                        message.length < 10 ||
                                normalized in meaninglessMessages ||
                                normalized.matches(Regex("""\d+"""))
                    }

                    if (badMessages.isNotEmpty()) {
                        findings.add(
                            Finding(
                                severity = Severity.WARNING,
                                message = "Найдено ${badMessages.size} неинформативных сообщений " +
                                        "из ${analyzedCommits.size} обычных коммитов.",
                            ),
                        )
                        badMessages.take(5).forEach { commit ->
                            findings.add(
                                Finding(
                                    severity = Severity.WARNING,
                                    message = "Проверьте сообщение коммита: \"${commit.shortMessage.take(120)}\" " +
                                            "(автор: ${commit.authorIdent.name}).",
                                ),
                            )
                        }
                    }

                    // 4. Проверка Conventional Commits
                    val withoutConvention = analyzedCommits.filter { commit ->
                        !conventionalRegex.matches(commit.shortMessage.trim())
                    }

                    if (withoutConvention.isNotEmpty()) {
                        findings.add(
                            Finding(
                                severity = Severity.INFO,
                                message = "${withoutConvention.size} из ${analyzedCommits.size} сообщений " +
                                        "не соответствуют Conventional Commits (например, feat(api): ... или fix: ...).",
                            ),
                        )
                    }

                    // 5. Проверка распределения вклада
                    val maxShare = rankedContributors.firstOrNull()?.combinedShare ?: 0.0
                    if (rankedContributors.size == 1) {
                        findings.add(
                            Finding(
                                severity = Severity.INFO,
                                message = "В репозитории зафиксирован только 1 участник (соло-проект).",
                            ),
                        )
                    } else if (rankedContributors.size > 1 && maxShare >= 80.0) {
                        findings.add(
                            Finding(
                                severity = Severity.WARNING,
                                message = "На одного участника приходится ${fmt(maxShare)}% общего вклада. " +
                                        "Распределение работы в команде заметно перекошено.",
                            ),
                        )
                    }

                    // 6. Итоговая оценка (0..100)
                    val score = calculateScore(
                        totalCommits = commits.size,
                        analyzedCommitsCount = analyzedCommits.size,
                        badMessagesCount = badMessages.size,
                        withoutConventionCount = withoutConvention.size,
                        branchCount = branchNames.size,
                        mergeCount = mergeCommits.size,
                        activeDaysCount = activeDays.size,
                        contributorCount = rankedContributors.size,
                        maxContributorShare = maxShare,
                    )

                    val summary = "Проанализировано ${commits.size} коммитов " +
                            "(веток: ${branchNames.size}, merge: ${mergeCommits.size}), " +
                            "участников: ${rankedContributors.size}, активных дней: ${activeDays.size}. " +
                            "Неинформативных сообщений: ${badMessages.size}. " +
                            "Оценка: ${fmt(score)}/100."

                    CriterionResult(
                        criterionId = id,
                        criterionName = name,
                        score = score,
                        summary = summary,
                        findings = findings,
                    )
                }
            }
        } catch (e: Exception) {
            CriterionResult(
                criterionId = id,
                criterionName = name,
                score = 0.0,
                summary = "Не удалось проанализировать Git-историю: ${e.message ?: e.javaClass.simpleName}",
                findings = listOf(
                    Finding(
                        severity = Severity.ERROR,
                        message = "Ошибка чтения репозитория Git. Проверьте его целостность и доступность.",
                    ),
                ),
            )
        }
    }

    private fun collectUniqueBranches(repository: Repository): Set<String> {
        val refs = repository.refDatabase.getRefsByPrefix(Constants.R_HEADS) +
                repository.refDatabase.getRefsByPrefix(Constants.R_REMOTES)

        return refs
            .filterNot { it.isSymbolic || it.name.endsWith("/HEAD") }
            .map { ref ->
                ref.name
                    .removePrefix(Constants.R_HEADS)
                    .replace(remotePrefixRegex, "")
            }
            .filter { it.isNotBlank() }
            .toSet()
    }

    private fun collectCommitsAcrossBranches(
        repository: Repository,
        revWalk: RevWalk,
    ): List<RevCommit> {
        revWalk.sort(RevSort.COMMIT_TIME_DESC)

        val refs = repository.refDatabase.getRefsByPrefix(Constants.R_HEADS) +
                repository.refDatabase.getRefsByPrefix(Constants.R_REMOTES)

        var markedAny = false
        for (ref in refs) {
            if (ref.isSymbolic || ref.name.endsWith("/HEAD")) continue
            val targetId = ref.peeledObjectId ?: ref.objectId ?: continue
            runCatching {
                revWalk.markStart(revWalk.parseCommit(targetId))
                markedAny = true
            }
        }

        // Запасной вариант для detached HEAD
        repository.resolve(Constants.HEAD)?.let { headId ->
            runCatching {
                revWalk.markStart(revWalk.parseCommit(headId))
                markedAny = true
            }
        }

        if (!markedAny) return emptyList()

        val result = mutableListOf<RevCommit>()
        for (commit in revWalk) {
            result.add(commit)
            if (result.size >= commitLimit) break
        }
        return result
    }

    private fun calculateContributors(
        repository: Repository,
        revWalk: RevWalk,
        commits: List<RevCommit>,
    ): Map<String, ContributorStats> {
        val statsByKey = linkedMapOf<String, ContributorStats>()

        DiffFormatter(DisabledOutputStream.INSTANCE).use { diffFormatter ->
            diffFormatter.setRepository(repository)
            diffFormatter.setDiffComparator(RawTextComparator.DEFAULT)
            diffFormatter.setContext(0)
            diffFormatter.isDetectRenames = true

            for (commit in commits) {
                val ident = commit.authorIdent
                val email = ident.emailAddress?.trim()?.lowercase(Locale.ROOT).orEmpty()
                val name = ident.name?.trim().orEmpty()

                if (isBot(name, email)) continue

                val key = email.ifEmpty { name.lowercase(Locale.ROOT) }.ifEmpty { "unknown" }
                val displayName = when {
                    name.isNotEmpty() && email.isNotEmpty() -> "$name <$email>"
                    name.isNotEmpty() -> name
                    email.isNotEmpty() -> email
                    else -> "Неизвестный автор"
                }

                val stats = statsByKey.getOrPut(key) { ContributorStats(displayName) }

                if (commit.parentCount > 1) {
                    stats.mergeCommits++
                    continue
                }

                stats.regularCommits++
                val diffStats = computeCommitDiffStats(repository, revWalk, diffFormatter, commit)
                stats.linesAdded += diffStats.added
                stats.linesDeleted += diffStats.deleted
            }
        }

        return statsByKey
    }

    private fun computeCommitDiffStats(
        repository: Repository,
        revWalk: RevWalk,
        diffFormatter: DiffFormatter,
        commit: RevCommit,
    ): DiffStats {
        return try {
            val newTreeIter = CanonicalTreeParser().apply {
                repository.newObjectReader().use { reader ->
                    reset(reader, commit.tree.id)
                }
            }

            val oldTreeIter = if (commit.parentCount == 0) {
                EmptyTreeIterator()
            } else {
                val parent = revWalk.parseCommit(commit.getParent(0).id)
                CanonicalTreeParser().apply {
                    repository.newObjectReader().use { reader ->
                        reset(reader, parent.tree.id)
                    }
                }
            }

            var added = 0L
            var deleted = 0L
            val diffs = diffFormatter.scan(oldTreeIter, newTreeIter)
            for (diff in diffs) {
                val path = diff.newPath.takeIf { it != "/dev/null" } ?: diff.oldPath
                if (isIgnoredPath(path)) continue

                val header = diffFormatter.toFileHeader(diff)
                for (edit in header.toEditList()) {
                    added += (edit.endB - edit.beginB).toLong()
                    deleted += (edit.endA - edit.beginA).toLong()
                }
            }
            DiffStats(added, deleted)
        } catch (_: MissingObjectException) {
            // Граница shallow-клона: родительский коммит отсутствует в локальном .git
            DiffStats(0, 0)
        } catch (_: Exception) {
            DiffStats(0, 0)
        }
    }

    private fun isBot(name: String, email: String): Boolean {
        val combined = "$name $email".lowercase(Locale.ROOT)
        return "[bot]" in combined ||
                "dependabot" in combined ||
                "renovate" in combined ||
                "github-actions" in combined
    }

    private fun isIgnoredPath(path: String): Boolean {
        val normalized = path.lowercase(Locale.ROOT)
        val fileName = normalized.substringAfterLast('/')
        return fileName in ignoredFileNames ||
                ignoredExtensions.any { normalized.endsWith(it) }
    }

    private fun calculateScore(
        totalCommits: Int,
        analyzedCommitsCount: Int,
        badMessagesCount: Int,
        withoutConventionCount: Int,
        branchCount: Int,
        mergeCount: Int,
        activeDaysCount: Int,
        contributorCount: Int,
        maxContributorShare: Double,
    ): Double {
        // 1. Качество сообщений (до 35 баллов)
        val badRatio = badMessagesCount.toDouble() / analyzedCommitsCount.coerceAtLeast(1)
        val messageScore = 35.0 * (1.0 - badRatio)

        // 2. Conventional Commits (до 15 баллов)
        val missingConventionRatio = withoutConventionCount.toDouble() / analyzedCommitsCount.coerceAtLeast(1)
        val conventionScore = 15.0 * (1.0 - missingConventionRatio)

        // 3. Глубина истории и структура git-дерева (до 25 баллов)
        val depthScore = when {
            totalCommits >= 15 -> 10.0
            totalCommits >= 5 -> 8.0
            totalCommits >= 2 -> 5.0
            else -> 2.0
        }
        val branchingScore = when {
            branchCount > 1 || mergeCount > 0 -> 10.0
            totalCommits < 5 -> 5.0
            else -> 3.0
        }
        val activityScore = when {
            activeDaysCount >= 3 -> 5.0
            activeDaysCount == 2 -> 3.0
            totalCommits < 5 -> 3.0
            else -> 1.0
        }
        val treeScore = depthScore + branchingScore + activityScore

        // 4. Баланс вклада участников (до 25 баллов)
        val balanceScore = when {
            contributorCount <= 1 -> 25.0
            maxContributorShare >= 90.0 -> 5.0
            maxContributorShare >= 80.0 -> 12.0
            maxContributorShare >= 70.0 -> 18.0
            else -> 25.0
        }

        return (messageScore + conventionScore + treeScore + balanceScore).coerceIn(0.0, 100.0)
    }

    private fun fmt(value: Double): String = String.format(Locale.US, "%.1f", value)

    private data class DiffStats(val added: Long, val deleted: Long)

    private data class ContributorStats(
        val displayName: String,
        var regularCommits: Int = 0,
        var mergeCommits: Int = 0,
        var linesAdded: Long = 0,
        var linesDeleted: Long = 0,
    ) {
        val totalLinesChanged: Long get() = linesAdded + linesDeleted
    }

    private data class RankedContributor(
        val stats: ContributorStats,
        val commitShare: Double,
        val lineShare: Double,
        val combinedShare: Double,
    )
}
