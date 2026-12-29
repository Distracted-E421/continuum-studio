package dev.continuumlogic.continuumstudio.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Models for the Continuum local-agent fleet: which models exist, which hosts are serving them,
 * and which one a chat request should go to.
 *
 * These mirror the gateway's `/v1/agent/catalog` response. Three fields are deliberately
 * tri-state or nullable rather than defaults, because collapsing them produces a UI that lies:
 *
 * - [FleetModel.present] is `Boolean?`: `true`/`false` only when the gateway could actually
 *   inspect its own disk, and `null` for a model that lives on another host. Treating `null` as
 *   `false` greys out every remote model, which is the bug this shape exists to avoid.
 * - [FleetModel.arcSafe] comes from the gateway, which classifies the quantisation from the
 *   filename. An i-quant on the Arc costs about 2x prefill, so the picker warns rather than
 *   silently offering a slow model.
 * - [FleetDevice.modelDetail] is null when the device did not declare which model it has loaded.
 */

/** One set of weights and what it takes to run it correctly. */
@Serializable
data class FleetModel(
    val id: String,
    val label: String,
    /** Base model this derives from, so stock and obliterated pair up in the UI. */
    val base: String,
    /** "stock" or "obliterated". */
    val lineage: String,
    val path: String,
    @SerialName("size_gib") val sizeGib: Float = 0f,
    /** "k_quant", "i_quant" or "legacy". */
    val quant: String = "k_quant",
    val context: Int = 0,
    /** Carries MTP/NextN tensors, so speculative decoding is valid and worth ~67% decode. */
    val mtp: Boolean = false,
    /** A reasoning model: needs `--reasoning off` server-side or `content` comes back empty. */
    val reasoning: Boolean = false,
    val notes: String = "",
    /** true = on the gateway's disk, false = checked and absent, null = on another host. */
    val present: Boolean? = null,
    @SerialName("arc_safe") val arcSafe: Boolean = true,
    @SerialName("required_flags") val requiredFlags: List<String> = emptyList()
) {
    /** Whether the user can pick this without a caveat. */
    val isObliterated: Boolean get() = lineage == "obliterated"

    /**
     * Whether this is safe to run on the Intel Arc without a 2x prefill penalty.
     *
     * Surfaced as a warning rather than a block: the model works, it is just slow, and the user
     * may not care on a card that is otherwise idle.
     */
    val isSlowOnArc: Boolean get() = !arcSafe
}

/** A host that is serving a model right now. */
@Serializable
data class FleetDevice(
    val id: String,
    val label: String,
    val url: String,
    /** Which catalogue model this device has loaded, if it was declared. */
    val model: String? = null,
    val hardware: String = "",
    val location: String = "",
    /** Whether the device's files are on the gateway's own host. */
    val local: Boolean = false,
    @SerialName("model_detail") val modelDetail: FleetModel? = null
) {
    /** One line for a list row: what this device is and what it is running. */
    val summary: String
        get() = when {
            hardware.isNotBlank() && modelDetail != null -> "$hardware · ${modelDetail.label}"
            hardware.isNotBlank() -> hardware
            modelDetail != null -> modelDetail.label
            else -> url
        }
}

/** The whole catalogue: what can be run, and where. */
@Serializable
data class FleetCatalog(
    val models: List<FleetModel> = emptyList(),
    val devices: List<FleetDevice> = emptyList(),
    /** Which device the gateway uses when the client names none. */
    @SerialName("default_device") val defaultDevice: String? = null,
    @SerialName("default_url") val defaultUrl: String? = null
) {
    /** Group models by their base, so a stock/obliterated pair can be shown together. */
    fun byBase(): Map<String, List<FleetModel>> =
        models.groupBy { it.base }.toSortedMap()

    /** Devices that are actually serving something, which is what a picker should offer. */
    fun servingDevices(): List<FleetDevice> = devices
}

/** A saved choice of where to run, persisted between launches. */
@Serializable
data class FleetSelection(
    val deviceId: String? = null,
    val modelId: String? = null
) {
    val isDefault: Boolean get() = deviceId == null && modelId == null
}
