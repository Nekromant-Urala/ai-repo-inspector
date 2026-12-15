package com.airepo.web

import com.airepo.domain.RepositorySource
import com.airepo.domain.SourceType
import com.airepo.ingestion.LoadedProject
import com.airepo.ingestion.ProjectLoader
import com.fasterxml.jackson.databind.ObjectMapper
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.BDDMockito.given
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@SpringBootTest(properties = [
    "spring.datasource.url=jdbc:h2:mem:audit;MODE=PostgreSQL",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.jpa.hibernate.ddl-auto=create-drop",
    "agent.enabled=false",
    "airepo.tests.mode=STATIC_ONLY",
])
@AutoConfigureMockMvc
class ArchiveFlowTest @Autowired constructor(private val mvc: MockMvc, private val json: ObjectMapper) {
    @MockitoBean
    private lateinit var loader: ProjectLoader

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `ZIP with a list starts background checks and saves a report for each URL`() {
        val urls = listOf("https://github.com/team/first", "https://gitlab.com/group/second")
        urls.forEach { stubRepository(it) }
        val file = zip("demo/repos.txt", urls.joinToString("\n"))
        val rules = """[{"name":"Документация","scale":"0–100","description":"Файл: README.md"}]"""
        val response = mvc.perform(multipart("/api/checks/archive")
            .file(file)
            .file(MockMultipartFile("customCriteria", "", "application/json", rules.toByteArray())))
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$").isArray)
            .andExpect(jsonPath("$.length()").value(urls.size))
            .andReturn().response

        val checks = json.readTree(response.contentAsByteArray)
        urls.forEachIndexed { index, url ->
            val id = checks[index]["id"].asLong()
            awaitReport(id, url)
            mvc.perform(get("/api/checks/$id/report"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.checkId").value(id))
                .andExpect(jsonPath("$.source.type").value("GIT_URL"))
                .andExpect(jsonPath("$.source.value").value(url))
                .andExpect(jsonPath("$.customCriteria[0].name").value("Документация"))
                .andExpect(jsonPath("$.customCriteria[0].scale").value("0–100"))
                .andExpect(jsonPath("$.customCriteria[0].description").value("Файл: README.md"))
                .andExpect(jsonPath("$.customAssessments").isEmpty)
                .andExpect(jsonPath("$.recommendations").isEmpty)
            mvc.perform(post("/api/checks/$id/run")).andExpect(status().isConflict)
        }
    }

    @Test
    fun `TXT ignores comments and duplicates and returns an array even for a single task`() {
        val url = "https://github.com/team/project"
        stubRepository(url)
        val content = "# repos\r\n  $url  \r\n\r\n$url"
        val response = mvc.perform(multipart("/api/checks/archive")
            .file(MockMultipartFile("file", "repos.txt", "text/plain", content.toByteArray())))
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$").isArray)
            .andExpect(jsonPath("$.length()").value(1))
            .andExpect(jsonPath("$[0].sourceValue").value(url))
            .andExpect(jsonPath("$[0].sourceType").value("GIT_URL"))
            .andExpect(jsonPath("$[0].status").value("PENDING"))
            .andReturn().response

        awaitReport(json.readTree(response.contentAsByteArray)[0]["id"].asLong(), url)
    }

    @Test
    fun `ZIP without a TXT list is rejected`() {
        mvc.perform(multipart("/api/checks/archive").file(zip("demo/README.md", "# Example")))
            .andExpect(status().isBadRequest)
    }

    @Test
    fun `TXT with an invalid URL is rejected as a whole`() {
        val content = "https://github.com/team/project\nnot a repository"
        mvc.perform(multipart("/api/checks/archive")
            .file(MockMultipartFile("file", "repos.txt", "text/plain", content.toByteArray())))
            .andExpect(status().isBadRequest)
    }

    private fun stubRepository(url: String) {
        val source = RepositorySource(SourceType.GIT_URL, url)
        val root = Files.createTempDirectory(tempDir, "repo-")
        Files.writeString(root.resolve("README.md"), "# Example")
        given(loader.load(source)).willReturn(LoadedProject(root, source))
    }

    private fun awaitReport(id: Long, url: String) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted {
            mvc.perform(get("/api/checks/$id"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.sourceValue").value(url))
                .andExpect(jsonPath("$.status").value("DONE"))
        }
    }

    private fun zip(entry: String, content: String): MockMultipartFile {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use {
            it.putNextEntry(ZipEntry(entry))
            it.write(content.toByteArray())
            it.closeEntry()
        }
        return MockMultipartFile("file", "repos.zip", "application/zip", bytes.toByteArray())
    }
}
