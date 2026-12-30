# OPTIKKI

Android-Kamera-App (Kotlin + CameraX), die dafür sorgt, dass kein Foto unscharf, zu dunkel oder zu hell wird.
Alle Agenten laufen **offline auf dem Handy**, ohne Internet und ohne Cloud.

OPTIKKI ist ein eigenständiges System und hat nichts mit TACVISOR zu tun.

## Kernfunktion: Jedes Foto scharf

Egal ob das Handy **hochkant oder quer** gehalten wird: Die Agenten sorgen dafür, dass alles im Bild gut zu erkennen ist und nichts verschwommen ist.

1. **Fokus-Agent** (immer an): stellt neu scharf, sobald das Bild weich wird oder die Szene wechselt. Beim Zoomen folgt der Autofokus frei mit; sobald der Zoom ruht, wird nach 0.25 s noch einmal genau scharfgestellt. Tippen setzt den Fokuspunkt.
   Ab Android 13 wird auch das **Live-Bild** geschärft, bei starkem Zoom stärker.
2. Vor dem Auslösen: Fokus fixieren und auf einen ruhigen Moment warten (kein Verwackeln).
3. **Serie**: Es werden immer 3 Bilder gemacht, bei Risiko (Zoom, wenig Licht, Bewegung) 5, bei sehr starkem Zoom 7. Das schärfste wird behalten.
4. **KI-Schärfe**: Das Foto liegt sofort in der Galerie. Danach zeichnet ein neuronales Netz (Real-ESRGAN `realesr-general-x4v3`, 4.9 MB, BSD-3-Clause, in der App) unscharfe Stellen scharf nach und ersetzt das Foto. Schon scharfe Stellen bleiben überwiegend original. Man kann währenddessen weiter fotografieren. Beendet Android die App vorher, holt sie das Schärfen beim nächsten Start nach.
5. **Hoch- und Querformat**: Die App erkennt, wie das Handy gehalten wird, speichert das Foto richtig herum und dreht die Tasten mit.

## Rechte Seite: zwei Modi

| Modus | Was er tut |
|---|---|
| **Licht automatisch** (oben) | Der Licht-Agent erkennt selbst „zu dunkel“ oder „zu hell“ und gleicht aus, damit das Foto weder unter- noch überbelichtet ist. Antippen schaltet auf **Licht aus** (normale Kamera-Belichtung). |
| **Objekte bleiben / weg** (unten) | Öffnet die Auswahl: **Behalten** oder **Entfernen**, dazu einzeln **Menschen**, **Tiere** und **Autos** (alle Fahrzeuge). |

## Weitere Funktionen

| Agent | Was er tut |
|---|---|
| **KI-Zoom** | Bis zum Maximum zoomt die Kamera selbst. Danach vergrössert die KI bis zu 4× weiter und zeichnet den Ausschnitt beim Foto scharf nach. Regler, zwei Finger oder Schnelltasten. |
| **Licht-Agent** | Passt die Belichtung laufend an: je weiter daneben, desto grösser der Schritt. Danach gleicht er das fertige Foto aus (dunkle Personen vor hellem Himmel, zu dunkle oder zu helle Bilder). Rein weisse oder schwarze Stellen lassen sich nicht zurückholen. |

### Objekte ausblenden im Detail (KI-Agent „Leerfegen“)

Unten rechts **Objekte** antippen und **Entfernen** wählen. Dort lassen sich Menschen, Tiere und Autos einzeln behalten; das Mikrofon nimmt Ansagen an.
Ansagen wie „Autos weg, Leute weg“, „Alles weg und Foto“, „Autos wieder da“ oder „Nichts entfernen“ werden verstanden.

Ist etwas ausgewählt, färbt die App live ein, was verschwinden wird (rot Personen, gelb Fahrzeuge), und zeigt „Erkannt: 4× Personen“.
Beim Auslösen:

1. 7 Bilder in ca. 3 Sekunden (Handy ruhig halten, Leute und Autos bewegen sich weiter).
2. **Erkennen**: DeepLab v3 (MediaPipe, 2.8 MB, in der App) markiert in jedem Bild Personen, Fahrzeuge usw. Ganzes Bild plus 3×3 Kacheln, damit auch kleine Personen und Füsse gefunden werden.
3. **Ausrichten** der Bilder gegeneinander (Verwacklung).
4. **Echter Hintergrund**: Für jede Stelle nimmt die App die Bilder, in denen dort nichts war (Median, dabei verschwinden auch übersehene Passanten, und das Rauschen sinkt).
5. **Auffüllen**: Was in allen 7 Bildern verdeckt war (parkendes Auto, jemand bleibt stehen), malt das LaMa-Modell (ONNX Runtime) neu.
6. Danach läuft die **KI-Schärfe** wie gewohnt.

Alles läuft offline. Die Spracherkennung nutzt die Offline-Erkennung des Handys; dafür muss einmal das deutsche Offline-Sprachpaket installiert sein (Einstellungen → Google → Sprache).

**Grenzen (ehrlich):**
- KI-Schärfe und KI-Zoom ergänzen Details, die plausibel aussehen, aber erfunden sein können (kleine Gesichter, Schrift, Kennzeichen). Stark verwackelte Fotos werden besser, aber nicht perfekt.
- Was die ganze Zeit stillsteht und gross ist (parkender Bus, Menschengruppe), muss die KI erfinden. Kleine Flächen sehen gut aus, grosse werden verschmiert.
- Die Masken sind grob (Modell rechnet intern mit 257×257); Schatten und Schuhe bleiben manchmal als kleine Reste.
- Ergebnis im Leerfegen-Modus hat ca. 5 MP (Speicher: 7 Bilder gleichzeitig). Dauer auf einem aktuellen Handy etwa 10–30 Sekunden.
- Die App wird durch das LaMa-Modell ca. 250 MB gross und läuft nur auf 64-Bit-Handys (arm64).

Oben in der App zeigen drei Anzeigen den Zustand der Agenten (grün = gut, gelb = arbeitet, grau = aus). Fokus und KI-Schärfe sind immer an; das Licht lässt sich ein- und ausschalten.

Fotos landen in der Galerie unter `Bilder/OPTIKKI`, mit den Original-EXIF-Daten der Kamera.

## APK bekommen

Jeder Push auf `main` testet und baut die App mit GitHub Actions und legt sie unter **Releases** ab:
`OPTIKKI.apk` auf dem Handy herunterladen und installieren („Installation aus unbekannten Quellen“ erlauben). Android 10 oder neuer.

Das LaMa-Modell (ca. 200 MB) liegt nicht im Code, der GitHub-Build lädt es automatisch herunter.
Lokal: `./gradlew assembleRelease` (ohne LaMa-Modell nutzt die App eine einfache Füllung statt der KI) → `app/build/outputs/apk/release/app-release.apk`.

## Aufbau

```
app/src/main/java/com/optik/app/
  MainActivity.kt        Kamera, Zoom, Bedienung, Aufnahme-Ablauf
  PhotoSaver.kt          Speichern in die Galerie, EXIF übernehmen
  agents/FrameAnalyzer.kt   Live-Messung: Helligkeit, Clipping, Schärfe, Bewegung
  agents/FocusAgent.kt      Automatisches Nachfokussieren
  AiQueue.kt             Fotos, die noch auf die KI warten
  ui/LiveSharpness.kt    Schärfung des Live-Bilds
  agents/ToneAgent.kt       Licht im fertigen Foto ausgleichen
  agents/ExposureAgent.kt   Automatische Belichtungskorrektur
  agents/DetailAgent.kt     KI-Schärfe und KI-Zoom (Real-ESRGAN über ONNX Runtime)
  agents/SharpenAgent.kt    Serienauswahl, Klarheit, Ersatzfilter ohne KI-Modell
  agents/SegmentAgent.kt    KI-Objekterkennung (DeepLab v3 über MediaPipe)
  agents/InpaintAgent.kt    KI-Auffüllen (LaMa über ONNX Runtime, sonst einfache Füllung)
  agents/ObjectRemovalAgent.kt  Leerfegen: Serie ausrichten, echten Hintergrund nehmen, Rest auffüllen
  agents/VoiceAgent.kt      Offline-Sprachbefehl
  removal/RemovalTarget.kt  Was entfernt werden kann
  removal/VoiceCommand.kt   „Autos weg, Leute weg“ verstehen
  ui/OverlayView.kt         Raster, Fokusring, Live-Markierung
```

## Nächste Schritte

- Nacht- und HDR-Modus über CameraX Extensions, automatisch vom Licht-Agenten gewählt.
- Mehrbild-Zusammenführung (mehrere Bilder einer Serie überlagern) gegen Rauschen bei Dunkelheit.
