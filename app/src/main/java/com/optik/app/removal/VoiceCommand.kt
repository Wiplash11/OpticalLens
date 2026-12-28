package com.optik.app.removal

import java.util.Locale

/**
 * Turns a spoken German sentence into an action, fully offline (plain keyword matching).
 *
 *  "Autos weg, Leute weg"        -> add AUTOS + PERSONEN
 *  "Alles weg" / "leerfegen"      -> everything
 *  "Fahrzeuge weg" / "Verkehr weg"-> all vehicles
 *  "Autos wieder da" / "behalten" -> take AUTOS out of the removal list
 *  "Nichts entfernen" / "Stopp"   -> clear the list
 *  "... und Foto" / "Auslösen"    -> also take the picture
 */
object VoiceCommand {

    data class Result(
        val add: Set<RemovalTarget>,
        val remove: Set<RemovalTarget>,
        val clear: Boolean,
        val takePhoto: Boolean,
    ) {
        val understood get() = add.isNotEmpty() || remove.isNotEmpty() || clear || takePhoto
    }

    private val words: List<Pair<Regex, Set<RemovalTarget>>> = listOf(
        rx("leute|personen?|menschen|passanten|fußgänger|fussgänger|touristen|leuten|männer|frauen|kinder|jogger|radfahrer")
            to setOf(RemovalTarget.PERSONEN),
        rx("autos?|pkws?|wagen|taxis?|parkende") to setOf(RemovalTarget.AUTOS),
        rx("bus|busse|lkws?|laster|lastwagen|transporter") to setOf(RemovalTarget.BUSSE),
        rx("motorrad|motorräder|roller|mofas?|vespas?") to setOf(RemovalTarget.MOTORRAEDER),
        rx("fahrrad|fahrräder|räder|bikes?|radfahrer") to setOf(RemovalTarget.FAHRRAEDER),
        rx("bahn|bahnen|straßenbahn|tram|zug|züge") to setOf(RemovalTarget.ZUEGE),
        rx("tiere?|hunde?|katzen?|tauben?|vögel|vogel|pferde?") to setOf(RemovalTarget.TIERE),
        rx("fahrzeuge?|verkehr") to RemovalTarget.FAHRZEUGE,
        rx("alles|alle|leerfegen|leergefegt|leer") to RemovalTarget.entries.toSet(),
    )

    private fun rx(alts: String) = Regex("(?<![\\p{L}])($alts)(?![\\p{L}])")

    private val keepWords = rx("wieder|zurück|behalten|lassen|bleiben|drin|da lassen")
    private val clearWords = rx("nichts|stopp|stop|abbrechen|aus|zurücksetzen")
    private val photoWords = rx("foto|bild|auslösen|aufnehmen|knipsen|cheese|los")

    fun parse(spoken: String): Result {
        val text = spoken.lowercase(Locale.GERMAN)
        val add = mutableSetOf<RemovalTarget>()
        val remove = mutableSetOf<RemovalTarget>()
        // Split into clauses so "Autos weg, Leute wieder da" is understood per part.
        for (clause in text.split(Regex("[,.;!?]| und | aber | dann "))) {
            val found = words.filter { it.first.containsMatchIn(clause) }.flatMap { it.second }.toSet()
            if (found.isEmpty()) continue
            if (keepWords.containsMatchIn(clause)) remove += found else add += found
        }
        add -= remove
        val clear = add.isEmpty() && remove.isEmpty() && clearWords.containsMatchIn(text)
        return Result(add, remove, clear, photoWords.containsMatchIn(text))
    }
}
