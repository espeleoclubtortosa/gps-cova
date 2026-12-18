# GPS Cova

App Android (APK) per estimar la posició dins la cova amb els sensors del mòbil
i la poligonal de Survex. Independent de la Vallina App: sense comptes, sense
Supabase, sense correus.

- **GPS:** posició aproximada dins la cova (passes + rumb + poligonal, filtre de
  partícules), llocs coneguts per confirmar, ruta fins a un destí, pous, gatejar
  i avisos amb vibració i so amb la pantalla apagada.
- **Proves:** grava tots els sensors en un `.csv.gz` que es pot enviar des de l'app.

Les **dades de la cova van dins l'app** (`app/src/main/assets/www/dades/`):
poligonal del Sistema Vallina, topos en tessel·les i `topo.json` amb la
transformació afí poligonal → píxel de cada topo.

## Enllaç de descàrrega per compartir
https://github.com/espeleoclubtortosa/gps-cova/releases/latest/download/gps-cova.apk

Sempre baixa la darrera versió. Funciona perquè el repositori és públic (fase de
proves). Qui tingui l'APK té també la poligonal i les topos.

## Com es compila
Cada push a `main` compila l'APK a GitHub Actions i el publica a **Releases**
(`gps-cova-N.apk`). No cal res instal·lat a l'ordinador.

Secrets necessaris (Settings › Secrets and variables › Actions):
- `KEYSTORE_PASS`: contrasenya de la clau (la tria el coordinador, al gestor de contrasenyes).
- `KEYSTORE_B64`: clau de signatura en base64 (surt del workflow «Generar clau (un sol cop)»).

**No regeneris mai la clau:** si canvia, les actualitzacions no s'instal·len
a sobre i cal desinstal·lar l'app (es perden les gravacions).

## Estructura
- `app/src/main/java/.../RecService.java`: servei en primer pla que grava.
- `app/src/main/java/.../Bridge.java`: funcions que crida la pàgina (`GPS.xxx()`).
- `app/src/main/assets/www/index.html`: la interfície (HTML/JS). Aquí hi anirà el motor de posicionament.

## Format de la gravació
Una línia per mostra, `codi,t_ms,valors…` (t = ms des de l'inici):
`A` acceleròmetre · `G` giroscopi · `M` magnetòmetre · `R` orientació amb brúixola ·
`Q` orientació només giroscopi · `P` pressió (hPa) · `S` passa · `C` comptador de passes ·
`B` bateria · `W` hora real · `H` rumb continu a cada passa · `E` estimació del GPS ·
`K` marques (`start`, `mark`, `gap`, `screen_off`, `axis`, `buzz`, `end`…).
Les línies `#` són la capçalera (mòbil, sensors, lloc d'inici).
