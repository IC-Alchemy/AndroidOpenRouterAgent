package com.example.openrouteragent

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

data class CatalogModel(
    val id: String,
    val name: String,
    val contextLength: Int,
    val parameters: Set<String>,
    val inputModalities: Set<String> = setOf("text"),
    val outputModalities: Set<String> = setOf("text"),
    val promptPrice: BigDecimal? = null,
    val completionPrice: BigDecimal? = null,
) {
    val supportsTools: Boolean get() = "tools" in parameters
    val supportsImageInput: Boolean get() = "image" in inputModalities

    val tokenPriceLabel: String get() =
        "${promptPrice.tokenPrice()} input · ${completionPrice.tokenPrice()} output / 1M tokens"
}

internal fun parseModelCatalog(raw: String): List<CatalogModel> {
    val data = JSONObject(raw).getJSONArray("data")
    return (0 until data.length()).mapNotNull { index ->
        val item = data.optJSONObject(index) ?: return@mapNotNull null
        val id = item.optString("id").trim().ifBlank { return@mapNotNull null }
        val architecture = item.optJSONObject("architecture")
        val pricing = item.optJSONObject("pricing")
        CatalogModel(
            id, item.optString("name").ifBlank { id }, item.optInt("context_length"),
            item.optJSONObject("supported_parameters")?.keys()?.asSequence()?.toSet()
                ?: item.optJSONArray("supported_parameters").values(),
            architecture?.optJSONArray("input_modalities").values().ifEmpty { setOf("text") },
            architecture?.optJSONArray("output_modalities").values().ifEmpty { setOf("text") },
            pricing?.price("prompt"), pricing?.price("completion"),
        )
    }.distinctBy { it.id }
}

internal fun selectModel(config: AgentConfig, models: List<CatalogModel>, requireImage: Boolean = false): CatalogModel? {
    val eligible = models.filter {
        !config.isModelDisabled(it.id) && "text" in it.outputModalities &&
            (!config.agentToolsEnabled() || it.supportsTools) && (!requireImage || it.supportsImageInput)
    }
    return eligible.firstOrNull { it.id == config.model }
        ?: eligible.firstOrNull { it.id == DEFAULT_MODEL }
        ?: eligible.firstOrNull()
}

internal fun AgentConfig.isModelDisabled(id: String): Boolean =
    id in disabledModels || id.substringBefore(':') in disabledModels

internal fun List<CatalogModel>.recentFirst(recent: List<String>): List<CatalogModel> {
    val positions = recent.withIndex().associate { it.value to it.index }
    return sortedWith(compareBy({ positions[it.id] ?: Int.MAX_VALUE }, { it.name.lowercase() }, { it.id }))
}

internal fun parseImagePrices(raw: String): String? {
    data class Rate(val unit: String, val cost: BigDecimal, val variant: String?)
    val rates = JSONObject(raw).optJSONArray("endpoints").items().flatMap { endpoint ->
        endpoint.optJSONArray("pricing").items().mapNotNull { price ->
            if (price.optString("billable") != "output_image") return@mapNotNull null
            val unit = price.optString("unit").takeIf { it in setOf("image", "megapixel", "token") }
                ?: return@mapNotNull null
            val cost = price.price("cost_usd") ?: return@mapNotNull null
            Rate(unit, cost, (price.opt("variant") as? String)?.takeIf(String::isNotBlank))
        }
    }
    return listOf("image", "megapixel", "token").mapNotNull { unit ->
        val available = rates.filter { it.unit == unit }
        val cheapest = available.minByOrNull { it.cost } ?: return@mapNotNull null
        val prefix = if (available.any { it.cost.compareTo(cheapest.cost) != 0 || it.variant != null }) "From " else ""
        if (unit == "token") "${prefix}${cheapest.cost.tokenPrice()} / 1M image tokens"
        else "${prefix}${cheapest.cost.dollars()} / $unit"
    }.joinToString(" · ").ifBlank { null }
}

private fun JSONArray?.items(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull(::optJSONObject)

private fun JSONArray?.values(): Set<String> =
    if (this == null) emptySet() else (0 until length()).mapNotNull { opt(it) as? String }.toSet()

private fun JSONObject.price(key: String): BigDecimal? =
    optString(key).toBigDecimalOrNull()?.takeIf { it.signum() >= 0 }

private fun BigDecimal.dollars(): String = "$" + stripTrailingZeros().toPlainString()
private fun BigDecimal?.tokenPrice(): String = this?.movePointRight(6)?.dollars() ?: "Variable"
