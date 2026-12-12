package com.videoextractor.app.a11y

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import java.io.File
import java.time.Instant

/**
 * Shared Compose semantics assertion and audit reporting helper for JVM Robolectric tests.
 */
object ComposeA11yTestHelper {

    data class AuditFinding(
        val flowId: String,
        val checkName: String,
        val wcagCriteria: List<String>,
        val status: String, // "passed" | "baseline_gap" | "failed"
        val details: String,
    )

    private val findings = mutableListOf<AuditFinding>()

    fun resetReport() {
        findings.clear()
    }

    fun recordFinding(
        flowId: String,
        checkName: String,
        wcagCriteria: List<String>,
        status: String,
        details: String,
    ) {
        findings.add(
            AuditFinding(
                flowId = flowId,
                checkName = checkName,
                wcagCriteria = wcagCriteria,
                status = status,
                details = details,
            )
        )
    }

    /**
     * Assert that a node with [text] is displayed and exposes button role + click action.
     */
    fun assertAccessibleButton(
        rule: ComposeContentTestRule,
        text: String,
        flowId: String,
        substring: Boolean = false,
    ): SemanticsNodeInteraction {
        val nodes = rule.onAllNodesWithText(text, substring = substring, useUnmergedTree = false)
        val count = nodes.fetchSemanticsNodes().size
        assertTrue("Expected at least one node with text '$text', found $count", count > 0)

        val interaction = nodes[0]
        runCatching { interaction.performScrollTo() }
        interaction.assertIsDisplayed()
        interaction.assert(hasClickAction())
        interaction.assert(
            SemanticsMatcher("has Role.Button") { node ->
                node.config.getOrNull(SemanticsProperties.Role) == Role.Button
            }
        )
        recordFinding(
            flowId = flowId,
            checkName = "Button '$text' has accessible label and Role.Button",
            wcagCriteria = listOf("SC 4.1.2"),
            status = "passed",
            details = "Verified displayed, clickable, and Role.Button on '$text'",
        )
        return interaction
    }

    /**
     * Assert that an editable text input exists in the semantics tree.
     */
    fun assertEditableInputPresent(
        rule: ComposeContentTestRule,
        flowId: String,
    ) {
        val root = rule.onRoot(useUnmergedTree = false).fetchSemanticsNode()
        val editableNodes = collectNodes(root).filter { node ->
            node.config.contains(SemanticsProperties.EditableText)
        }
        assertTrue("Expected an editable text field in semantics tree", editableNodes.isNotEmpty())
        recordFinding(
            flowId = flowId,
            checkName = "URL input exposes EditableText semantics",
            wcagCriteria = listOf("SC 4.1.2"),
            status = "passed",
            details = "Found ${editableNodes.size} editable text node(s)",
        )
    }

    /**
     * Audit whether any node in the current tree exposes LiveRegion semantics (SC 4.1.3).
     * Records a documented baseline_gap on build 012a351 when absent instead of masking it.
     */
    fun auditLiveRegions(
        rule: ComposeContentTestRule,
        flowId: String,
        stateName: String,
    ): Int {
        val root = rule.onRoot(useUnmergedTree = false).fetchSemanticsNode()
        val liveCount = collectNodes(root).count { node ->
            node.config.getOrNull(SemanticsProperties.LiveRegion) != null
        }
        recordFinding(
            flowId = flowId,
            checkName = "LiveRegion semantics in '$stateName' state",
            wcagCriteria = listOf("SC 4.1.3"),
            status = if (liveCount > 0) "passed" else "baseline_gap",
            details = if (liveCount > 0) {
                "Found $liveCount LiveRegion node(s)"
            } else {
                "Baseline 012a351 gap: no LiveRegion modifier on status/error text in '$stateName'"
            },
        )
        return liveCount
    }

    /**
     * Audit whether traversal groups or heading semantics are configured in the tree.
     */
    fun auditTraversalAndHeadings(
        rule: ComposeContentTestRule,
        flowId: String,
        stateName: String,
    ): Pair<Int, Int> {
        val root = rule.onRoot(useUnmergedTree = false).fetchSemanticsNode()
        val all = collectNodes(root)
        val traversalGroups = all.count { it.config.getOrNull(SemanticsProperties.IsTraversalGroup) == true }
        val headings = all.count { it.config.contains(SemanticsProperties.Heading) }
        recordFinding(
            flowId = flowId,
            checkName = "Traversal groups & headings in '$stateName' state",
            wcagCriteria = listOf("SC 1.3.1", "SC 2.4.3"),
            status = if (traversalGroups > 0 && headings > 0) "passed" else "baseline_gap",
            details = "traversalGroups=$traversalGroups, headings=$headings (baseline 012a351 tracking)",
        )
        return traversalGroups to headings
    }

    fun writeReports(outputDir: File = defaultReportDir()): Pair<File, File> {
        outputDir.mkdirs()
        val jsonFile = File(outputDir, "android_compose_semantics_report.json")
        val htmlFile = File(outputDir, "android_compose_semantics_report.html")

        val passed = findings.count { it.status == "passed" }
        val baselineGaps = findings.count { it.status == "baseline_gap" }
        val failed = findings.count { it.status == "failed" }

        val rootJson = JSONObject().apply {
            put("surface", "android-compose-robolectric")
            put("generated_at", Instant.now().toString())
            put(
                "summary",
                JSONObject().apply {
                    put("total_checks", findings.size)
                    put("passed", passed)
                    put("baseline_gaps", baselineGaps)
                    put("failed", failed)
                    put("gate_passed", failed == 0)
                }
            )
            put(
                "checks",
                JSONArray().apply {
                    findings.forEach { f ->
                        put(
                            JSONObject().apply {
                                put("flow_id", f.flowId)
                                put("check_name", f.checkName)
                                put("wcag_criteria", JSONArray(f.wcagCriteria))
                                put("status", f.status)
                                put("details", f.details)
                            }
                        )
                    }
                }
            )
        }
        jsonFile.writeText(rootJson.toString(2), Charsets.UTF_8)

        val rows = findings.joinToString("\n") { f ->
            val cls = when (f.status) {
                "passed" -> "pass"
                "baseline_gap" -> "warn"
                else -> "fail"
            }
            "<tr><td><code>${escapeHtml(f.flowId)}</code></td>" +
                "<td>${escapeHtml(f.checkName)}</td>" +
                "<td>${escapeHtml(f.wcagCriteria.joinToString(", "))}</td>" +
                "<td class='$cls'>${escapeHtml(f.status)}</td>" +
                "<td>${escapeHtml(f.details)}</td></tr>"
        }
        val htmlDoc = """<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <title>Android Compose Semantics Accessibility Report</title>
  <style>
    body { font-family: system-ui, sans-serif; margin: 24px; background: #0f172a; color: #e2e8f0; }
    table { width: 100%; border-collapse: collapse; margin-top: 16px; }
    th, td { border: 1px solid #334155; padding: 8px 10px; text-align: left; }
    th { background: #1e293b; }
    code { color: #93c5fd; }
    .pass { color: #34d399; font-weight: 600; }
    .warn { color: #fbbf24; font-weight: 600; }
    .fail { color: #f87171; font-weight: 700; }
  </style>
</head>
<body>
  <h1>Android Compose Semantics Accessibility Report (Robolectric)</h1>
  <p>Total checks: <strong>${findings.size}</strong> | Passed: <strong>$passed</strong> | Baseline gaps: <strong>$baselineGaps</strong> | Failed: <strong>$failed</strong></p>
  <table>
    <thead><tr><th>Flow</th><th>Check</th><th>WCAG 2.2</th><th>Status</th><th>Details</th></tr></thead>
    <tbody>
      $rows
    </tbody>
  </table>
</body>
</html>
"""
        htmlFile.writeText(htmlDoc, Charsets.UTF_8)
        return jsonFile to htmlFile
    }

    private fun defaultReportDir(): File {
        val envDir = System.getenv("ANDROID_A11Y_REPORT_DIR")
        return if (!envDir.isNullOrBlank()) File(envDir) else File("build/reports/a11y")
    }

    private fun collectNodes(node: SemanticsNode): List<SemanticsNode> {
        val out = mutableListOf(node)
        node.children.forEach { child -> out.addAll(collectNodes(child)) }
        return out
    }

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
}
