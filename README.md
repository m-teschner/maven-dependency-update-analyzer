# Maven Dependency Update Analyzer

Die JavaFX-Anwendung untersucht die `pom.xml` direkt im eingetragenen Projektordner und ihre Maven-Reactor-Module. Sie zeigt direkte Abhängigkeiten, im Maven-Baum beobachtete Versionen und transitive Referenzen mit Herkunftspfaden.

## Installieren und aktualisieren

Das Setup für Windows x64 oder Linux x64 aus dem neuesten stabilen GitHub-Release herunterladen und entpacken. Unter Windows `Installieren.cmd` öffnen. Unter Linux im entpackten Ordner `sh ./mdua.sh install` ausführen. Unter Linux benötigt JavaFX eine grafische Sitzung und GTK ab Version 3.20. [Stabile Releases](https://github.com/m-teschner/maven-dependency-update-analyzer/releases/latest)

GitHub veröffentlicht das gemeinsame Anwendungsarchiv `mdua-<Version>-app.zip` und die Setup-Archive `mdua-setup-windows-x64.zip` und `mdua-setup-linux-x64.zip`. Die Setup-Archive enthalten lesbare Starter und die gemeinsame Installationslogik in `bootstrap.py`. Windows bezieht Python automatisch. Linux verwendet Python 3.10 oder neuer aus dem System und lädt bei Bedarf eine geprüfte Laufzeit mit `curl` oder `wget`. Das Setup lädt die Anwendung von GitHub, Java von Eclipse Adoptium und Maven sowie die Laufzeitbibliotheken von Maven Central. Die Downloads sind öffentlich und werden per SHA-256 geprüft. [Release-Workflow](.github/workflows/release.yml)

In der installierten Anwendung steht unter **Hilfe → Nach Programmupdates suchen** die Updatefunktion bereit. Für den Umstieg eines bestehenden Starts über `mdua.exe` oder `mdua` auf die Skripte einmal das aktuelle Setup bei geschlossenem Analyzer ausführen. Das Setup verwendet den vorhandenen Installationsordner.

## Bauen und starten unter Linux

Du brauchst ein JDK 25, Maven 3.9 und Bash. Setze `JAVA_HOME` auf das installierte JDK. Prüfe mit `mvn -version`, dass Maven Java 25 verwendet. Zum Start der JavaFX-Oberfläche brauchst du außerdem eine grafische Sitzung und GTK ab Version 3.20. [JavaFX-Systemvoraussetzungen](https://openjfx.io/highlights/25/)

Build und Start erfolgen im Projektverzeichnis.

```bash
bash packaging/build-linux.sh
mvn javafx:run
```

Das Skript führt `mvn -B -ntp clean verify` aus und legt das Anwendungs-JAR unter `target/` ab. Beim ersten Build lädt Maven die Bibliotheken und Build-Plugins in den lokalen Cache. Maven-Optionen kannst du an das Skript übergeben, zum Beispiel `bash packaging/build-linux.sh -o` für einen Build mit vorbereitetem Cache.

## Start unter Windows

Für einen Start aus dem Quellcode JDK 25 über `JAVA_HOME` und Maven 3.9 verwenden.

```powershell
mvn javafx:run
```

## Projekt analysieren

1. Den Ordner auswählen, in dem die gewünschte `pom.xml` liegt. Unter **Maven-Kontext** lassen sich Benutzer-Settings, Profile und der Offline-Modus einstellen. Mit `!profil` lässt sich ein Profil deaktivieren.
2. **Analysieren** führt das Goal `mvn dependency:tree -Dverbose=true` mit dem fest gepinnten Maven Dependency Plugin 3.11.0 aus. Im Online-Modus setzt die Anwendung `-U`, damit Maven auf aktualisierte Snapshots und zuvor nicht gefundene Releases prüft. Maven wertet die ausgewählte POM und ihre aktiven Reactor-Module im Projektordner aus. Unabhängige POMs in Unterordnern gehören nur dann zur Analyse, wenn Maven sie als Module einbindet.
3. Die Spalte **Neuere Versionen** zeigt für jede direkte Abhängigkeit, ob Maven Central eine neuere Version für die gewählten Release-Typen führt. Die Anwendung lädt die Versionslisten im Hintergrund und zeigt rechts oben bis zu drei ältere Versionen, die Ist-Version und die passenden neueren Versionen. Ein fehlgeschlagener Abruf erscheint als **Unbekannt**. Im Offline-Modus zeigt die Tabelle die zuletzt erfolgreich abgerufenen Versionen samt Abrufzeitpunkt. Fehlt ein gespeicherter Stand, bleibt nur die Ist-Version sichtbar.
4. Rechts unten zeigt **Abhängigkeiten** zunächst den Zweig der links ausgewählten Bibliothek. Ein Klick auf eine andere Version in **Verfügbare Versionen** priorisiert deren Auflösung im gewählten Modul. Die Tabellen teilen laufende und bereits erfolgreich abgeschlossene Auflösungen der aktuellen Projektanalyse. **Herkunft und Pfade** zeigt die von Maven gemeldeten Konflikt- und Managementinformationen. Bei Konflikten und Duplikaten weist der aufgelöste Pfad den Übergang zur von Maven gewählten Version aus. Ausgeschlossene oder optionale Deklarationen können im Maven-Baum fehlen.
5. Ein erneuter Klick auf **Analysieren** ruft die Versionslisten im Online-Modus erneut ab. Erfolgreich geladene Listen werden unter `~/.mdua/central-versions/` gespeichert und stehen für spätere Offline-Analysen zur Verfügung. Fehler zur ausgewählten Versionsliste stehen direkt unter der Tabelle. Diagnosen zum Maven-Aufruf stehen unter **Diagnosen**.

Unter **Hintergrundprozesse** siehst du laufende und wartende Aufgaben sowie die letzten 60 beendeten Aufgaben der aktuellen Sitzung. Die Zahl am Tab zeigt, wie viele Aufgaben laufen oder warten. Bei der Projektanalyse erscheint der aktuelle Schritt, bei der Versionssuche der Fortschritt über alle Artefakte.

## Bibliotheksversion setzen

Wähle eine direkte Abhängigkeit und öffne **Version setzen …**. Die markierte Katalogversion ist die Vorgabe im Dialog. Du kannst jede konkrete Version eingeben, auch eine ältere oder eine aus einem privaten Repository.

- **Nur diese POM** bearbeitet die ausgewählte POM. Kindmodule können die Änderung erben.
- **Alle Vorkommen im aktiven Reactor** vereinheitlicht die direkten Vorkommen. Die Vorschau zeigt zentrale Parent-Vorgaben und entfallende Kind-Einträge.

**Vorschau anzeigen** prüft die Maven-Modelle in einer temporären Kopie. Die Vorschau enthält wirksame Versionen je Modul, XML-Diffs der zu schreibenden Dateien und, soweit auflösbar, Änderungen an transitiven Bibliotheksversionen. **Übernehmen** speichert den bestätigten Plan und startet die Analyse neu. Bei inzwischen bearbeiteten Eingabedateien ist eine neue Vorschau erforderlich. [Konzept und Oberflächenentwürfe](docs/konzepte/KONZEPT_Bibliotheksversionen_setzen.md)

Steht die Version in einem Maven-Property, zeigt der XML-Diff die Änderung am Property-Wert. Der Versionsausdruck wie `${bibliothek.version}` bleibt erhalten.

Die installierte Anwendung verwendet das mitgelieferte Maven 3. Beim Start aus dem Quellcode oder dem portablen App-Image sucht sie eine vorhandene Maven-3-Installation über `maven.home`, `MAVEN_HOME`, `M2_HOME` oder `PATH`. Im Offline-Modus müssen das Dependency Plugin und die benötigten Artefakte im lokalen Maven-Repository liegen. Maven darf seinen Repository-Cache ergänzen. Die Baumdatei liegt in einem temporären Ordner und die Projektdateien bleiben unverändert.

### Offline-Cache für transitive Referenzen

Nach einer vollständigen Offline-Analyse speichert die Anwendung den Maven-Baum der Ist-Version unter `~/.mdua/offline-trees/`. Beim nächsten Offline-Lauf kann sie daraus die transitiven Referenzen samt Herkunftspfaden rekonstruieren. Der Analysestatus zeigt bei einem Cache-Treffer den Zeitpunkt des gespeicherten Maven-Laufs.

Die Anwendung prüft die Projektmodelle bei jedem Lauf. Für den Repository-Abgleich speichert sie die Dateifingerabdrücke der beim Maven-Lauf tatsächlich nachgeschlagenen POMs, Artefakte, Metadaten und Herkunftsdateien. Auch fehlende Kandidaten werden erfasst, etwa noch nicht vorhandene Metadaten eines Versionsbereichs. Änderungen an diesen Eingaben, an der Profilaktivierung oder an den Maven-Settings führen zu einer neuen Auflösung. Änderungen an unbeteiligten Repository-Dateien beeinflussen den Snapshot nicht. Bei unvollständigen oder nicht überprüfbaren Eingaben verwendet die Anwendung die reguläre Offline-Auflösung. Online führt **Analysieren** weiterhin einen neuen Maven-Lauf mit `-U` aus.

### Schwachstellen direkter und transitiver Bibliotheken

Nach **Analysieren** prüft der Tab **Schwachstellen** die von Maven ausgewählten Bibliotheksversionen in allen analysierten Modulen. Er zeigt CVE- und Advisory-IDs, CVSS und dokumentierte Fix-Versionen, soweit die Quelle diese liefert. Die Treffer sind nach Modul, Maven-Scope und direkter oder transitiver Einbindung filterbar. Der ausgewählte Treffer zeigt die entsprechenden Maven-Pfade und einen Link zum Advisory.

Im Tab **Direkte Abhängigkeiten** markieren alle drei Tabellen bekannte eigene CVEs rot und nachgewiesene CVEs in tiefer liegenden Bibliotheken orange. Ein eigener Treffer hat Vorrang. Orange folgt dem aufgelösten Maven-Pfad des jeweiligen Moduls. **Verfügbare Versionen** prüft die sichtbaren Alternativen mitsamt ihren im Modul aufgelösten transitiven Abhängigkeiten im Hintergrund. Nach Auswahl einer Alternative verwendet **Abhängigkeiten** die CVE-Treffer des neu ermittelten Zweigs.

Die Anwendung lädt bei laufender Anwendung einmal pro Kalendertag den OSV-Maven-Export nach `~/.mdua/osv-maven.zip`. Der Abruf läuft unabhängig vom Maven-Offline-Modus. Ein gemeinsamer Paketindex beschleunigt den lokalen Abgleich. Bei einem Downloadfehler bleibt der letzte gespeicherte Stand verfügbar. Ein neuer OSV-Datenstand aktualisiert die CVE-Prüfung der bereits aufgelösten Alternativen. [OSV-Maven-Export](https://storage.googleapis.com/osv-vulnerabilities/Maven/all.zip)

In der Vorschau **Bibliotheksversion setzen** markiert die Anwendung betroffene Vorher- und Nachher-Versionen sowie transitive Bibliotheken. **Schwachstellen** listet die Treffer mit den jeweils betroffenen Bibliotheken und Versionen auf.

Teilprüfungen, fehlende Prüfdaten und Cache-Ergebnisse sind im Status ausgewiesen. Die Zuordnung bezieht sich auf den Maven-Baum und die bekannten Advisories der verwendeten Quelle. Die Laufzeiterreichbarkeit von verwundbarem Code wird dabei nicht untersucht. [OSV-Datenquellen](https://google.github.io/osv.dev/data/)

### Lokales Maven-Repository

Unter **Maven-Kontext → Lokales Repository** kann für die laufende Anwendung ein vorhandener Repository-Ordner gewählt werden. Leerlassen aktiviert die automatische Erkennung. Nach der Analyse zeigt die Anwendung den wirksamen Pfad.

Ein gewählter Ordner hat Vorrang. Danach gelten die JVM-Eigenschaft `maven.repo.local`, das Element `<localRepository>` aus den wirksamen Maven-Settings und schließlich `${user.home}/.m2/repository`. Maven führt Benutzer- und globale Settings zusammen. Die Anwendung findet globale Settings über die bekannte Maven-Installation oder den Maven-Starter im `PATH`. Dauerhafte Einstellungen können in der Benutzerdatei `~/.m2/settings.xml` hinterlegt werden. [Maven Settings Reference](https://maven.apache.org/settings.html#simple-values)

Ein projektseitiges `-Dmaven.repo.local` in `.mvn/maven.config` wird als nicht unterstützte Option gemeldet. Der gewünschte Ordner kann dafür im Maven-Kontext explizit gewählt werden. Für Offline-Läufe müssen die benötigten POMs und Metadaten bereits im Cache vorhanden sein. Maven kann fehlende Dateien im Online-Modus nachladen.

Offline kann das mitgelieferte Maven auch vorhandene Releases verwenden, die Maven Resolver 2 mit seiner URL-gebundenen Repository-ID gespeichert hat. Dafür müssen Repository-ID und URL mit dem wirksamen Maven-Kontext übereinstimmen.

## Optionales Windows-Paket lokal bauen

In einer Windows-x64-Umgebung mit JDK 25 und Maven 3.9.15 aus dem Projektverzeichnis ausführen.

```powershell
.\packaging\build-windows.ps1 -WithDesktopTests
```

Das Skript erstellt unter `target/windows` das portable App-Image, das ZIP und dessen SHA-256-Datei. Der Desktop-Test benötigt eine grafische Sitzung. Maven- und JavaFX-Abhängigkeiten werden in festgelegten Versionen gebaut. Drittanbieterhinweise und das Abhängigkeitsinventar liegen im Paket unter `app`.

Zum Start das lokal gebaute Windows-x64-ZIP vollständig entpacken und `MavenDependencyUpdateAnalyzer.exe` im entpackten Ordner öffnen. Die Java-Laufzeit und die Anwendungsbibliotheken liegen im selben Paket. Beim Verschieben den ganzen Ordner mitnehmen.

## GitHub-Release veröffentlichen

`pwsh -File scripts/veroeffentliche-version.ps1` zeigt die geplante Version, den Tag und den nächsten Snapshot. Mit `-Publish` macht das Skript aus `0.1.2-SNAPSHOT` die Release-Version `0.1.2`, erstellt den Release-Commit und pusht den Standardbranch samt Tag `v0.1.2` atomar zu GitHub. Sobald der Push gelingt, schreibt es `0.1.3-SNAPSHOT` lokal in die POM. Diese Änderung bleibt uncommittet. [Release-Workflow](.github/workflows/release.yml)

Der lokale Standardbranch muss den GitHub-Stand enthalten und kann eigene Commits voraus sein. Als einzige uncommittete Änderung ist die Projektversion in der POM zulässig. Lehnt GitHub den Push ab, bleiben der vorbereitete Release-Commit und der Tag lokal zur Prüfung erhalten.

## Diagnose und Grenzen

- Die angezeigten Referenzen umfassen die Vorkommen in der ausgewerteten Maven-Baumausgabe. Maven-Warnungen zu einer auswertbaren Ausgabe führen zu einem Teilstand.
- Maven 3.9 bildet den Modellkontext. Optionen der `.mvn/maven.config` außerhalb des unterstützten Umfangs und Maven-4-Modelle werden gemeldet.
- Für technische Fehler beim Start aus dem Quellcode schreibt die Anwendung knappe Meldungen nach Standardfehler. Repository- und Transferlogs bleiben standardmäßig deaktiviert.
- Der Offline-Integrationstest für den echten Maven-Aufruf kann mit `mvn -B -ntp '-Dtest=MavenTreeCommandTest' '-Dmdua.tree.test.repository=C:/Pfad/zum/Test-Repository' test` aktiviert werden. Das beschreibbare, isolierte Test-Repository muss das Dependency Plugin 3.11.0 samt Abhängigkeiten enthalten. Der Test legt dort seine Fixture-POMs ab.
- Der Produktions-Benchmark läuft mit `mvn -B -ntp -o '-Dtest=ProductionAnalysisPerformanceTest' '-Dmdua.analysis.benchmark.repository=C:/Pfad/zum/Quell-Repository' test`. Das Quell-Repository muss das Dependency Plugin 3.11.0 samt Abhängigkeiten enthalten. Der Test baut einen Reactor mit sechs Modulen, einer BOM und 30 Bibliotheken und befüllt pro Messpaar einen leeren Cache aus lokalen Datei-Repositories. Er gibt Zeiten für den Maven-Modellaufbau, den separaten `dependency:tree`-Aufruf einschließlich Auswertung seiner Ausgabe, den Graphaufbau und den gesamten Analyselauf aus.

## Lizenz

Der eigene Projektcode steht unter der [MIT-Lizenz](LICENSE). Für Drittanbieter-Komponenten gelten ihre jeweiligen Lizenzen.
