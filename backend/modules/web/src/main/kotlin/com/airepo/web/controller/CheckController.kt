package com.airepo.web.controller

import com.airepo.domain.AnalysisReport
import com.airepo.web.dto.CheckResponse
import com.airepo.web.dto.CreateCheckRequest
import com.airepo.web.dto.CustomCriterionDto
import com.airepo.web.dto.LlmConfigDto
import com.airepo.web.dto.RunCheckRequest
import com.airepo.web.service.CheckBackgroundRunner
import com.airepo.web.service.CheckOrchestrator
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/checks")
class CheckController(
    private val orchestrator: CheckOrchestrator,
    private val backgroundRunner: CheckBackgroundRunner,
) {

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestBody request: CreateCheckRequest): CheckResponse =
        orchestrator.create(request)

    @PostMapping("/archive", consumes = ["multipart/form-data"])
    @ResponseStatus(HttpStatus.CREATED)
    fun archive(
        @RequestPart file: MultipartFile,
        @RequestPart(required = false) customCriteria: List<CustomCriterionDto>?,
        @RequestPart(required = false) llmConfig: LlmConfigDto?,
    ): List<CheckResponse> {
        val domainLlmConfig = orchestrator.validateAndMapLlmConfig(llmConfig)
        val results = orchestrator.archive(file, customCriteria.orEmpty())
        results.forEach { backgroundRunner.runAsync(it.id, domainLlmConfig) }
        return results
    }

    @GetMapping("/{id}/report")
    fun report(@PathVariable id: Long): JsonNode = orchestrator.report(id)

    @PostMapping("/{id}/run")
    fun run(
        @PathVariable id: Long,
        @RequestBody(required = false) request: RunCheckRequest? = null,
    ): AnalysisReport =
        orchestrator.run(id, request?.llmConfig)

    @GetMapping("/{id}")
    fun status(@PathVariable id: Long): CheckResponse =
        orchestrator.status(id) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Check $id not found")
}