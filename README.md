# Optik

Android-Kamera-App (Kotlin + CameraX), die dafür sorgt, dass kein Foto unscharf, zu dunkel oder zu hell wird.
Alle Agenten laufen **offline auf dem Handy**, ohne Internet und ohne Cloud.

Optik ist ein eigenständiges System und hat nichts mit TACVISOR zu tun.

## Kernfunktion: Jedes Foto scharf

Egal ob das Handy **hochkant oder quer** gehalten wird: Die Agenten sorgen dafür, dass alles im Bild gut zu erkennen ist und nichts verschwommen ist.

1. **Fokus-Agent** misst bei jedem Vorschaubild die Schärfe und stellt von selbst neu scharf, sobald das Bild weich wird (Motiv bewegt, Zoom geändert, Szene gewechselt). Tippen setzt den Fokuspunkt.
2. Vor dem Auslösen: Fokus fixieren und auf einen ruhigen Moment warten (kein Verwackeln).
3. **Serie**: Es werden immer 3 Bilder gemacht, bei Risiko (starker Zoom, wenig Licht, Bewegung) 5. Das schärfste wird behalten.
4. **Schärfe-Agent**: adaptives Nachschärfen (weiches Foto stärker) mit Rauschsperre und mehr Klarheit bei Nebel und flauen Bildern.
5. **Hoch- und Querformat**: Die App erkennt, wie das Handy gehalten wird, speichert das Foto richtig herum und dreht die Tasten mit.

## Rechte Seite: zwei Modi

| Modus | Was er tut |
|---|---|
| **Licht automatisch** (oben) | Der Licht-Agent erkennt selbst „zu dunkel“ oder „zu hell“ und gleicht aus, damit das Foto weder unter- noch überbelichtet ist. Antippen schaltet auf **Licht aus** (normale Kamera-Belichtung). |
| **Objekte anzeigen / ausblenden** (unten) | **Anzeigen**: Personen und Autos bleiben im Foto. **Ausblenden**: Personen und alle Fahrzeuge werden aus dem Foto entfernt (z. B. leere Strasse). Lange drücken öffnet die genaue Auswahl und die Sprachsteuerung. |

## Weitere Funktionen

| Agent | Was er tut |
|---|---|
| **Zoom** | Zoom-Regler, Zwei-Finger-Zoom und Schnelltasten (0.5× … 1× 2× 5× 10× MAX). Das Handy wechselt dabei automatisch auf Weitwinkel- oder Tele-Objektiv, soweit vorhanden. |
| **Licht-Agent** | Zu dunkel: hellt schrittweise auf. Zu hell oder ausgefressene Lichter: dunkelt ab. Mit Abklingzeit, damit das Bild nicht „pumpt“. |

### Objekte ausblenden im Detail (KI-Agent „Leerfegen“)

Unten rechts **Objekte** antippen: Personen und Fahrzeuge werden ausgeblendet. Lange drücken öffnet die Auswahl (Personen, Autos, Busse & LKW, Motorräder, Fahrräder, Tiere) und das Mikrofon.
Ansagen wie „Autos weg, Leute weg“, „Alles weg und Foto“, „Autos wieder da“ oder „Nichts entfernen“ werden verstanden.

Ist etwas ausgewählt, färbt die App live ein, was verschwinden wird (rot Personen, gelb Fahrzeuge), und zeigt „Erkannt: 4× Personen“.
Beim Auslösen:

1. 7 Bilder in ca. 3 Sekunden (Handy ruhig halten, Leute und Autos bewegen sich weiter).
2. **Erkennen**: DeepLab v3 (MediaPipe, 2.8 MB, in der App) markiert in jedem Bild Personen, Fahrzeuge usw. Ganzes Bild plus 3×3 Kacheln, damit auch kleine Personen und Füsse gefunden werden.
3. **Ausrichten** der Bilder gegeneinander (Verwacklung).
4. **Echter Hintergrund**: Für jede Stelle nimmt die App die Bilder, in denen dort nichts war (Median, dabei verschwinden auch übersehene Passanten, und das Rauschen sinkt).
5. **Auffüllen**: Was in allen 7 Bildern verdeckt war (parkendes Auto, jemand bleibt stehen), malt das LaMa-Modell (ONNX Runtime) neu.
6. Danach läuft der **Schärfe-Agent** wie gewohnt.

Alles läuft offline. Die Spracherkennung nutzt die Offline-Erkennung des Handys; dafür muss einmal das deutsche Offline-Sprachpaket installiert sein (Einstellungen → Google → Sprache).

**Grenzen (ehrlich):**
- Was die ganze Zeit stillsteht und gross ist (parkender Bus, Menschengruppe), muss die KI erfinden. Kleine Flächen sehen gut aus, grosse werden verschmiert.
- Die Masken sind grob (Modell rechnet intern mit 257×257); Schatten und Schuhe bleiben manchmal als kleine Reste.
- Ergebnis im Leerfegen-Modus hat ca. 5 MP (Speicher: 7 Bilder gleichzeitig). Dauer auf einem aktuellen Handy etwa 10–30 Sekunden.
- Die App wird durch das LaMa-Modell ca. 250 MB gross und läuft nur auf 64-Bit-Handys (arm64).

Oben in der App zeigen drei Anzeigen den Zustand der Agenten (grün = gut, gelb = arbeitet, grau = aus). Antippen schaltet einen Agenten ein oder aus.

Fotos landen in der Galerie unter `Bilder/Optik`, mit den Original-EXIF-Daten der Kamera.

## Neues GitHub-Projekt anlegen

1. Auf GitHub ein neues, leeres Repository anlegen (z. B. `Optik`, ohne README).
2. Den Inhalt dieser ZIP-Datei hochladen (Weboberfläche: „uploading an existing file“, alle Dateien und Ordner hineinziehen, auch den Ordner `.github`) oder per Git:
   ```
   git init && git add . && git commit -m "Optik v0.3.0"
   git branch -M main
   git remote add origin https://github.com/DEIN-NAME/Optik.git
   git push -u origin main
   ```
3. Nach dem Push startet unter **Actions** automatisch der Bau der APK (ca. 5–10 Minuten).

## APK bekommen

Jeder Push und jeder Pull Request baut die APK automatisch mit GitHub Actions
(Reiter **Actions** → letzter Lauf → Artefakt **Optik-APK**). Die ZIP-Datei entpacken und die APK auf dem Handy installieren
(„Installation aus unbekannten Quellen“ erlauben). Android 10 oder neuer.

Das LaMa-Modell (ca. 200 MB) liegt nicht im Code, der GitHub-Build lädt es automatisch herunter.
Lokal: `./gradlew assembleDebug` (ohne LaMa-Modell nutzt die App eine einfache Füllung statt der KI) → `app/build/outputs/apk/debug/app-debug.apk`.

## Aufbau

```
app/src/main/java/com/optik/app/
  MainActivity.kt        Kamera, Zoom, Bedienung, Aufnahme-Ablauf
  PhotoSaver.kt          Speichern in die Galerie, EXIF übernehmen
  agents/FrameAnalyzer.kt   Live-Messung: Helligkeit, Clipping, Schärfe, Bewegung
  agents/FocusAgent.kt      Automatisches Nachfokussieren
  agents/ExposureAgent.kt   Automatische Belichtungskorrektur
  agents/SharpenAgent.kt    Serienauswahl + adaptives Schärfen/Klarheit
  agents/SegmentAgent.kt    KI-Objekterkennung (DeepLab v3 über MediaPipe)
  agents/InpaintAgent.kt    KI-Auffüllen (LaMa über ONNX Runtime, sonst einfache Füllung)
  agents/ObjectRemovalAgent.kt  Leerfegen: Serie ausrichten, echten Hintergrund nehmen, Rest auffüllen
  agents/VoiceAgent.kt      Offline-Sprachbefehl
  removal/RemovalTarget.kt  Was entfernt werden kann
  removal/VoiceCommand.kt   „Autos weg, Leute weg“ verstehen
  ui/OverlayView.kt         Raster, Fokusring, Live-Markierung
```

## Nächste Schritte

- Neuronales Entschärfungs-/Superauflösungs-Modell (TensorFlow Lite) für den Schärfe-Agenten, vor allem für starken Digitalzoom.
- Nacht- und HDR-Modus über CameraX Extensions, automatisch vom Licht-Agenten gewählt.
- Mehrbild-Zusammenführung (mehrere Bilder einer Serie überlagern) gegen Rauschen bei Dunkelheit.
