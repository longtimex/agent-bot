package com.agentbot.app.data

import kotlinx.serialization.Serializable

@Serializable
data class BrowserViewport(
    val width: Int = 412,
    val height: Int = 915,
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
    val downloads: List<BrowserDownload> = emptyList(),
    val profile: String? = null,
    val proxy: String? = null,
    val lastDialog: String? = null,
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
