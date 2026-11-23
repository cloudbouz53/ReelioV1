package com.boz.reeliov1.data.processing

import java.util.Locale
import org.json.JSONObject

/**
 * Who measured the cost figure, in the only three states that are honest.
 *
 * A provider-invoiced number and a locally computed one are different kinds of fact and must never be
 * added together or reported as one: one is what the account was charged, the other is arithmetic on a
 * published price list. [UNAVAILABLE] means neither exists, which is a legitimate answer.
 */
enum class CostSource { PROVIDER, ESTIMATED, UNAVAILABLE }

/**
 * Provider accounting for exactly one paid call, captured without touching the call itself.
 *
 * Every field is nullable on purpose: a reported field is stored as reported, and an absent one stays
 * absent. Nothing is filled in from an earlier call, from a default, or from arithmetic on unrelated
 * numbers. The type carries no prompt, no completion, no transcript, no header and no credential — it is
 * safe to put on one log line.
 */
data class ProviderUsage(
    val model: String,
    /** The provider's own id for this generation, for later invoice reconciliation. Never content. */
    val generationId: String?,
    val promptTokens: Long? = null,
    val completionTokens: Long? = null,
    val totalTokens: Long? = null,
    /** Duration billed by a speech-to-text model, when the provider reports one. */
    val audioSeconds: Double? = null,
    /** Measured: the amount the provider reported charging for this call, in USD. */
    val reportedCostUsd: Double? = null,
    /** Estimated: arithmetic on the model's *published* rate, used only when nothing was reported. */
    val estimatedCostUsd: Double? = null,
) {
    val costSource: CostSource
        get() = when {
            reportedCostUsd != null -> CostSource.PROVIDER
            estimatedCostUsd != null -> CostSource.ESTIMATED
            else -> CostSource.UNAVAILABLE
        }

    /**
     * One log-safe line: static labels plus numbers. Percentages are never formatted with the default
     * locale, so a device with Arabic numerals enabled cannot turn a decimal point into a comma.
     */
    fun line(): String = buildString {
        append("model=").append(model)
        append(" input=").append(promptTokens ?: "-")
        append(" output=").append(completionTokens ?: "-")
        append(" total=").append(totalTokens ?: "-")
        append(" seconds=").append(audioSeconds?.let { String.format(Locale.ROOT, "%.3f", it) } ?: "-")
        append(" reported_cost_usd=").append(reportedCostUsd?.let { String.format(Locale.ROOT, "%.8f", it) } ?: "-")
        append(" estimated_cost_usd=").append(estimatedCostUsd?.let { String.format(Locale.ROOT, "%.8f", it) } ?: "-")
        append(" cost_source=").append(costSource.name.lowercase(Locale.ROOT))
        append(" generation=").append(generationId ?: "-")
    }

    companion object {
        /**
         * Extracts the `usage` object of a successful response, or null when the provider sent none.
         *
         * Field names are read in both spellings OpenRouter uses: `prompt_tokens`/`completion_tokens` for
         * chat completions and `input_tokens`/`output_tokens` for transcriptions. `cost` is the provider's
         * own charge; `cost_details.upstream_inference_cost` is deliberately NOT used in its place — it is
         * the upstream provider's cost, not this account's charge, and substituting one for the other would
         * misreport the bill.
         */
        fun from(body: JSONObject, model: String): ProviderUsage? {
            val usage = body.optJSONObject("usage") ?: return null
            val prompt = usage.long("prompt_tokens") ?: usage.long("input_tokens")
            val completion = usage.long("completion_tokens") ?: usage.long("output_tokens")
            val total = usage.long("total_tokens")
            val seconds = usage.decimal("seconds")
            val reported = usage.decimal("cost")?.takeIf { it >= 0.0 }
            return ProviderUsage(
                model = model,
                generationId = body.optString("id").takeIf { it.isNotBlank() && it.length <= 128 },
                promptTokens = prompt,
                completionTokens = completion,
                totalTokens = total,
                audioSeconds = seconds,
                reportedCostUsd = reported,
                estimatedCostUsd = if (reported == null) PublishedRates.estimate(model, prompt, completion) else null,
            )
        }

        private fun JSONObject.long(key: String): Long? = (opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }

        private fun JSONObject.decimal(key: String): Double? =
            (opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }
    }
}

/**
 * Published list prices, in USD, per token — the only basis on which an estimate may be produced.
 *
 * Values come from OpenRouter's public model catalogue (`GET /api/v1/models`), read on 2026-11-11, and are
 * kept here so an estimate is a citation rather than a guess:
 *  - `qwen/qwen3.8-27b`: prompt `0.00000015`, completion `0.000001875`.
 *
 * `elevenlabs/scribe-v2` is not listed there, so it has no entry and produces no estimate. That is the
 * intended behaviour: an invented price is worse than a missing one, and the provider reports `usage.cost`
 * for speech-to-text, which is measured and therefore better than any estimate.
 */
internal object PublishedRates {
    private data class Rate(val promptPerToken: Double, val completionPerToken: Double)

    private val RATES = mapOf("qwen/qwen3.8-27b" to Rate(0.00000015, 0.000001875))

    fun estimate(model: String, promptTokens: Long?, completionTokens: Long?): Double? {
        val rate = RATES[model] ?: return null
        if (promptTokens == null && completionTokens == null) return null
        return (promptTokens ?: 0L) * rate.promptPerToken + (completionTokens ?: 0L) * rate.completionPerToken
    }
}
