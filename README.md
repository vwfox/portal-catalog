# portal-catalog

Ein Katalog für den App Store des Portals (maho7791/portal, Branch `feature/compact-mode`), der
**außerhalb des Portals** gepflegt und gehostet wird: eigene Anwendungen, eigener Herausgeber,
eigener Signaturschlüssel. Die erste Anwendung ist Habits.

```
apps/<id>/<id>.xmi          Paketbeschreibung im Format des App Stores (app.ecore, AppPackage)
apps/<id>/Containerfile     Image der Anwendung, falls sie einen eigenen Container mitbringt
apps/<id>/build-image.sh    baut es aus einem Commit des Anwendungs-Repositories
catalog.xmi                 Kopf des Katalogs: Name, Kategorien, Namensräume
publisher.pub / .name       öffentlicher Schlüssel und Name des Herausgebers (eingecheckt)
source.pub / .id            öffentlicher Schlüssel und Id der Quelle, die den Index signiert (eingecheckt)
keys/publisher.key          privater Schlüssel des Herausgebers (nie eingecheckt, .gitignore)
keys/source.key             privater Schlüssel der Quelle (nie eingecheckt, .gitignore)
tools/Catalog.java          keygen, keygen-source, build, verify (Java 21+, ohne Abhängigkeiten)
dist/                       Ergebnis von build: das, was gehostet wird
```

## Ablauf

```sh
java tools/Catalog.java keygen vwfox          # einmal; den privaten Schlüssel sicher aufbewahren
java tools/Catalog.java keygen-source vwfox   # einmal; Schlüssel der Quelle, ein anderer als der des Herausgebers
apps/habits/build-image.sh                    # Image aus HEAD von ../habits
podman push ghcr.io/vwfox/habits:0.1.0        # Image dorthin, wo die Portale es ziehen können
CATALOG_URL=https://vwfox.example/catalog/ \
  java tools/Catalog.java build               # Images festlegen, Pakete signieren, Index signieren
java tools/Catalog.java verify
```

`build` ersetzt in jeder Paketbeschreibung `image="image:REF"` durch das Image mit Digest und
signiert erst dann; der App Store nimmt nur Images an, die per Digest festgelegt sind. Ohne Option
wird das Image aus der Registry gezogen und auf deren Digest festgelegt (nur was sich ziehen lässt,
wird signiert). Mit `--local-images` wird es auf die lokale Image-Id festgelegt, für ein Portal
auf demselben Rechner.

`dist/` enthält danach:

| Datei | wofür |
|---|---|
| `catalog/index.xmi` + `.sig` | der Index der Quelle (ADR-0007): Kopf des Katalogs, Liste der Pakete mit SHA-256, Sequenz; signiert mit `keys/source.key` |
| `catalog/packages/<id>-<version>.xmi` + `.sig` | die Pakete, signiert vom Herausgeber |
| `catalog/catalog.xmi` | der Kopf allein, für ein Portal, das die Pakete noch von Hand bekommt |
| `source.xmi` | der Eintrag für `sources.xmi` eines Portals: Ort (`CATALOG_URL`), Schlüssel des Index, Herausgeber, Paket-IDs |
| `trust/publisher.xmi` | der Herausgeber für den Trust Store eines Portals, beschränkt auf die Paket-IDs dieses Katalogs (`scopes`), ohne System-Vertrauen |
| `SHA256SUMS` | Prüfsummen über alles |

Die Sequenz des Index ist bei jedem `build` die aktuelle Zeit in Sekunden (oder `SEQUENCE=n`). Ein
Portal nimmt nie eine niedrigere Sequenz an und auch keinen anderen Inhalt unter derselben; ein
Index darf also nie mit einer älteren Sequenz neu gebaut werden. `EXPIRES_DAYS=n` gibt ihm ein
Ablaufdatum, nach dem das Portal die Quelle als veraltet zeigt (die Pakete bleiben).

## In ein Portal bringen

Der Betreiber des Portals abonniert den Katalog als Quelle (ADR-0007). Im Datenverzeichnis des
App Stores (`/var/lib/portal/apps`):

1. `dist/source.xmi` als `sources.xmi` ablegen, oder ihren `<sources>`-Eintrag in eine vorhandene
   `sources.xmi` übernehmen. Den `indexKey` vorher mit dem Schlüssel vergleichen, den der
   Herausgeber anderswo bekannt gibt: Das Portal nimmt ihn, wie er dort steht.
2. Den Eintrag aus `dist/trust/publisher.xmi` in `trust-operator.xmi` übernehmen. Das ist die
   Entscheidung des Betreibers, diesem Herausgeber für diese Paket-IDs zu trauen; die Quelle selbst
   bringt kein Vertrauen mit. Wem der Betreiber dort traut, der signiert nur Anwendungen, nie
   Systempakete.

3. Den Herausgeber auch dem Host-Agent bekannt machen: denselben Eintrag in `trust-operator.xmi`
   neben dem Trust Store des Agents (`~/.local/share/portal-agent/`). Der Agent glaubt nur seinem
   eigenen Vertrauen, nicht dem des Portals, und startet die Container sonst nicht.

Das Portal ruft die Quelle beim Start und danach alle `refreshMinutes` ab, prüft Index und Pakete
und legt eine Kopie unter `catalog/sources/<id>/` an; installiert wird nur aus dieser Kopie. Ein
Paket, das aus dem Index verschwindet, wird nicht mehr angeboten, bleibt aber für seine
Installationen da. Eine Paket-ID gehört danach dem Herausgeber und der Quelle, über die sie zuerst
kam.

Für ein Portal auf demselben Rechner geht statt `http` auch `kind="directory"` mit dem Pfad zu
`dist/catalog` als `location`.

## Hosten

`dist/` ist eine Sammlung statischer Dateien: GitHub Pages, ein Webserver oder ein Verzeichnis
genügen. Die Signaturen schützen den Inhalt, nicht der Transport. Das Image liegt in einer
Container-Registry (z. B. `ghcr.io`); für ein öffentliches Paket muss es ohne Anmeldung ziehbar
sein, weil der App Store noch keine Zugangsdaten für Registries kennt.

## Habits

Vor der Installation unter **Berechtigungen → Clients** einen Client anlegen (z. B. `habits`) mit
der Rolle **`service-provider`** und das Secret kopieren, das dabei einmal angezeigt wird. Beim
Installieren fragt der App Store nach Client und Secret; Habits holt sich damit ein Token und meldet
seinen Dienst bei der Service-Registry an. Ohne die Rolle lehnt die Registry die Anmeldung ab.
Der Client darf in der Registry jeden Dienst eintragen, nicht nur den von Habits: Ihn anzulegen
ist eine bewusste Entscheidung des Betreibers.

`apps/habits/habits.xmi` beschreibt Habits als Anwendung mit eigenem Container:

- **braucht** einen MQTT-Broker (`messaging`, `type=mqtt`; Mosquitto wird mitinstalliert) und die
  Service-Registry (`registry`, `type=ddsr`), um `habits.HabitTracker@1.0.0` für ddsr-flow
  anzubieten;
- **fragt** den Namen des Haushalts (nur bei der Installation, er ist Teil der Dienstkennung), die
  Zeitzone und den Client für die Service-Registry mit seinem Secret (als Podman-Secret im
  Container unter `/run/secrets/portal/registry-secret`);
- **speichert** Daten und Verlauf im Volume `data` (`/data`).

Das Image (`apps/habits/Containerfile`) baut Server und Seite aus einem Commit von
github.com/vwfox/habits, zusammen mit den DDSR-Paketen aus `../ddsr-flow/vendor`, und läuft als
Benutzer `node`. Auf dem Pi lief Habits bisher im Image `ddsr-flow-runtime` mit eingehängtem
App-Verzeichnis; für den App Store braucht es ein eigenes, per Digest festgelegtes Image.

**Noch offen:** Die Oberfläche von Habits (eigener Server auf Port 8095) ist über das Portal nicht
erreichbar. Ein Anwendungscontainer darf keinen Port veröffentlichen und bekommt keine Route im
Gateway, und die Seite ist kein UI-Modul des Portals. Dafür braucht es entweder Routen für
Anwendungscontainer im Portal oder Habits' Seite als UI-Modul. Bis dahin installiert das Paket
den Server mit seinem DDSR-Dienst.
