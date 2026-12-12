package com.airepo.web.service

import com.airepo.agent.AgentProperties
import com.airepo.agent.LlmProviderResolver
import com.airepo.domain.AnalysisReport
import com.airepo.domain.CheckStatus
import com.airepo.domain.CustomCriterion
import com.airepo.domain.LlmRequestConfig
import com.airepo.domain.RepositorySource
import com.airepo.domain.SourceType
import com.airepo.ingestion.ProjectLoader
import com.airepo.report.ReportService
import com.airepo.storage.entity.ProjectCheckEntity
import com.airepo.storage.service.ProjectCheckService
import com.airepo.web.dto.CheckResponse
import com.airepo.web.dto.CreateCheckRequest
import com.airepo.web.dto.CustomCriterionDto
import com.airepo.web.dto.LlmConfigDto
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.util.zip.ZipInputStream
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException

/**
 * Оркестрирует полный цикл проверки:
 * создание задачи -> загрузка проекта -> прогон критериев -> отчёт.
 */
@Service
class CheckOrchestrator(
    private val checkService: ProjectCheckService,
    private val json: ObjectMapper,
    private val loader: ProjectLoader,
    private val reportService: ReportService,
    private val agentProperties: AgentProperties,
    private val llmProviderResolver: LlmProviderResolver,
    private val llmConfigStore: InMemoryLlmConfigStore,
) {

    /** Создаёт одну задачу в статусе PENDING вместе с пользовательскими критериями. */
    fun create(req: CreateCheckRequest): CheckResponse {
        if (!isValidUrl(req.value)) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Недопустимая ссылка")
        }
        val customCriteria = validateAndMapCriteria(req.customCriteria)
        val llmConfig = validateAndMapLlmConfig(req.llmConfig)
        val source = RepositorySource(type = req.type, value = req.value)
        val created = checkService.create(
            source = source,
            customCriteria = customCriteria,
        )
        if (llmConfig != null) {
            llmConfigStore.put(created.id, llmConfig)
        }
        return created.toResponse()
    }

    fun validateAndMapLlmConfig(dto: LlmConfigDto?): LlmRequestConfig? {
        if (dto == null) return null

        val key = dto.apiKey?.trim()?.takeIf { it.isNotEmpty() }
        val model = dto.model?.trim()?.takeIf { it.isNotEmpty() }

        if (key != null && (key.length > 512 || key.any { it == '\r' || it == '\n' })) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректный формат API-ключа")
        }
        if (model != null && (model.length > 128 || model.any { it == '\r' || it == '\n' })) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Некорректное имя модели")
        }

        val provider = dto.provider
        if (provider != null &&
            provider != agentProperties.defaultProvider &&
            key == null &&
            !llmProviderResolver.hasServerKey(provider)
        ) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Для провайдера ${provider.name} необходимо указать пользовательский API-ключ",
            )
        }

        if (provider == null && key == null && model == null) return null
        return LlmRequestConfig(provider = provider, apiKey = key, model = model)
    }

    /** Проверка валидности URL (вынесена отдельно, чтобы использовать и в списке). */
    private fun isValidUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        return uri.scheme == "https" &&
                uri.host?.lowercase()?.removePrefix("www.") in setOf("github.com", "gitlab.com") &&
                uri.rawUserInfo == null && uri.port == -1 && uri.query == null && uri.fragment == null &&
                uri.rawPath?.let { Regex("/[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)+/?").matches(it) } == true &&
                uri.rawPath.split('/').none { it == "." || it == ".." }
    }

    private fun validateAndMapCriteria(criteria: List<CustomCriterionDto>): List<CustomCriterion> {
        if (criteria.size > 20 || criteria.any {
                it.name.isBlank() || it.name.length > 120 ||
                        it.scale.isBlank() || it.scale.length > 160 ||
                        it.description.isBlank() || it.description.length > 2000
            }
        ) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Проверьте дополнительные критерии")
        }
        return criteria.map { it.toDomain() }
    }

    /**
     * Принимает файл (ZIP с txt внутри или просто TXT), извлекает список ссылок
     * и создаёт пачку задач проверки. Возвращает список созданных задач.
     */
    fun archive(file: MultipartFile, criteria: List<CustomCriterionDto>): List<CheckResponse> {
        val name = file.originalFilename.orEmpty().lowercase()

        if (file.size > 50L * 1024 * 1024) throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE)
        val bytes = file.bytes

        // 1. Извлекаем ссылки в зависимости от типа файла
        val urls = when {
            name.endsWith(".zip") -> {
                if (!bytes.take(4).toByteArray().contentEquals(byteArrayOf(80, 75, 3, 4))) {
                    throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Файл поврежден или не является ZIP")
                }
                extractUrlsFromZip(bytes)
            }
            name.endsWith(".txt") -> parseTxt(bytes)
            else -> throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Поддерживаются только ZIP или TXT")
        }

        // 2. Валидация списка и критериев до записи в БД
        if (urls.isEmpty()) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "В файле не найдено ссылок")
        if (urls.size > 20) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Максимум 20 репозиториев в списке")

        val invalidUrl = urls.firstOrNull { !isValidUrl(it) }
        if (invalidUrl != null) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Недопустимая ссылка в списке: $invalidUrl")
        }
        val customCriteria = validateAndMapCriteria(criteria)

        // 3. Создаём задачи
        return urls.map { url ->
            val source = RepositorySource(type = SourceType.GIT_URL, value = url)
            checkService.create(
                source = source,
                customCriteria = customCriteria,
            ).toResponse()
        }
    }

    private fun parseTxt(bytes: ByteArray): List<String> =
        bytes.toString(Charsets.UTF_8)
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .distinct()

    private fun extractUrlsFromZip(bytes: ByteArray): List<String> {
        ZipInputStream(bytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.lowercase().endsWith(".txt")) {
                    return parseTxt(zip.readAllBytes())
                }
                entry = zip.nextEntry
            }
        }
        return emptyList()
    }

    fun report(id: Long): JsonNode {
        val check = checkService.findById(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        return json.readTree(check.reportJson ?: throw ResponseStatusException(HttpStatus.CONFLICT))
    }

    /** Возвращает текущий статус задачи. */
    fun status(id: Long): CheckResponse? =
        checkService.findById(id)?.toResponse()

    /**
     * Запускает анализ синхронно и возвращает готовый отчёт.
     * (Этот метод остаётся для обратной совместимости одиночных проверок).
     */
    fun run(id: Long, llmConfigDto: LlmConfigDto? = null): AnalysisReport {
        val entity = checkService.findById(id)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Check $id not found")

        val explicitLlmConfig = validateAndMapLlmConfig(llmConfigDto)
        val effectiveLlmConfig = explicitLlmConfig ?: llmConfigStore.consume(id)

        if (!checkService.start(id)) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "Проверка уже запускалась")
        }
        try {
            val source = RepositorySource(type = entity.sourceType, value = entity.sourceValue)
            val customCriteria = checkService.findCustomCriteria(id)
            val loaded = loader.load(source, entity.archive)
            val report = try {
                reportService.analyze(
                    loaded = loaded,
                    checkId = id,
                    customCriteria = customCriteria,
                    llmConfig = effectiveLlmConfig,
                )
            } finally {
                loaded.close()
            }
            checkService.finish(id, json.writeValueAsString(report))
            return report
        } catch (e: Exception) {
            checkService.updateStatus(id, CheckStatus.FAILED)
            throw e
        }
    }
}

private fun CustomCriterionDto.toDomain() = CustomCriterion(
    name = name,
    scale = scale,
    description = description,
)

private fun ProjectCheckEntity.toResponse() = CheckResponse(
    id = id,
    status = status,
    sourceType = sourceType,
    sourceValue = sourceValue,
)