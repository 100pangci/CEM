package dev.cem.probe

/** Only fixed local test titles can be converted into log labels. */
internal enum class FixtureTitle(val fixture: String, val stage: String) {
    A1("a", "initial"), A2("a", "reload"), B1("b", "initial");

    companion object {
        fun match(title: Any?): FixtureTitle? = when (title) {
            "CEM Phase 0 A1 [2c8a]" -> A1
            "CEM Phase 0 A2 [2c8a]" -> A2
            "CEM Phase 0 B1 [2c8a]" -> B1
            else -> null
        }
    }
}
