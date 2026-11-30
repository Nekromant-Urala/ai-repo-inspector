package com.airepo.analyzer.tests

import com.airepo.analyzer.tests.exec.ExecutionMode
import com.airepo.analyzer.tests.stack.TestStackPlan
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * Конфигурация критерия «Покрытие тестами».
 */
@Component
@ConfigurationProperties(prefix = "airepo.tests")
class TestsModuleProperties {

    /** Включает автоматический запуск тестов. При `false` критерий работает только статически. */
    var enabled: Boolean = true

    /** Как запускать тесты: [ExecutionMode.AUTO] — Docker, если он доступен. */
    var mode: ExecutionMode = ExecutionMode.AUTO

    /** Разрешает запуск тестов на хосте (по умолчанию выключено). */
    var allowLocalExecution: Boolean = false

    /** Максимальное время фазы подготовки (скачивание зависимостей и инструментов покрытия). */
    var prepareTimeout: Duration = Duration.ofMinutes(10)

    /** Максимальное время выполнения одного прогона тестов. */
    var timeout: Duration = Duration.ofMinutes(10)

    /** Общий бюджет времени на все стеки в рамках одной проверки репозитория. */
    var totalTimeout: Duration = Duration.ofMinutes(20)

    /** Целевой процент покрытия: при его достижении критерий получает 100 баллов. */
    var targetCoverage: Double = 80.0

    /** Порог, ниже которого покрытие считается критически низким. */
    var warningCoverage: Double = 50.0

    /** Насколько глубоко искать вложенные проекты (монорепозитории). */
    var maxDetectionDepth: Int = 3

    /** Максимум проектов/стеков, которые запускаются в рамках одной проверки. */
    var maxPlans: Int = 8

    /** Параметры изолированной среды выполнения. */
    var sandbox: SandboxProperties = SandboxProperties()

    /** Переопределение Docker-образов по идентификатору стека (`gradle`, `node`, `php`, `rust`, ...). */
    var images: MutableMap<String, String> = LinkedHashMap()

    /** Возвращает образ для плана с учётом переопределений из конфигурации. */
    fun imageFor(plan: TestStackPlan): String =
        images[plan.id]?.takeIf { it.isNotBlank() } ?: plan.image
}

/**
 * Настройки изолированного контейнера.
 */
class SandboxProperties {

    /** CLI Docker (или podman с docker-совместимым CLI). */
    var dockerBinary: String = "docker"

    /** Значение `DOCKER_HOST`, если демон удалённый. */
    var dockerHost: String? = null

    /** Лимит CPU, например `2.0`. */
    var cpus: String = "2.0"

    /** Лимит памяти контейнера, например `2g`. */
    var memory: String = "2g"

    /** Размер RAM-backed `/tmp` (кеши пакетных менеджеров живут в отдельном volume `/cache`). */
    var tmpfsSize: String = "256m"

    /** Лимит числа процессов в контейнере. */
    var pidsLimit: Int = 512

    /** Сеть фазы установки зависимостей (`bridge` или `none` для полностью герметичного прогона). */
    var network: String = "bridge"

    /**
     * Двухфазная сетевая изоляция: зависимости скачиваются в контейнере подготовки,
     * а сами тесты выполняются в отдельном контейнере с `--network none`.
     */
    var isolateTestNetwork: Boolean = true

    /** Монтировать rootfs контейнера только для чтения. */
    var readOnlyRootFilesystem: Boolean = true

    /** Сбросить все Linux capabilities (`--cap-drop ALL`). */
    var dropAllCapabilities: Boolean = true

    /** Запретить повышение привилегий (`no-new-privileges`). */
    var noNewPrivileges: Boolean = true

    /** Non-root пользователь контейнера (`uid:gid`). Пустое значение — пользователь образа. */
    var user: String? = "1000:1000"

    /** Максимум одновременно выполняющихся тестовых песочниц (защита от OOM при пакетных проверках). */
    var maxConcurrentRuns: Int = 2

    /**
     * Переиспользовать кеш-volume зависимостей (`airepo-cache-<stackId>`) между прогонами.
     * Ускоряет повторные проверки; по умолчанию выключено для полной изоляции между репозиториями.
     */
    var reuseCacheVolumes: Boolean = false

    /** Сколько символов вывода тестов сохранять в отчёте. */
    var maxOutputChars: Int = 20_000

    /** Максимальный размер копии проекта, передаваемой в контейнер. */
    var maxWorkspaceBytes: Long = 512L * 1024 * 1024

    /** Максимальное число файлов в копии проекта. */
    var maxWorkspaceFiles: Int = 20_000

    /** Защита от tar-bomb при извлечении артефактов покрытия из контейнера. */
    var maxArtifactsBytes: Long = 50L * 1024 * 1024

    /** Максимальное число файлов в архиве покрытия. */
    var maxArtifactFiles: Int = 500

    /** Оставить временную копию проекта после запуска (для отладки). */
    var keepWorkspace: Boolean = false

    /** Таймаут проверки доступности Docker-демона. */
    var dockerProbeTimeoutSeconds: Long = 10

    /** TTL кеша проверки доступности Docker-демона. */
    var dockerProbeCacheSeconds: Long = 60
}
