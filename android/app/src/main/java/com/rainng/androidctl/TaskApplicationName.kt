package com.rainng.androidctl

internal data class TaskApplicationName(
    val appName: String?,
    val packageName: String?,
)

internal fun taskApplicationNames(
    applications: List<TaskApplicationName>,
    unknownName: String,
): String {
    if (applications.isEmpty()) return unknownName
    val names = applications.map { it.appName ?: it.packageName ?: unknownName }
    return names.distinct().joinToString(", ")
}
