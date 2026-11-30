# EndEvent

Das End ist gesperrt, bis ein Admin es öffnet. Dann kämpfen alle gemeinsam gegen den Enderdrachen
(4x so viele Leben). Das Drachenei bekommt nur, wer im Umkreis von 10 Blöcken allein ist.

## Befehle
| Befehl | Wirkung |
|---|---|
| `/endevent start [Minuten]` | Countdown mit Bossbar und Ansagen, danach öffnet das End (Admin) |
| `/endevent open` / `close` | End sofort öffnen / sperren (Admin) |
| `/endevent stop` | Countdown abbrechen (Admin) |
| `/endevent join` | Ins offene End teleportieren (alle) |
| `/endevent status` | Zustand und Drachenleben |

## Rechte
`endevent.admin` (OP), `endevent.bypass` (OP, darf das End auch gesperrt betreten), `endevent.join` (alle).

## Hinweise
- Der Drache bekommt sein Leben, sobald er erscheint (Config: `dragon.health-multiplier`).
- Das Drachenei: Linksklick oder Rechtsklick aufs Ei gibt es dir direkt ins Inventar, wenn kein anderer Spieler
  im Umkreis ist (`egg.radius`). Sonst bleibt es liegen. Das Ei springt nie weg und lässt sich nicht verschieben.
- Es gibt kein automatisches Zurücksetzen des Ends. Dafür den Ordner der End-Welt löschen.
