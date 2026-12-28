package com.optik.app.removal

/**
 * What the object-removal agent can make disappear.
 * [classes] are label indices of the on-device DeepLab v3 model (Pascal VOC, 21 labels).
 * VOC has no separate "truck" label: lorries and vans are recognised as car or bus.
 */
enum class RemovalTarget(val label: String, val classes: IntArray) {
    PERSONEN("Personen", intArrayOf(15)),
    AUTOS("Autos", intArrayOf(7)),
    BUSSE("Busse & LKW", intArrayOf(6)),
    MOTORRAEDER("Motorräder", intArrayOf(14)),
    FAHRRAEDER("Fahrräder", intArrayOf(2)),
    ZUEGE("Bahn", intArrayOf(19)),
    TIERE("Tiere", intArrayOf(3, 8, 10, 12, 13, 17)); // bird, cat, cow, dog, horse, sheep

    companion object {
        /** Everything that drives or rolls. */
        val FAHRZEUGE = setOf(AUTOS, BUSSE, MOTORRAEDER, FAHRRAEDER, ZUEGE)

        /** 256-entry lookup: VOC label -> true if it belongs to one of [targets]. */
        fun lookup(targets: Set<RemovalTarget>): BooleanArray {
            val t = BooleanArray(256)
            for (x in targets) for (c in x.classes) t[c] = true
            return t
        }

        /** Reverse lookup used to count what the camera sees. */
        fun forClass(c: Int): RemovalTarget? = entries.firstOrNull { c in it.classes }
    }
}

/** The three switches on the screen: each stays in the photo or is removed from it. */
enum class ObjectGroup(val label: String, val targets: Set<RemovalTarget>) {
    MENSCHEN("Menschen", setOf(RemovalTarget.PERSONEN)),
    TIERE("Tiere", setOf(RemovalTarget.TIERE)),
    AUTOS("Autos", RemovalTarget.FAHRZEUGE);

    fun isIn(chosen: Set<RemovalTarget>) = targets.any { it in chosen }
}
