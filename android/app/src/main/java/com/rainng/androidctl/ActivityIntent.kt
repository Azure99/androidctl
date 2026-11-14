package com.rainng.androidctl

import android.content.ComponentName
import android.content.Intent
import androidx.core.net.toUri
import org.json.JSONObject

internal data class ActivityIntent(
    val action: String?,
    val data: String?,
    val mimeType: String?,
    val categories: List<String>,
    val component: String?,
    val packageName: String?,
    val grantRead: Boolean,
) {
    fun build(intent: Intent = Intent(action)): Intent =
        intent.apply {
            setDataAndType(this@ActivityIntent.data?.toUri(), mimeType)
            this@ActivityIntent.categories.forEach(::addCategory)
            setComponent(this@ActivityIntent.component?.let(ComponentName::unflattenFromString))
            setPackage(packageName)
            if (grantRead) addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    companion object {
        private val fields = setOf("action", "data", "mimeType", "categories", "component", "package", "grantReadUriPermission")
        private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)*")

        fun request(args: JSONObject): ActivityIntent? {
            activityMoveExisting(args)
            val value = requestFields(args) ?: return null
            val fromUrl = args.has("url")
            val action = if (fromUrl) Intent.ACTION_VIEW else text(value, "action")
            val data =
                if (fromUrl) {
                    args.opt("url") as? String ?: throw Rejected("arguments", "URL must be a string", argument = "url")
                } else {
                    text(value, "data")
                }
            val type = text(value, "mimeType")
            val component = text(value, "component")
            val packageName = text(value, "package")
            validateAddress(component, packageName)
            val categories = categories(value)
            if (value.has("grantReadUriPermission") && value.opt("grantReadUriPermission") !is Boolean) {
                throw Rejected("arguments", "grantReadUriPermission must be a boolean")
            }
            return ActivityIntent(
                action,
                data,
                type,
                if (fromUrl) listOf(Intent.CATEGORY_BROWSABLE) + categories else categories,
                component,
                packageName,
                value.optBoolean("grantReadUriPermission"),
            )
        }

        private fun requestFields(args: JSONObject): JSONObject? {
            val forms = listOf("package", "url", "intent").filter(args::has)
            if (forms.isEmpty() || ("package" in forms && forms.size != 1)) {
                throw Rejected("arguments", "Use a launcher package alone, URL or typed intent")
            }
            if (!args.has("intent")) return if (args.has("url")) JSONObject() else null
            val value = args.optJSONObject("intent") ?: throw Rejected("arguments", "Intent must be an activity object")
            if (value.length() == 0 || value.keys().asSequence().any { it !in fields }) {
                throw Rejected("arguments", "Intent must contain supported activity fields")
            }
            if (args.has("url") && (value.has("action") || value.has("data"))) {
                throw Rejected("arguments", "URL supplies VIEW data; use typed data with an explicit action")
            }

            return value
        }

        private fun text(
            value: JSONObject,
            field: String,
        ): String? {
            if (!value.has(field)) return null
            return (value.opt(field) as? String)?.takeIf(String::isNotEmpty)
                ?: throw Rejected("arguments", "Intent $field must be a nonempty string")
        }

        private fun categories(value: JSONObject): List<String> {
            val categories =
                array(value, "categories").map {
                    it as? String
                        ?: throw Rejected("arguments", "Intent categories must be strings")
                }
            if (categories.any(String::isEmpty)) throw Rejected("arguments", "Intent categories must be nonempty strings")
            return categories
        }

        private fun validateAddress(
            component: String?,
            packageName: String?,
        ) {
            if (packageName != null &&
                !packageName.matches(packagePattern)
            ) {
                throw Rejected("arguments", "Intent package must be a valid package name")
            }
            if (component == null) return
            val parts = component.split('/')
            if (parts.size != 2 || !parts[0].matches(packagePattern) || parts[1].isEmpty()) {
                throw Rejected("arguments", "Intent component must be PACKAGE/ACTIVITY")
            }
            if (packageName != null && parts[0] != packageName) {
                throw Rejected("arguments", "Intent component must belong to the restricted package")
            }
        }

        private fun array(
            value: JSONObject,
            field: String,
        ): List<Any> {
            if (!value.has(field)) return emptyList()
            val items = value.optJSONArray(field) ?: throw Rejected("arguments", "Intent $field must be an array")
            return (0 until items.length()).map(items::get)
        }
    }
}

private const val ACTIVITY_PREVIEW_CODE_POINTS = 256

internal fun activityText(value: String): String {
    val end = value.offsetByCodePoints(0, minOf(ACTIVITY_PREVIEW_CODE_POINTS, value.codePointCount(0, value.length)))
    return if (end == value.length) value else value.substring(0, end) + "... (${value.length - end} UTF-16 units omitted)"
}

internal fun activityProblem(error: Throwable): JSONObject =
    problem(error).apply {
        val original = getString("message")
        put("message", activityText(original))
        if (getString("message") != original) put("diagnosticTruncated", true)
    }
