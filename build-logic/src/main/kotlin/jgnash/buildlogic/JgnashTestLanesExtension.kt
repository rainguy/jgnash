package jgnash.buildlogic

open class JgnashTestLanesExtension {
    internal val assignments: MutableMap<String, MutableSet<String>> = linkedMapOf(
        "integrationTest" to linkedSetOf(),
        "migrationTest" to linkedSetOf(),
        "uiTest" to linkedSetOf(),
        "compatibilityTest" to linkedSetOf()
    )

    fun integrationTest(vararg classNames: String) = assign("integrationTest", *classNames)

    fun migrationTest(vararg classNames: String) = assign("migrationTest", *classNames)

    fun uiTest(vararg classNames: String) = assign("uiTest", *classNames)

    fun compatibilityTest(vararg classNames: String) = assign("compatibilityTest", *classNames)

    fun assign(lane: String, vararg classNames: String) {
        val laneClasses = assignments[lane]
            ?: throw IllegalArgumentException("Unknown test lane '$lane'. Expected one of ${assignments.keys}.")
        classNames.forEach { className ->
            require(className.isNotBlank()) { "Test class names must not be blank." }
            laneClasses.add(className)
        }
    }

    internal fun snapshot(): Map<String, Set<String>> =
        assignments.mapValues { (_, classes) -> classes.toSet() }
}
