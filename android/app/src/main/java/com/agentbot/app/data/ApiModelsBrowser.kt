package com.agentbot.app.data

import kotlinx.serialization.Serializable

@Serializable
data class BrowserViewport(
    val width: Int = 412,
    val height: Int = 915,
    val dpr: Int = 2,
    val mobile: Boolean = true,
)

@Serializable
data class BrowserTab(
    val index: Int = 0,
    val url: String? = null,
    val title: String? = null,
    val active: Boolean = false,
)

@Serializable
data class BrowserDownload(
    val name: String = "",
    val path: String = "",
    val bytes: Long = 0,
    val url: String? = null,
    val completedAt: Long = 0,
)

@Serializable
data class BrowserProfileInfo(
    val name: String = "",
    val updatedAt: Long = 0,
    val bytes: Long = 0,
)

@Serializable
data class BrowserSelectOption(
    val value: String = "",
    val label: String = "",
    val selected: Boolean = false,
)

@Serializable
data class BrowserFocusedElement(
    val tag: String = "",
    val inputType: String? = null,
    val label: String = "",
    val value: String = "",
    val placeholder: String? = null,
    val isEditable: Boolean = false,
    val isPassword: Boolean = false,
    val isFile: Boolean = false,
    val multiline: Boolean = false,
    val selector: String? = null,
    val x: Int = 0,
    val y: Int = 0,
    val options: List<BrowserSelectOption> = emptyList(),
)

@Serializable
data class BrowserActionTrace(
    val actor: String = "agent",
    val kind: String = "",
    val summary: String = "",
    val x: Int? = null,
    val y: Int? = null,
    val at: Long = 0,
)

@Serializable
data class BrowserHitTarget(
    val tag: String = "",
    val text: String = "",
    val href: String? = null,
    val src: String? = null,
    val alt: String? = null,
    val isEditable: Boolean = false,
    val selector: String = "",
    val x: Int = 0,
    val y: Int = 0,
)

@Serializable
data class BrowserInspectResponse(
    val browser: BrowserSession,
    val target: BrowserHitTarget? = null,
)

@Serializable
data class BrowserFindResult(
    val query: String = "",
    val activeMatch: Int = 0,
    val totalMatches: Int = 0,
)

@Serializable
data class BrowserFindResponse(
    val browser: BrowserSession,
    val result: BrowserFindResult = BrowserFindResult(),
)

@Serializable
data class BrowserSession(
    val id: String,
    val status: String = "ready",
    val viewport: BrowserViewport = BrowserViewport(),
    val url: String? = null,
    val title: String? = null,
    val createdAt: Long = 0,
    val lastActiveAt: Long = 0,
    val fps: Int = 5,
    /** The actor allowed to mutate the remote page; viewing remains available to both. */
    val control: String = "user",
    val tabs: List<BrowserTab> = emptyList(),
    val activeTab: Int = 0,
    val scrollY: Int = 0,
    val scrollHeight: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val downloads: List<BrowserDownload> = emptyList(),
    val profile: String? = null,
    val proxy: String? = null,
    val lastDialog: String? = null,
    val focusedElement: BrowserFocusedElement? = null,
    val lastAction: BrowserActionTrace? = null,
    val error: String? = null,
) {
    val isReady: Boolean get() = status == "ready"
}

@Serializable
data class BrowserTabResult(
    val closed: Boolean = false,
    val browser: BrowserSession? = null,
)

@Serializable
data class BrowserProfileSaveResult(
    val profile: BrowserProfileInfo = BrowserProfileInfo(),
    val browser: BrowserSession,
)

@Serializable
data class BrowserPageMeta(
    val scrollX: Int = 0,
    val scrollY: Int = 0,
    val scrollWidth: Int = 0,
    val scrollHeight: Int = 0,
    val viewportWidth: Int = 0,
    val viewportHeight: Int = 0,
    val lang: String? = null,
    val description: String? = null,
)

@Serializable
data class BrowserHeading(
    val level: Int = 1,
    val text: String = "",
)

@Serializable
data class BrowserElementSummary(
    val index: Int = 0,
    val tag: String = "",
    val role: String? = null,
    val inputType: String? = null,
    val label: String = "",
    val value: String? = null,
    val placeholder: String? = null,
    val selector: String = "",
    val x: Int = 0,
    val y: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val inViewport: Boolean = true,
    val href: String? = null,
)

@Serializable
data class BrowserPageSnapshot(
    val url: String? = null,
    val title: String? = null,
    val text: String = "",
    val meta: BrowserPageMeta = BrowserPageMeta(),
    val headings: List<BrowserHeading> = emptyList(),
    val elements: List<BrowserElementSummary> = emptyList(),
)

@Serializable
data class BrowserFrame(
    val seq: Long = 0,
    val mime: String = "image/jpeg",
    val width: Int = 0,
    val height: Int = 0,
    val data: String = "",
)
