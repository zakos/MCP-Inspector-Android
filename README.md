# MCP Inspector (Android)

Natív Android alkalmazás **MCP (Model Context Protocol) szerverek** teszteléséhez
és felfedezéséhez — az `npx @modelcontextprotocol/inspector` mobil megfelelője.

## Mi ez?

Az MCP egy nyílt protokoll, amivel AI-alkalmazások (pl. Claude) különféle
eszközöket ("tool"-okat) érhetnek el egy szerveren keresztül. Ez az app
lehetővé teszi, hogy bármilyen MCP szerverhez telefonról/tabletről
kapcsolódj, megnézd, milyen tool-okat kínál, és ezeket ki is próbáld —
mindezt anélkül, hogy kódot kellene írnod vagy terminált kellene nyitnod.

Kifejezetten fejlesztőknek és MCP szerver-üzemeltetőknek hasznos: gyors
ellenőrzés, hogy a szerver helyesen válaszol-e, milyen sémával várja a
paramétereket, és pontosan mi megy át a hálón — a nyers protokollüzenetek
szintjén.

## Funkciók

- **Szerverprofilok** mentése: név, URL, tetszőleges HTTP fejléc
  (Bearer token, API kulcs, cookie, stb. — kényelmi gomb a Bearer tokenhez)
- **Kapcsolódás** egy MCP Streamable HTTP szerverhez, a szerver
  képességeinek (`capabilities`) megjelenítése
- **Tool-lista** lekérése és böngészése (`tools/list`)
- **Séma-vezérelt űrlap**: a tool `inputSchema`-ja alapján automatikusan
  generált beviteli mezők (szöveg, legördülő enum, szám, kapcsoló, illetve
  nyers JSON mező összetettebb paraméterekhez)
- **Tool meghívása** (`tools/call`) és a válasz megtekintése formázott
  vagy nyers JSON nézetben, másolással
- **Napló**: minden kérés és válasz (fejlécekkel, body-val együtt)
  időrendben visszanézhető, érzékeny fejlékek (pl. `Authorization`)
  maszkolva jelennek meg

## Képernyők

1. **Szerverlista** — mentett profilok, hozzáadás/szerkesztés/törlés
2. **Szerver részletei** — kapcsolódás, capabilities, tool-lista
3. **Tool képernyő** — leírás, generált űrlap, hívás, válaszpanel
4. **Napló** — nyers kérés/válasz előzmények

## Technológia

| Réteg | Választás |
|---|---|
| Nyelv | Kotlin |
| UI | Jetpack Compose + Material 3 |
| HTTP | Ktor client (CIO engine) |
| JSON | kotlinx.serialization |
| Tárolás | Jetpack DataStore |
| MCP protokoll | kézzel implementált JSON-RPC 2.0 over Streamable HTTP |

Az MCP protokollt (JSON-RPC üzenetek, session kezelés, `text/event-stream`
válaszok feldolgozása) az app szándékosan nem egy kész SDK-val kezeli,
hanem közvetlenül — így a nyers protokollüzenetek is láthatók maradnak,
ami egy inspector-jellegű eszköznél kifejezetten a lényeg (részletesen:
lásd a **MCP protokoll implementáció** szekciót).

## Biztonság és adatkezelés

Az app **külső szerverekhez** csatlakozik, gyakran hitelesítő adatokkal
(Bearer token, API kulcs, cookie), ezért érdemes tudni, mi hol tárolódik:

- **Szerverprofilok** (név, URL, fejlécek — köztük a tokenek) helyben, a
  készüléken tárolódnak, a Jetpack DataStore-ban. A fejlécértékek
  **titkosítva** tárolódnak: az app **Tink** `AES256_GCM_SIV` AEAD-ciferrel
  titkosítja őket (`TokenCrypto`, `HeaderCipher` interfész), a master key
  az **Android Keystore**-ban van.
- **Napló maszkolás:** a naplóképernyő érzékeny fejléceket (`Authorization`,
  `Cookie`) maszkolva jelenít meg, így a tokenek nem olvashatók ki onnan.
- **Nincs telemetria:** az app nem gyűjt és nem küld adatot sehova. Minden
  kérés közvetlenül a te eszközről a te általad megadott szervernek megy.
- **Vigyázz, mit adsz meg:** a profilban megadott fejlécek minden kérésben
  kimennek a szervernek — csak olyan hitelesítő adatot adj meg, amit az
  adott szerverhez szándékosan használnál.

## Build

A projekt fordítása GitHub Actionsben történik (lásd
`.github/workflows/build.yml`): minden push-ra lefut a unit teszt suite,
majd elkészül a debug APK, amit workflow artifact-ként lehet letölteni.

Helyi fordításhoz Android SDK és a szokásos `./gradlew assembleDebug`
parancs szükséges.

## Használat röviden

1. Szerverlistán `+` gomb → add meg a szerver nevét, URL-jét és (ha kell)
   a hitelesítéshez szükséges fejléceket
2. Nyisd meg a profilt, majd nyomd meg a **Kapcsolódás** gombot
3. Válassz egy tool-t a listából
4. Töltsd ki a generált űrlapot, majd nyomd meg a **Hívás** gombot
5. Nézd meg a választ formázott vagy nyers nézetben, esetleg másold ki
6. A **Napló** képernyőn bármikor visszanézhető, mi ment ki és mi jött vissza

## MCP protokoll implementáció

Az app az MCP protokollt **kézzel implementálja** JSON-RPC 2.0 üzeneteként
Streamable HTTP transporton — nem használja a hivatalos Kotlin SDK-t. Ez
szándékos döntés: egy inspector eszköznél a nyers protokollüzenetek
láthatósága a lényeg, az SDK ezt elrejtené.

**Kapcsolódási sorrend:**

1. `initialize` → a válaszból kimentésre kerül a `Mcp-Session-Id` fejléc és
   a szerver `capabilities`-e
2. `notifications/initialized` — notification, nincs `id` és nincs válasz
3. `tools/list` → `result.tools[]`: `name`, `description`, `inputSchema`
4. `tools/call` → `params: { name, arguments }`

**Minden kérés** `POST <szerver URL>`, az alábbi fejlécekkel:

```
Content-Type: application/json
Accept: application/json, text/event-stream
Mcp-Session-Id: <session>            # az initialize válaszából, utána minden kérésben
MCP-Protocol-Version: 2025-06-18
<profilban megadott egyedi fejlécek>  # pl. Authorization, API kulcs
```

**Válaszkezelés** — a szerver `Content-Type`-jától függően két ág:

- `application/json` → egyszerű JSON body
- `text/event-stream` → SSE; `event: message` / `data: {...}` sorok, akár
  több event egy streamben. A `data:` sorok JSON-ját az app összegyűjti, és
  az `id` alapján párosítja a kéréshez.

A JSON-RPC `error` objektum (`code`, `message`, `data`) nyersen jelenik meg,
soha nem nyelődik el — HTTP 4xx/5xx válasz body-ja ugyanígy.

## Hibakeresés / ismert korlátok

**Gyakori hibák:**

- **„invalid JSON-RPC 2.0 request”** a szerverről — korábban előfordult: a
  kimenő kérésből kimaradt a kötelező `"jsonrpc":"2.0"` tag
  (kotlinx.serialization `encodeDefaults = false` alapbeállítása miatt).
  Javítva (`encodeDefaults = true`), és van regressziós teszt rá. Ha mégis
  ilyet látsz, ellenőrizd, hogy a szerver a Streamable HTTP transportot
  támogatja-e.
- **Kapcsolódás után minden kérés hibázik** — jellemzően a `Mcp-Session-Id`
  hiányzik vagy lejárt. A session az `initialize` válaszából jön; néhány
  szerver néhány perc után lejártatja. Oldd meg újra a kapcsolatot.
- **A válasz „beakad” / nem jön meg** — az SSE (`text/event-stream`)
  válaszág hibája lehet. A nyers naplóban megnézheted, mi jött vissza; ha a
  szerver egyáltalán nem válaszol, ellenőrizd, hogy támogatja-e az
  `Accept: application/json, text/event-stream` fejlécet.
- **HTTP 4xx/5xx** — a szerver elutasította a kérést (pl. hibás token, rossz
  URL). A hiba body-ja a naplóban olvasható.

**Helyi szerver tesztelése telefonról:**

- **USB-n:** `adb reverse tcp:3000 tcp:3000` után a telefon a
  `http://localhost:3000` címen éri el a gépeden futó szervert.
- **Hálózaton:** futtasd a szervert ngrok-kal vagy hasonló tunnellel
  (`ngrok http 3000`), és a kapott URL-t add meg a profilban.

**MVP-korlátok** (lásd még a Scope szekciót): nincs OAuth 2.1/PKCE
bejelentkezés, `resources`/`prompts`/`sampling` támogatás, és a beágyazott
objektum/tömb paraméterek csak nyers JSON mezőként szerkeszthetők. Csak
Streamable HTTP transport támogatott — a régi HTTP+SSE transport nincs
implementálva.

## Scope

Ez egy MVP: a fő MCP funkciókra (kapcsolódás, tool-lista, tool-hívás,
napló) fókuszál. Amit (egyelőre) nem tud: OAuth 2.1/PKCE bejelentkezés,
`resources`/`prompts`/`sampling`, illetve beágyazott objektum/tömb típusú
paraméterek kényelmes szerkesztése (ezekhez a nyers JSON mező használható).
