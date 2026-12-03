package neth.iecal.curbox.data.models

/**
 * A daily limit for one kind of app from Curbox Admin: the apps in [p] ("games",
 * "social", ...) share [m] minutes a day together. [c] names the kind.
 */
data class AdminCategoryLimit(
    val c: String = "",
    val m: Int = 0,
    val p: List<String> = emptyList()
)
