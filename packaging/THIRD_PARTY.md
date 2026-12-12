# Drittanbieter-Komponenten

## Linux – Build aus dem Quellcode

`bash packaging/build-linux.sh` verwendet das lokal installierte JDK 25 und Maven 3.9. Der Build erzeugt das Anwendungs-JAR unter `target/` ohne gebündelte Java-Laufzeit oder Drittanbieter-JARs. Maven lädt die in der `pom.xml` deklarierten Bibliotheken und ihre transitiven Abhängigkeiten in das lokale Maven-Repository. Für JavaFX wählt Maven die zur Plattform passende Variante, etwa `linux` für x86-64 oder `linux-aarch64` für ARM64.

Beim Start mit `mvn javafx:run` verwendet die Anwendung diese lokal aufgelösten Bibliotheken. JavaFX bezieht GTK ab Version 3.20 aus der Linux-Umgebung. [JavaFX-Systemvoraussetzungen](https://openjfx.io/highlights/25/)

## Windows – portables App-Image

Das Windows-Paket enthält eine aus dem Build-JDK erzeugte Java-Laufzeit. Hinweise dazu liegen im Verzeichnis `runtime/legal`.

Die Maven-Laufzeitbibliotheken liegen als separate JAR-Dateien unter `app/lib`. Die aufgelösten Artefakte und Versionen stehen in `app/DEPENDENCIES.txt`. Die originalen Lizenz- und Hinweisdateien der JARs bleiben darin erhalten.

## Lizenzen und Datenquellen für beide Plattformen

Die Release-Archive enthalten die Liste der benötigten Downloads. Bei der Installation werden die Java-Lizenzhinweise unter `runtime/legal` und die Maven-Lizenzhinweise unter `maven` aus den jeweiligen Originaldistributionen übernommen. Automatisch bezogenes Python liegt mit den Lizenzhinweisen seiner Distribution unter `bootstrap-runtime`. [Python-Lizenz](https://docs.python.org/3/license.html) · [Python Build Standalone](https://docs.astral.sh/python-build-standalone/)

- JavaFX 25.0.5 steht unter GPLv2 mit Classpath Exception. [OpenJFX 25](https://openjfx.io/highlights/25/) · [OpenJFX-Quellen und Lizenz](https://github.com/openjdk/jfx25u)
- Maven 3.9.15 und Maven Resolver 1.9.27 stehen unter Apache License 2.0. [Maven-3.9.15-Quellstand](https://maven.apache.org/docs/3.9.15/release-notes.html) · [Resolver-1.9.27-Quellstand](https://github.com/apache/maven-resolver/tree/maven-resolver-1.9.27)
- Jackson und CVSS Calculator stehen unter Apache License 2.0. Jackson liest das OSV-JSON. CVSS Calculator ermittelt Basiswerte aus veröffentlichten CVSS-Vektoren. [Jackson](https://github.com/FasterXML/jackson-databind) · [CVSS Calculator](https://github.com/stevespringett/cvss-calculator)
- Die Anwendung bezieht Advisory-Daten aus dem OSV-Maven-Export. Die Lizenz hängt von der jeweiligen OSV-Datenquelle ab. [OSV-Datenquellen und Lizenzen](https://google.github.io/osv.dev/data/)
