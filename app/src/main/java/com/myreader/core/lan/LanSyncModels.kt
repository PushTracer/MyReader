package com.myreader.core.lan

import kotlinx.serialization.Serializable

@Serializable
data class LanDeviceInfo(
    val deviceName: String,
    val port: Int,
    val itemCount: Int,
    val version: String = "1.0",
    val deviceId: String = "",
    val isPcHost: Boolean = false,
    val freeSpaceBytes: Long = -1L,
    val totalSpaceBytes: Long = -1L,
    val authRequired: Boolean = true,
    val metadataSyncVersion: Int = 0,
    val libraryStateVersion: Int = 0
)

@Serializable
data class LanDiscoveredPeer(
    val host: String,
    val port: Int,
    val deviceName: String,
    val itemCount: Int,
    val deviceId: String = "",
    val lastSeenAt: Long = System.currentTimeMillis()
) {
    val baseUrl: String get() = "http://$host:$port"
}

@Serializable
data class LanCatalogItem(
    val id: String,
    val title: String,
    val mediaType: String,
    val fileSizeBytes: Long,
    val hasCover: Boolean,
    val lastPosition: Long,
    val totalUnits: Long,
    val progress: Float,
    val folderTag: String,
    val createdAt: Long,
    val lastOpenedAt: Long,
    val bookmarkCount: Int = 0,
    val contentFingerprint: String = "",
    val metadataUpdatedAt: Long = 0L
)

@Serializable
data class LanBookmarkDto(
    val label: String,
    val position: Long,
    val excerpt: String = "",
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Serializable
internal data class LanItemMetadata(
    val itemId: String,
    val metadataUpdatedAt: Long,
    val contentFingerprint: String = "",
    val title: String? = null,
    val folderTag: String? = null,
    val bookmarks: List<LanBookmarkDto>? = null
)

@Serializable
data class LanProgressUpdate(
    val itemId: String,
    val title: String,
    val mediaType: String,
    val fileSizeBytes: Long,
    val lastPosition: Long,
    val totalUnits: Long,
    val progress: Float,
    val lastOpenedAt: Long = System.currentTimeMillis(),
    val contentFingerprint: String = "",
    val bookmarks: List<LanBookmarkDto> = emptyList(),
    val folderTag: String? = null,
    val preferFurthest: Boolean = false
)

@Serializable
data class LanBeaconPacket(
    val app: String = "MyReaderLAN",
    val deviceName: String,
    val port: Int,
    val itemCount: Int,
    val deviceId: String = ""
)

@Serializable
data class LanHandoffItem(
    val itemId: String,
    val title: String,
    val mediaType: String,
    val fileSizeBytes: Long = 0L,
    val lastPosition: Long = 0L,
    val totalUnits: Long = 0L,
    val progress: Float = 0f,
    val lastOpenedAt: Long = 0L,
    val folderTag: String = "默认书架",
    val deviceId: String = "",
    val deviceName: String = "",
    val contentFingerprint: String = ""
)

@Serializable
data class LanHandoffResponse(
    val item: LanHandoffItem? = null
)

@Serializable
data class LanPullFromPcRequest(
    val pcBaseUrl: String = "",
    val pcDeviceId: String = "",
    val pcDeviceName: String = "",
    val item: LanCatalogItem,
    val bookmarks: List<LanBookmarkDto> = emptyList()
)

@Serializable
data class PendingLanProgressEntry(
    val baseUrl: String,
    val deviceId: String = "",
    val update: LanProgressUpdate,
    val queuedAt: Long = System.currentTimeMillis()
)

@Serializable
data class LanHandshakeRequest(
    val deviceId: String = "",
    val deviceName: String,
    val port: Int,
    val isPcHost: Boolean = false,
    val freeSpaceBytes: Long = -1L,
    val totalSpaceBytes: Long = -1L,
    val itemCount: Int = 0,
    val candidateUrls: List<String> = emptyList(),
    val pairingCode: String = "",
    val peerToken: String = ""
)

@Serializable
data class LanHandshakeResponse(
    val ok: Boolean,
    val directReachable: Boolean,
    val reachableUrl: String? = null,
    val bridgeSupported: Boolean = true,
    val authToken: String = "",
    val deviceId: String = ""
)

@Serializable
data class BridgePollPayload(
    val deviceId: String,
    val deviceName: String,
    val isPcHost: Boolean = true,
    val freeSpaceBytes: Long = -1L,
    val totalSpaceBytes: Long = -1L,
    val itemCount: Int = 0
)

@Serializable
data class BridgeDispatchRequest(
    val reqId: String,
    val method: String,
    val path: String,
    val headers: Map<String, String> = emptyMap(),
    val bodyBase64: String = ""
)
