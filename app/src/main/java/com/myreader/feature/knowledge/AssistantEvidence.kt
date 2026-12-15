package com.myreader.feature.knowledge

internal data class AssistantReference(
    val label: String,
    val excerpt: String,
    val position: Long? = null,
    val note: Clipping? = null
)

internal data class AssistantEvidence(val text: String, val references: List<AssistantReference> = emptyList())

internal fun prepareAssistantEvidence(rows: List<AssistantReference>): AssistantEvidence {
    val text = StringBuilder()
    val references = mutableListOf<AssistantReference>()
    for (row in rows) {
        if (row.excerpt.isBlank()) continue
        val number = references.size + 1
        val heading = "[$number] " + row.label.replace(Regex("[\\r\\n]+"), " ").take(220) + "\n"
        val gap = if (text.isEmpty()) "" else "\n\n"
        val remaining = MAX_ASSISTANT_CONTEXT - text.length - heading.length - gap.length
        if (remaining < 24) break
        val included = row.excerpt.take(remaining)
        text.append(gap).append(heading).append(included)
        references += row.copy(excerpt = included)
    }
    return AssistantEvidence(text.toString(), references.toList())
}

internal fun citedAssistantReferences(answer: String, sourceCount: Int): List<Int> =
    Regex("\\[([1-9][0-9]{0,3})\\]").findAll(answer).mapNotNull {
        it.groupValues[1].toIntOrNull()?.takeIf { number -> number <= sourceCount }
    }.distinct().toList()
