package com.sickworm.intellij.jugg.ai.mcp.viewhierarchy

import com.google.gson.JsonObject

/** Shorten public virtual IDs while keeping the app-side selector protocol unchanged. */
internal fun String.compactVirtualId(): String =
    if (startsWith("_vir_id_")) "_vid_" + removePrefix("_vir_id_") else this

/**
 * ViewHierarchyRequest describes one socket action request sent to app-side server.
 */
data class ViewHierarchyRequest(
    val action: String,
    val params: Map<String, Any?> = emptyMap(),
)

/**
 * ViewHierarchyResponse is the normalized response envelope from app-side server.
 */
data class ViewHierarchyResponse(
    val status: String?,
    val message: String?,
    val data: JsonObject?,
    val version: String? = null,
)

/**
 * LayoutDumpResult models two transport modes: inline JSON or remote file path.
 */
data class LayoutDumpResult(
    val payloadJson: String?,
    val remoteFilePath: String?,
    val errorMessage: String? = null,
)

/**
 * MatchCandidate carries one candidate entry when multiple elements match.
 */
data class MatchCandidate(
    val text: String,
    val resourceId: String,
    val contentDesc: String,
    val className: String,
    val bounds: List<Int>?,
    val centerX: Int,
    val centerY: Int,
    val source: SourceLocation? = null,
)

/**
 * SourceLocation carries best-effort source metadata reported by the app runtime.
 */
data class SourceLocation(
    val file: String? = null,
    val line: Int? = null,
)

/**
 * FindElementsResult models a budgeted find_elements response.
 */
data class FindElementsResult(
    val matchCount: Int,
    val returnedCount: Int,
    val truncated: Boolean,
    val density: Double,
    val matches: List<MatchCandidate>,
    val errorMessage: String? = null,
    val warnings: List<String> = emptyList(),
)

/**
 * MatchedElementData is the structured element payload returned on element-mode success.
 */
data class MatchedElementData(
    val text: String,
    val className: String,
    val resourceId: String,
    val contentDesc: String,
    val bounds: List<Int>,
    val centerX: Int,
    val centerY: Int,
    val source: SourceLocation? = null,
)

/**
 * VerifyResult is the PASS/FAIL/ERROR outcome from a layout_verify call.
 */
data class VerifyResult(
    val result: String,        // "PASS", "FAIL", "ERROR"
    val message: String,
    val actual: Any? = null,
    val expected: Any? = null,
    val unit: String? = null,
    val candidates: List<MatchCandidate> = emptyList(),
)
sealed class FindAndTapResult {
    data class Success(
        val x: Int,
        val y: Int,
        val matchedElement: MatchedElementData,
        val matchCount: Int,
        val warnings: List<String> = emptyList(),
    ) : FindAndTapResult()

    data class Multiple(
        val matchCount: Int,
        val matches: List<MatchCandidate>,
        val message: String,
        val warnings: List<String> = emptyList(),
    ) : FindAndTapResult()

    data class NotFound(
        val candidates: List<MatchCandidate>,
        val message: String,
    ) : FindAndTapResult()

    data class Failure(
        val message: String,
    ) : FindAndTapResult()
}

/**
 * EvalViewResult models the response from an eval_view request.
 */
data class EvalViewResult(
    val className: String,
    val resourceId: String,
    val density: Double,
    val values: List<EvalViewValue>,
    val source: SourceLocation? = null,
    val errorMessage: String? = null,
    val warnings: List<String> = emptyList(),
)

/**
 * EvalViewValue models one expression evaluation result.
 */
data class EvalViewValue(
    val expression: String,
    val value: Any?,
    val type: String,
    val error: String? = null,
)

/**
 * ExecDexResult models the response from an exec_dex request.
 */
data class ExecDexResult(
    val ok: Boolean,
    val resultJson: String? = null,
    val resultType: String? = null,
    val truncated: Boolean = false,
    val execMs: Long = 0L,
    val thread: String = "main",
    val allowWrite: Boolean = false,
    val processMutated: Boolean = false,
    val timedOut: Boolean = false,
    val mayStillBeRunning: Boolean = false,
    val errorMessage: String? = null,
    val errorType: String? = null,
    val stackTrace: String? = null,
    val serverVersion: String? = null,
)

/**
 * ProbeStatusResult models the response from a probe_status request.
 */
data class ProbeStatusResult(
    val ok: Boolean,
    val jvmtiReady: Boolean = false,
    val abi: String = "unknown",
    val pid: Int = 0,
    val packageName: String? = null,
    val activeProbes: Int = 0,
    val pendingProbes: Int = 0,
    val totalProbes: Int = 0,
    val processMutated: Boolean = false,
    val errorMessage: String? = null,
    val serverVersion: String? = null,
)

/**
 * ProbeInstallResult models the response from a probe_install request.
 */
data class ProbeInstallResult(
    val ok: Boolean,
    val probeId: String? = null,
    val status: String? = null,
    val at: String? = null,
    val mode: String? = null,
    val resolvedLocations: List<String> = emptyList(),
    val hitCount: Int = 0,
    val maxHits: Int = 0,
    val createdAtMs: Long = 0L,
    val processMutated: Boolean = false,
    val errorMessage: String? = null,
    val serverVersion: String? = null,
)

/**
 * ProbePollResult models the response from a probe_poll request.
 */
data class ProbePollResult(
    val ok: Boolean,
    val probeId: String? = null,
    val status: String? = null,
    val at: String? = null,
    val mode: String? = null,
    val resolvedLocations: List<String> = emptyList(),
    val hitCount: Int = 0,
    val maxHits: Int = 0,
    val createdAtMs: Long = 0L,
    val lastHitAtMs: Long = 0L,
    val hitsJson: String? = null,
    val error: String? = null,
    val memoryBudgetExceeded: Boolean = false,
    val processMutated: Boolean = false,
    val errorMessage: String? = null,
    val serverVersion: String? = null,
)

/**
 * ProbeListResult models the response from a probe_list request.
 */
data class ProbeListResult(
    val ok: Boolean,
    val jvmtiReady: Boolean = false,
    val pid: Int = 0,
    val probesJson: String? = null,
    val processMutated: Boolean = false,
    val errorMessage: String? = null,
    val serverVersion: String? = null,
)

/**
 * ProbeClearResult models the response from a probe_clear request.
 */
data class ProbeClearResult(
    val ok: Boolean,
    val probeId: String? = null,
    val pid: Int = 0,
    val cleared: Int = 0,
    val remainingProbes: Int = 0,
    val errorMessage: String? = null,
    val serverVersion: String? = null,
)
