package com.airepo.web.service

import com.airepo.domain.CheckStatus
import com.airepo.domain.LlmRequestConfig
import com.airepo.domain.RepositorySource
import com.airepo.ingestion.ProjectLoader
import com.airepo.report.ReportService
import com.airepo.storage.service.ProjectCheckService
import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service

@Service
class CheckBackgroundRunner(
    private val checkService: ProjectCheckService,
    private val loader: ProjectLoader,
    private val reportService: ReportService,
    private val json: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(CheckBackgroundRunner::class.java)

    @Async
    fun runAsync(id: Long, llmConfig: LlmRequestConfig? = null) {
        val entity = checkService.findById(id) ?: return
        if (!checkService.start(id)) return

        try {
            val source = RepositorySource(type = entity.sourceType, value = entity.sourceValue)
            val customCriteria = checkService.findCustomCriteria(id)
            val loaded = loader.load(source, entity.archive)
            val report = try {
                reportService.analyze(
                    loaded = loaded,
                    checkId = id,
                    customCriteria = customCriteria,
                    llmConfig = llmConfig,
                )
            } finally {
                loaded.close()
            }
            checkService.finish(id, json.writeValueAsString(report))
        } catch (e: Exception) {
            log.error("Ошибка при фоновом анализе проверки $id", e)
            checkService.updateStatus(id, CheckStatus.FAILED)
        }
    }
}
