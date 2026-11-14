internal fun protectedWindows(
    observation: JSONObject,
    connection: Int,
): Set<Pair<Int, Int>> =
    if (observation.optInt("connection", -1) != connection) {
        emptySet()
    } else {
        observation
            .optJSONArray("windows")
            ?.objects()
            .orEmpty()
            .filter { it.getJSONObject("content").text("state") == "protected" }
            .map { it.getInt("displayId") to it.getInt("id") }
            .toSet()
    }

internal fun requireExternalRoot(
    rootPackage: CharSequence?,
    ownPackage: String,
) {
    if (rootPackage.isNullOrEmpty()) throw Rejected("sourceUnknown", "Current window root package is unavailable")
    if (rootPackage.toString() == ownPackage) throw Rejected("protected", "AndroidCtl management UI content is protected")
}
