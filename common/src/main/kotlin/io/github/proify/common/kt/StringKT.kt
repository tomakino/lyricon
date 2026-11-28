/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.proify.common.kt

private const val DEFAULT_MAX_LINES = 5

fun String.truncateLines(
    maxLines: Int = DEFAULT_MAX_LINES,
    ellipsis: String = "...",
    lineSeparator: String = System.lineSeparator(),
): String {
    require(maxLines > 0) { "maxLines must be positive, but was $maxLines" }
    val head = lineSequence().take(maxLines + 1).toList()
    if (head.size <= maxLines) return this
    return head.take(maxLines).joinToString(lineSeparator) + ellipsis
}