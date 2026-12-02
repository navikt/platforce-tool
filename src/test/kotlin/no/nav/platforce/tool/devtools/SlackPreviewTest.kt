package no.nav.platforce.tool.devtools

import no.nav.platforce.tool.auto.AutoRunNotification
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SlackPreviewTest {
    @Test
    fun `preview includes the real run specific gh link`() {
        val payload =
            captureSlackPreview(
                AutoRunNotification(pullRequests = listOf("https://github.com/example/repo/pull/42"), runId = "preview-run"),
            ).single()
        val preview = renderSlackPreview(listOf("PR notification" to payload))
        assertTrue(preview.contains(">Copy gh merge all command</a>"))
        assertTrue(
            preview.contains("""href="https://platforce-tool.example.invalid/internal/gui/?autoMergeRun=preview-run&amp;autoCopyGh=1""""),
        )
    }

    @Test
    fun `preview offers a native night mode toggle without scripts or changes to Slack attachment colors`() {
        val payload = captureSlackPreview(AutoRunNotification(vulnerabilitiesFound = true)).single()
        val preview = renderSlackPreview(listOf("Warning" to payload))
        assertTrue(preview.contains("""for="nightMode"><input id="nightMode" type="checkbox"> Night mode</label>"""))
        assertTrue(preview.contains("body:has(#nightMode:checked)"))
        assertTrue(preview.contains("color-scheme: light;"))
        assertTrue(preview.contains("color-scheme: dark;"))
        for (variable in listOf("background", "surface", "text", "muted", "border", "button-border", "badge", "link")) {
            assertEquals(2, Regex("--$variable:").findAll(preview).count())
            assertTrue(preview.contains("var(--$variable)"))
        }
        assertTrue(preview.contains("border-left-color:#d99a00"))
        assertFalse(preview.contains("<script"))
    }

    @Test
    fun `preview captures real deduplicated reporter payloads without a Slack connection`() {
        val urls = (1..25).map { "https://github.com/example/service-$it/pull/$it" }
        val payload = captureSlackPreview(AutoRunNotification(pullRequests = urls + urls.first())).single()
        assertTrue(payload["text"].asString.contains("25 pull requests are ready"))
        val preview = renderSlackPreview(listOf("25 PRs" to payload))
        assertEquals(26, Regex("""class="slack-button"""").findAll(preview).count())
        urls.forEach { assertTrue(preview.contains("""href="$it"""")) }
        assertTrue(preview.contains("border-left-color:#2e7d32"))
        assertTrue(preview.contains("&#9989; Auto PRs ready for review"))
        assertTrue(preview.contains("Actual generated JSON payload"))
        assertFalse(preview.contains("<script"))
        assertFalse(preview.contains("hooks.slack.com"))
        assertTrue(captureSlackPreview(AutoRunNotification()).isEmpty())
    }

    @Test
    fun `warning preview preserves the actual call to action and escapes payload and labels`() {
        val payload = captureSlackPreview(AutoRunNotification(vulnerabilitiesFound = true)).single()
        val preview = renderSlackPreview(listOf("<script>alert('label')</script>" to payload))
        assertTrue(preview.contains("&#9888;&#65039; Auto paused: vulnerabilities found"))
        assertTrue(preview.contains("border-left-color:#d99a00"))
        assertTrue(preview.contains(">Review vulnerabilities</a>"))
        assertEquals(1, Regex("""class="slack-button"""").findAll(preview).count())
        assertTrue(preview.contains("&lt;script&gt;"))
        assertFalse(preview.contains("<script"))
        payload.addProperty("text", "<img src=x onerror=alert(1)>")
        val escaped = renderSlackPreview(listOf("Escaping" to payload))
        assertTrue(escaped.contains("&lt;img"))
        assertFalse(escaped.contains("<img"))
    }

    @Test
    fun `preview rejects unsafe links and unsupported content instead of hiding it`() {
        val payload = captureSlackPreview(AutoRunNotification(vulnerabilitiesFound = true)).single()
        payload.addProperty("text", "<javascript:alert(1)|Unsafe>")
        assertThrows(IllegalArgumentException::class.java) { renderSlackPreview(listOf("Unsafe" to payload)) }
        payload.addProperty("text", "Safe")
        payload
            .getAsJsonArray("attachments")[0]
            .asJsonObject
            .getAsJsonArray("blocks")[0]
            .asJsonObject
            .addProperty("type", "section")
        assertThrows(IllegalArgumentException::class.java) { renderSlackPreview(listOf("Unsupported" to payload)) }
    }
}
