<!-- =====================================================================
     Steven Piano - Android player for the self-playing acoustic piano
     Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
     Original author & creator: Steven Jin.
     Licensed under the MIT License (see LICENSE). This copyright and attribution
     notice MUST be preserved in all copies or substantial portions of the work.
     Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
     ============================================================================ -->

# Steven Piano — engineering spec

Start with `docs/CURRENT.md`. This file keeps the piano's MIDI contract and the latest releases; each release adds its
section at the end. Everything older is in `docs/archive/BUILD_SPEC-history.md`, word for word: a citation in the code such
as `BUILD_SPEC › v1.7 — M23` is a heading there. Search it, don't read it whole. `DESIGN.md` wins on anything visual.

## The piano's MIDI contract (firmware facts — the app must match them)

- BLE-MIDI service `03B80E5A-EDE8-4B33-A751-6CE34EC4C700`, characteristic
  `7772E5DB-3868-4112-A1A9-F2669D106BF3`, name "Steven Piano" **in the scan response**
  (scan by service UUID), no bonding, no encryption, one central at a time.
- **Timestamps are discarded** by the piano: events play on arrival. The phone owns
  timing and pacing. Packet framing: header byte, then a timestamp byte before **every**
  status byte; running status only within a packet.
- Throughput ≈ 1000 messages/s; a 64-byte receive queue (~21 messages) blocks the
  piano's Bluetooth task when full → **token bucket: burst 20, refill 1 message/ms**.
- Honoured: Note On/Off, Note On vel 0, CC64 (≥64 down), CC120/121/123 (all = every key
  off + pedal up). Everything else ignored. Channel numbers discarded (OMNI).
- Notes outside MIDI **24–107 are dropped** → the app folds by octave (default) or drops.
- No per-key reference counting in the piano → the app reference-counts sent keys.
- Retrigger: Note Off must precede a re-strike; 30 ms min gap; 60–95 ms min strike →
  **same-key onsets ≥ 100 ms apart** (thin faster repeats); **off before on** at equal
  times.
- Hold ceiling 2 s (firmware cuts long notes). Velocity: **send raw** file velocities.
- Stop sequence: **CC64=0 then CC123** (in that order, one packet, one channel).
  CC120/121/123 from files are never forwarded (CC121 is common at bar 1).

# v1.40 — M78: the sweep only after a fault, the cool-down, the 80 W leeway

Brief `~/.claude/plans/m78-fault-cooldown-brief.md` plus the coordinator's 80 W leeway; worktree `android-wt-m78`, branch
`m78-cooldown`, from `fb97731`. No version bump, no signing, no emulator, no firmware change. **`SafetyRecord.fault`** (key
`fault`; absent: `pending` or the coil lock, so a 1.39 trip's check keeps its sweep), set by `require()` and the `CoilOn`
outcome, cleared by a pass unless a fault came while it ran (`faultDuring`); `SafetyCheck.start(quick = !fault)` →
`CheckState.quick` (no SWEEP line); after a quick pass `SafetyHost.powerLook()` (`RailKeeper.quickLook`: `!i2cfails`
against this rail-up's, two fresh adverts 80 W above `BoardWatch.idle`; a trip is `cutAtOnce`); `LastCheck.quick`
(`lastQuick`). **The cool-down**: `RailKeeper(cool: CoolStore?, wall)`, `PlugStore` key `coolUntil` (wall ms, kept by
`pair`/`forget`), `COOL_MS` 25 min begun by `faulted()` (every former `checkDue` site) and by `cutNow`; while cooling `put`
refuses every want (logged once a reason), `wantedNow`/`holding` are false (an "on" advert is CUT) and `arm()` refuses;
wants made before the store is read wait for it, and are ended if it is cooling; `skipCooling()`. `SafetyRunner(cooling)`:
`admit` refuses (`SafetyState.cooling`, the card's `Cooling` moment), `refusal()`, `runNow` → `Deferral.COOLING` (the host's
deferral too, so a check under way stops). `AppGraph.coolWords` (15 s tick) feeds `pianoAsleep` and Piano › Power plug (the
words, **Skip the cool-down** in a `GlassAlertDialog`, Turn the piano on disabled); `setPianoOnFromAfar` and `wakeForUpdate`
refuse. **80 W**: `PowerWatch.LEEWAY_WATTS` = `UNEXPLAINED_WATTS` = `BOARD_IDLE_WATTS` = `USUAL_ABOVE_WATTS`; `CAP_WATTS` 100
stays; the idle `CoilOn` only logs (once per 30 s run). **Tests:** `RailKeeperTest` (a fault's cool-down end to end, the
coil-on cut with a new keeper and Skip, the non-fault CUTs, the quick look; the leeway numbers), `SafetyRunnerTest` (quick
by hand, cooling then the sweep, a fault during a quick check; the sweep tests now start from a fault), `SafetyStoreTest`
(the fault's round-trip and migration), `PowerWatchTest` (80 W after the piece and at the usual idle).

## The release: 1.40 (versionCode 51)

M78 merged: the key sweep only after a fault CUT (other checks quick and silent), a 25-minute cool-down after a fault (persisted; Skip in Power plug behind the PIN), and an 80 W leeway on every power trip (the 100 W rail-up cap kept).

# v1.41 — a new version in place: INDEX.csv's `replaces`

From `2a6e7a1` (1.40), in the main checkout; the library side (writing the column) is another session's. No schema change
(Room v7 stays). **`IndexCsv.Row.replaces: Set<String>`**: the column found by its header name `replaces` only (none
without a header), its values apart by whitespace, each kept when it is 64 hex digits (lower-cased, in the field's
order), else left out; an index without it reads as before. **`Importer.prepare`**: a SHA-256 seen in the batch or found
(`findBySha`) is a duplicate as before, `replaces` unread; else the parse and `PieceFiles.write` (`<sha256>.mid`), then
`replace(row, file)`: `ImportStore.oldestBySha(replaces)` (`PieceSql.OLDEST_BY_SHA`: the lowest id; 500 hashes a query)
and `ImportStore.replaceFile(earlier.copy(sha256, fileName, sourceName, sizeBytes, durationMs, noteCount), collection)`:
`PieceSql.REPLACE_FILE`, an `UPDATE OR IGNORE` of those six columns by id (0 rows: another piece holds the SHA-256, or
the piece is gone), then the row's collection linked as `insertAll` links (`playlistId(name, imported = true)`;
`addPiece` IGNORE keeps a piece already in it where it is), in one transaction. Names, `collection`, `addedAt`,
`favorite`, `playCount`, `lastPlayedAt`, `genre`, `appleGenre`, artwork rows and links are not touched. On true the old
file is deleted, `Importer(replaced = …)` hears the id (`AppGraph`: `ArtworkRepository.forgetRollCard`, the card's file
and its bitmap, `BitmapCache.remove`) and the outcome is `Replaced` (its SHA-256 goes to the batch's playlist as any
piece's does, D2); with no earlier version held, or false, the file is a new piece as before. Both store methods have
defaults (none found, nothing written), as `artistGenres` has. `ImportProgress.replaced` (and in `piecesChanged`); the
log's ", N replaced" only when some were; `WebApi.import`'s `replaced` and the panel's "N replaced" (`library.js`);
`ImportCopy.summary` "Imported N pieces, replaced M" / "Replaced M pieces"; `LibraryPack`'s NOT_READ counts replaced
pieces as read. **Tests:** `IndexCsvTest` (+4: the column, an index without it, bad values, no header), `ImporterTest`
(+8: a replace keeps the id, favorite, plays, rename, genre and `addedAt` and swaps the SHA-256, the file, its size,
length and notes, the old file deleted, the row's playlist, the roll card's hook, the log; a hash the library lacks
brings a new piece; no column, a new piece beside the old; a known SHA-256 a duplicate whatever `replaces` names; the
first added of several; a new version that is no MIDI file fails and leaves the piece; a refused replace brings a new
piece; a zip's replaced piece in the zip's playlist), `PieceSqlTest` (new: both statements on Room's v7 export through
sqlite-jdbc: only the six columns written, the unique index, the first added), `ImportCopyTest` (+1), `WebApiTest` (the
`replaced` key).

## The release: 1.41 (versionCode 52)

A new version in place (INDEX.csv's `replaces`). 1.40 (versionCode 51, M78) was already out when this began, so it is 1.41.

## Fixed after the release: the corpus check

`midi/INDEX.csv` now lists the modern songs too (2,392 rows: the three classical collections' 1,727, then 665 under
`modern/`), so `LibraryFixtureTest -Pcorpus` failed on its count (2,392 rows made, 1,727 kept). `library_titles.csv`
stays the classical library, as the pack has it (`ChannelsTest`: 1,727 Classical, 0 Modern; `BuiltInPlaylistsTest`:
1,727): its test, now `library_titles_csv is what the importer makes of the classical collections`, makes only the rows
whose path is outside `modern/`, and those 1,727 match the fixture as it was, row by row. The modern songs are fan-made,
not for the pack, and change as the library does; `CorpusTest` still parses and lays out every file, theirs too. Tests
only (`LibraryFixtureTest.kt`, `LibraryFixture.kt`'s note), no new version. `./gradlew test`: 1,883 unit tests (12
skipped, the corpus's 7 among them), none failing; with `-Pcorpus` the same 1,883, 5 skipped (the sound render and
Studio's models), none failing: `CorpusTest` read 4,119 files (both copies of the classical library and the 665 modern
songs), and only the damaged Borodin's two copies warn.

## Fixed after the release: the library pack

`tools/publish_library.py` packed every INDEX.csv row, so its next `--upload` would have put the 665 modern songs,
fan-made transcriptions of copyrighted songs, into the public pack, which `midi/README.md` and `modern/README.md` keep
them out of and whose `licences` names only the three classical collections. `build()` now packs only the rows under
those three (`COLLECTIONS`, beside `LICENCES`) and counts the rest on the way ("left out the 665 rows under modern/").
These are the 1,727 rows `LibraryFixtureTest` makes (outside `modern/`), but named rather than excepted, so that a
folder added later stays out of a public upload until it is named with its licence. The docstring says so, README
(*Publishing a new version*) and DESIGN (*What is in it*) in a phrase each. A dry build (`--version 2`, a scratch
`--work` and `--manifest`, no `--upload`), three times, one hash: 1,726 pieces, 1,729 entries, 92,865,812 bytes of
MIDI, the Borodin copy left out, as version 1; no `modern/` path in the zip or its INDEX.csv; the pieces' SHA-256s
exactly the 1,726 of the classical files, none changed since August, so version 1's (the script as it was: 2,391
pieces, the modern songs among them). Nothing uploaded: `releases/library.json` stays version 1, and a version 2 now
would bring no new piece. Tools and docs only, no new version. `./gradlew test` (its unit tests run again, `--rerun`,
not from the cache): 1,883 unit tests (12 skipped, the corpus's 7 among them), none failing.

# M79: each school's name

From `7229090` (main: 1.40 and the unpublished 1.41), in the worktree `android-wt-m79`, branch `m79-school-name`; no
firmware change, no schema change (Room v7, D1's `0001_init.sql` stay). **The relay** (`cloud/`): `Hello.name`
(`shared/protocol.ts`; `NameMessage {t:'name', name}`, `MAX_PIANO_NAME` 60) from `db.ts › panelName` (`text(…, 60)`,
null for `DEFAULT_NAME` "New piano"); `PianoRoom.connectTablet` reads `name` with the secret (`SELECT secret_hash,
pending_secret_hash, pending_until, name`: the revoke test's hook keys on the prefix) and says it in the hello; the new
RPC `PianoRoom.renamed(pianoId, name)` sends `{t:'name'}` to a connected tablet, and the console's `PATCH
/api/pianos/<id>` calls it after D1's write, best effort (a relay that doesn't answer leaves the rename standing; the
next hello carries it). The room keeps the name (`keepName`: memory and storage `name`, written only on a change;
`forget` clears it) for `offline(api, method, name)`: `offlinePage(name)`, HTML-escaped, in the `<title>` ("… ·
offline") and the eyebrow; the style and its hash are unchanged, and `OFFLINE_PAGE` is the page without a name. Older
tablets ignore `hello.name` and drop `name` (an unknown `t`, one log line). **The short address**:
`cloud/src/short/index.ts` (only a default export) and `cloud/wrangler.short.jsonc` (`playerpiano-stevenjin`,
`workers_dev`, no bindings, vars `RELAY_URL` and `PIANO_ID` "", `ShortEnv`): every method and path → `302`
`${RELAY_URL origin}/p/${PIANO_ID}${pathname}${search}`, `Cache-Control: no-store`, `withSecurity` (HSTS, nosniff,
DENY, no-referrer, CORP); a `PIANO_ID` that isn't 12 base32 letters, or a `RELAY_URL` not https (http only for localhost): `503`
`text/plain` "This piano isn't set up yet." with `API_CSP`. `npm run deploy:short`; not deployed. **The app**:
`RelayProtocol.pianoName` (a string, trimmed, 1–60, no control characters; anything else null, leniently),
`RelayMessage.Hello.name` (default null; encoded only when set) and `RelayMessage.Name`; `RelayClient(named)` hands the
name from every hello and every `name` after the hello to one keeper per connection (a conflated channel, in order);
`WebService` keeps it with `SettingsRepository.setCloudPianoName(pianoId, name)`, written only while that id is the
enrolment; `setCloudEnrolment` and `forgetCloud` remove it; `PianoSettings.cloudPianoName` reads it only with a piano
id. `WebAddresses.name` (from `WebPanel`) is the state's `web.name` (null without). `CloudSection`: a `NoteLine`
(`CloudCopy.named`) under the link while enrolled with a name. **The panel**: `[data-piano-name]` on the rail's
`.piano-name` and the gate's and offline card's eyebrows; `app.js › applyName(state.web.name)` in `onState` sets them and
`document.title`, "Steven Piano" without one; `.piano-name` wraps (`overflow-wrap: anywhere`). `request.html` and the
poster are unchanged. **Tests:** cloud `name.test.ts` (new: the hello's name, null for New piano; a console rename
reaches the tablet at once, then the offline page's escaped title and eyebrow), `short.test.ts` (new: `/` and
`/request?x=1`, the headers; 503 for an empty, missing or malformed id and a bad relay; the config),
`forward.test.ts` (the hello's `name`), `entrypoints.test.ts` (the short Worker exports only its handler):
`npm test` 90 tests in 21 files (85 before), `npm run typecheck` clean; the app's `RelayProtocolTest` (+1, and the
round trip), `RelayClientTest` (+1: the hello's name, a rename, none, a name before the hello dropped), `SettingsRepositoryTest` (kept for its enrolment only, cleared by a new
enrolment and by Forget, a late hello after Forget keeps nothing), `WebApiTest` (`web.name`, null or the name):
`./gradlew testDebugUnitTest lintDebug assembleDebug`: 1,885 unit tests (12 skipped), none failing; lint's two
warnings are main's (a newer AGP and sqlite-jdbc).

## The release: 1.42 (versionCode 53)

M79 (each school's name on its panel, and a school's short address) on top of 1.41 (versionCode 52, a new version in
place), which was committed but never published, so 1.42 carries both. The cloud's relay and console need deploying
with it for the name to reach the tablets; the short Worker `playerpiano-stevenjin` once Fessenden's tablet is enrolled.

# v1.43 — album covers from the song zip: INDEX.csv's `cover`

From `67c5f77` (1.42), in the main checkout; the library side (the covers and the columns in the song zips) is the song
search's, `midi-work/scripts/covers.py` and `build_all_zip.py`. No schema change (Room v7 stays). **`IndexCsv.Row.cover:
String?`, `coverAlbum: String`**: the columns found by their header names `cover` and `cover_album` only (none without a
header); a cover is kept when it ends in .jpg, .jpeg or .png (any case), backslashes made slashes, and no segment is
"..", else null; the credit trimmed. **`OpenedSource.openFile`** (a parameter, `{ null }` by default) and
**`openCover(row)`**: `indexBase + row.cover` opened through it; `ZipSource.open(path)` finds an entry by
`IndexCsv.normalizePath` (either slash, any case; hidden entries are not listed), null when none; the three zip sources
pass it (`openSource`'s Zip, `openLocalZip`, `AppWebBackend`'s upload); a tree's and picked files' don't. **`Importer`**:
`run` keeps, by SHA-256, the first row naming a cover of each outcome with a SHA-256 (ready, duplicate, replaced); after
`flush()` and `link()`, `keepCovers`: per SHA-256, `findBySha` (none: skipped), `openCover` read through
`ImportLimits.readCapped(MAX_COVER_BYTES = 1 MB)` (null: logged "…: missing, or larger than 1 MB", the cover named in
debug builds only), then `covers(pieceId, image, coverAlbum)`, a new constructor hook (`{ false }` by default),
counted when true; an `IOException` or a `RuntimeException` is logged and the next goes on, cancellation is checked
between covers. `ImportProgress.covers` (not in `piecesChanged`: the covers come through the artwork rows); the log's
", N covers" only when some were; `WebApi.import`'s `covers` and the panel's "N covers added" (`library.js`);
`ImportCopy.summary`'s "N covers added." after what came in. **`AppGraph`** passes `covers = { id, image, album ->
artwork.keepZipCover(id, image, album) }`; **`ArtworkRepository.keepZipCover`** is `coverStore.keep(pieceId, image,
sourceUrl = null, sourceTitle = album.ifBlank { ArtworkEntity.FROM_SONG_ZIP })` == `Fetched.Saved`, the album-cover
lookup's own path: `BitmapCache.isImage`, then `keepCover(…, unlessCovered = true)` (nothing over a piece's
`imagePath`, nor where `ArtworkPolicy.chosenByHand`), the `cover:<id>` row written OK with that credit, so
`ArtworkPolicy` never looks the piece up again and `CoverRule` treats it as found (`coversChosenByHand` doesn't list it).
**Tests:** `ImporterTest` (+6: a new piece's cover with its credit and the log; a piece already there offered its cover
once whatever copies the zip holds, a refused one not counted; a replaced piece under its own id; a missing, a 1 MB + 1
and a .gif cover skipped with the pieces as before; no columns or no `openFile`, none offered; the column's parsing:
.jpg/.jpeg/.png only, no "..", the credit trimmed, none without a header), `ZipSourceTest` (+1: `open` by path in
either slash and any case, null when missing, and `openCover` from beside the index), `ImportCopyTest` (+2),
`WebApiTest` (the `covers` key).

`./gradlew test`: 1,892 unit tests (12 skipped), none failing; `assembleRelease` passes and the provenance verifies.

## The release: 1.43 (versionCode 54)

Album covers from the song zip (INDEX.csv's `cover`).

# v1.44 — the audit: less background traffic, and code a run can read

Nothing a person sees changes, but for a notification that no longer clashes.

- **The relay's retry.** `WebService`'s 30-second look no longer nudges `RelayClient`, whose 1 s × 2ⁿ wait never got past about
  30 s because of it. Only a real network change ends the wait now, so a relay that's down gets a try every 5 minutes at most.
- **The status.** `RelayClient.STATUS_EVERY_MS` goes from 30 s to 5 minutes; a change still goes within `STATUS_SETTLE_MS`. The
  status is what refreshes a piano's row, so the relay's `FRESH_MS` goes from 3 to 11 minutes. **Deploy the relay and the
  console before publishing**, or the console shows idle tablets as offline. A socket that closes still reads offline at once;
  one that vanishes silently now takes up to 11 minutes.
- **The panel's loops.** `WebSocketHub`'s progress and ping loops wait for a client instead of ticking for nobody. The keyboard's
  polls (`NavHost`, `KeysScreen`) stay: `publishHeld` runs on the port's thread, under the keyboard's lock, before notes fan out,
  and every way to main takes a monitor there. They only run with a MIDI keyboard chosen.
- **`AppGraph` by area.** 1,961 lines become 832 and six `*Wiring.kt` files, moved line for line. `start()` is unchanged, and
  forwarders keep every `graph.x` where it was. Each wiring class is built ahead of the graph's other fields, so it may hold only
  what is lazy or plain state: an eager field there must not read the graph.
- **`ForegroundJobService`.** The six job services share their scope, foreground start and stop, and channel set-up.
- **A clash.** `LibraryService`'s notification ID and open request were Studio's (9 and 11): one notification could replace the
  other, and a tap open the other's tab. They're 13 now.
- **The docs.** `docs/CURRENT.md` is the starting page; older sections moved word for word to `docs/archive/`. `tools/release.sh`
  sets the version everywhere, runs the gate, commits and re-signs.

Seen on the emulator (`steven_piano`, the fake plug): the app starts with no error from its process; a two-part send of 1,203
songs and 997 covers through the panel; the plug paired, the piano on, a piece played from the panel; `trunk dead` gave `CHECK: 0
of 7 boards` and `TrunkFault(answered=0, total=7, cut=true)` with the 24 V off.

## The release: 1.44 (versionCode 55)

Uses less of the shared cloud allowance, and waits properly before trying again when the cloud is down. The library's download notification no longer clashes with Studio's. Tidying inside the app, with nothing else changed for you.

# v1.45 — the cool-down: 10 minutes, Skip on the card

`RailKeeper.COOL_MS` is 10 minutes (Steven; 25 since v1.40); `PowerCopy.SKIP_COOL_TEXT` reads the minutes from it. The
safety card's `Cooling` (Play refused while cooling) has **Skip the cool-down**: `SafetyRunner.holdCooling()` calls off the
card's 8-second moment, then the kiosk gate, then the confirm; Skip is `graph.skipCooling()` (as Piano › Power plug's), and
any answer closes the card (`dismiss`). The check due stays due, and runs at the next Play.

# v1.45 — M80: the strip's colour from the cover, or picked

Firmware 2.1.2's keys, as `name value` lines (no `set`): `ledcolor RRGGBB` (lower case read back, kept by `save`), `ledtint
RRGGBB|off` (never kept; a restart clears it), `ledfade 0..5000` ms, `ledambient 0..64` (only in Reactive with `reactcolor=1`);
the fact `!ledcolorproto=1` after `!restartproto`; the four after `rainspeed` in `dump`. `piano/LedColour.kt` holds the rules (which
choice sends what, which rows show, the values); `piano/LedColourKeeper.kt` sends the tint at each piece load, at connect and when the
choice changes, each value at most once a connection and only when the piano holds another, never without the fact or a writable lock.
`PianoSettingsRepository.tint()` is always a temporary write that holds nothing back; `set()` refuses `ledtint`; a test checks a save
never carries it. The cover's colour is `artLedColour` (`data/art/ArtPalette.kt`), cached in `ArtworkRepository`. The choice is the
tablet's setting (`Settings`, default Palette: today's look). The emulated piano speaks 2.1.2's dump order, read-back and refusals, and logs
`LED strip: …`.

## The release: 1.45 (versionCode 56)

The LED strip can follow each piece's album art, or a colour you pick on the tablet, with smooth fades and an optional background glow (needs piano firmware 2.1.2). After a power fault the cool-down is 10 minutes, and its popup can skip it with the kiosk PIN; the safety check still runs. Also in this update: less cloud traffic, proper waits when the cloud is down, and a notification fix.

# v1.46 — M81: the On hours back after a fault, and a faster key sweep

**The On hours after a fault.** A failure or a fault CUT ends every want, `RailKeeper.HOURS` too, and `PowerWiring.followOnHours`
tells the hours only when they change, so before 1.46 the rail CUT after every piece until the next boundary. The keeper now keeps
the hours as last told (`hoursTold`); `renewHours()` puts `HOURS` back when the rail stands `Up` with a full baseline (every board
answering, no baseline pending) while a `PLAY` want is live and the hours' own is not: from `setPhase(Up)`, and from `wanted(PLAY,
true)` when the rail is up already (the safety check's, or the stop's second taken back). A piece is wanted only once the player's
start passed `SafetyRunner.admit`, so after a fault the check it made due has passed first; the cool-down still refuses every
want, the hours' too. Keys, Turn the piano on, the safety check's own want and Test every key never renew it.

**The sweep.** `KeyTest.EVERY_MS` 300 (450), `HOLD_MS` 100 (150): about 26 s for the 84 keys. `KeyCheck.TO_MS` 280 (330), so a key's
window ends before the next strike; `KeyCheck.BEFORE_MS` 60 (120), so the baseline starts 140 ms after the key before was let go,
its damper down by then (in the bass a key shares bins with the one before). The tests' made-up piano (`Tones`) holds each key
`KeyTest.HOLD_MS`. Not yet heard on a real piano.

**The strip at rest** (firmware 2.1.3, the Player Piano chat): `ledrest 0|1`, never kept (0 at boot; back to 0 when the
Bluetooth link that set it drops; exactly `0` or `1`, else `  usage: ledrest 0|1`), the fact `!ledrestproto=1` after
`!ledcolorproto`, the row after `ledambient` in `dump`. `piano/LedRest.kt` holds the rule (1 while nothing plays, with Solid
colour, in Reactive, with Album art or Custom, outside guest play); `piano/LedRestKeeper.kt` sends it at each connection and
each change, at most once a change, only with a writable lock. What plays: `Player.pieceSounding` (from a piece's start,
paused included), `LiveState.onScreen` (the Keys tab, the only time a MIDI keyboard plays the piano), the key test (the safety
check's sweep too). `PianoSettingsRepository.rest()` is always a temporary write that holds nothing back; `set()` refuses
`ledrest`. The emulated piano speaks 2.1.3 and drops it with the link.

## The release: 1.46 (versionCode 57)

Between pieces the LED strip can glow solid in the album art's colour, then fade to the notes as a piece plays (needs piano firmware 2.1.3). The strip can follow each piece's album art or a colour you pick on the tablet, with smooth fades and an optional background glow (firmware 2.1.2). After a power fault the 24 V comes back to staying on between pieces once the safety check passes; the cool-down is 10 minutes and its popup can skip it with the kiosk PIN; and the key check is faster, about 26 s. Also in this update: less cloud traffic, proper waits when the cloud is down, and a notification fix.

# After 1.46: firmware 2.1.4 removed soft release

The Player Piano chat's 2.1.4 (Steven: the release cushion was crashing the keys) drops `softrelease`, `releasepwm` and
`releasems` from `dump`; `get` answers `  unknown setting`, a write `  unknown — soft release was removed in 2.1.4 (every key-up
is a plain cut)`. The three stay in the table with `whenListed = true`: `PianoSettings.listed` shows such a row only while the
piano's dump lists it (an older piano can still turn soft release off), a section left empty shows no eyebrow (Release), and
`PianoSettings.unlisted` keeps them out of settings search. The emulated piano speaks 2.1.4's.

# v1.47: nothing plays unless the power plug can cut the 24 V

Steven (2026-11-18): "nothing plays if the plug is not responding, as that's the only fail-safe". `RailKeeper.plugUnsafe()`:
`STUCK` while `welded`, `SILENT` after `PLUG_SILENT_MS` (2.5 min) with neither an advert (`RailPlug.silentFor`, from `PlugAdverts`) nor
an answer to a status, ARM or CUT (`answeredAt`: with the rail off its adverts are scanned at low power, but the idle watch asks
it once a minute); the keeper's own first 2.5 min are grace. While either holds every want is refused, like the cool-down (`RailMessage.PlugRefused`),
so nothing ARMs and the notes stay held; `SafetyRunner.admit` refuses Play with `PowerCopy.unsafe` on the card for a moment
(`SafetyState.plug`), and the panel's refusal says it too. With the rail up, `SILENT_CUT_MS` (20 s) without a reading stops what
plays and CUTs (`RailMessage.PlugSilent`; no coil fault, so no cool-down). No plug paired: as before. The stuck-relay verdict
now needs two readings the plug sent at least `WELD_SETTLE_MS` (6 s) after the CUT and `WELD_APART_MS` apart, both above
`weldedAbove()` (its meter trails the switch, so the old 3 s look could read the draw from before the CUT); an off advert
reading at or under it well after the CUT clears it.

## The release: 1.47 (versionCode 58)

Nothing plays unless the power plug can cut the 24 V: if its relay may be stuck on, or it stops answering, Play and the other ways of switching the 24 V on are refused, with the reason on the screen, and a piece stops if the plug goes quiet while it plays. The stuck-relay check now waits for fresh readings, so a slow plug reading no longer raises a false alarm. Soft release's settings are hidden on piano firmware 2.1.4 and later, which removed it.

# v1.48 — M82: the song sort and the Disney section

Room schema 8 (`MIGRATION_7_8`, `SchemaV8`, `8.json`, `SchemaV8Test`): nine columns on `pieces` for the measures
(`data/sort/PieceStats.kt`, at import and a file replacement; older pieces by `StatsBackfill`, never while a piece plays or
loads), the world rank and the Disney label (`data/sort/WorldRanks.kt`, `net/Deezer.kt`, two requests a second at most, only
while online and Fetch artwork automatically is on; a classical piece must match its catalogue number, its number in a set and
its movement, up to 3 searches). `PieceOrder` holds the five orders, saved as `pieceSort`; Hardest's percentile ranks are taken
across the library when listing. `Plays`: a play counts when `Played.ended` or `soundedMs` ≥ 30 s; `lastPlayedAt` as before.
`DisneySongs` matches `assets/disney_songs.json`; `DisneyLabel` an album label containing "disney". Deezer gives 100000 to
little-known tracks; those tie, and sort by plays.

# v1.48 — M83: the loudness steps calibration (firmware 2.1.5)

`velsteps` is in the table (Sound and touch, Smooth · 2..8). `piano/LoudnessSteps.kt` speaks `steptable` and `calstrike` word for
word; `audio/StepsCalibration.kt` runs it (`StepsTake` measures each strike's peak, `StepPicker` fits each key monotonically and
picks steps ≥ 4 dB apart, 2..8, from the floor, ≥ 10 dB over the room, to where it stops rising); `StepsWiring.kt` wires it, the
card is `ui/components/StepsCard.kt`, the words `ui/StepsCopy.kt`. Rows are written only at the end (uncalibrated keys get
`steptable N clear`), then `velsteps N` (the longest row), `fullpower 0`, `save`, each answered first; any stop writes nothing.
The rail wants `RailKeeper.STEPS`, watched as a piece is (`pieceNow`), each `calstrike` counted in `HeldKeys.struckOutside`.
Once `fullpower 0` is confirmed the repository records Full Power as chosen off, so presets (Snappy) are followed by `fullpower 0`
and `save`. The emulated piano speaks 2.1.5 with a synthetic ear (`EmulatedStrikes`). Unknown until the real piano: the
too-loud-room threshold (−40 dBFS), whether a solenoid's click clears the room, the undamped top keys' floors.

**M83b** (the firmware chat's advice): each strike is measured in its key's bands only (`audio/KeyBands.kt`: the fundamental and
harmonics 2–4, ±1 semitone, as the school piano is out of tune), 20–100 ms after the reply, capped at twice the window's last
40 ms, so a click alone reads as the room. Undamped keys (F6 up) wait, before the next level, until their band is within 3 dB of
the room's or 20 dB under the last strike, 2 s at most. The room is measured per key in the same bands: a key that never clears
it by 10 dB is "the room was too loud for …"; −40 dBFS broadband stays as the outer stop. About 12.6 minutes on the emulator.

# v1.48 — M85: a power board at another address on this piano (firmware 2.1.6)

The new piano's C6 board has a dead A3 switch and answers at 0x4D (Steven chose a firmware setting over a solder bridge).
Firmware 2.1.6: `boardaddr <b> <hex>|default` (trusted, coils verified off, saved in that controller's NVS, kept through OTA
and a factory reset), `!boardaddrproto=1`, `!strays` (addresses that answer and are no board, the pedal node or All Call),
`boardaddr=` the dump's last row. `piano/BoardAddress.kt` holds the rules: `suggest` offers a board only with exactly one
missing, exactly one stray the piano would take (`usable`), none already a board's, and at most one bit from the board's own
address (one stuck switch; zero bits: the switch mended, offered back with `default`). `ui/screens/piano/BoardAddressRows.kt`
draws the ticks under the power boards; `PianoSettingsRepository.converse` carries the `boardaddr` lines (`BoardAddress.ours`).
The emulated piano speaks 2.1.6; `adb shell setprop debug.stevenpiano.stuckboard 5:4d` makes a stuck C6.

## The release: 1.48 (versionCode 59)

Sort the song list by Popular, Hardest, Most keys at once or Recently played, with a Disney section. Find the loudness steps: a 12-minute listening calibration that gives each key clearly different soft-to-loud steps (needs piano firmware 2.1.5). A power board whose address switch is stuck can be ticked to work at its other address, on that piano only (needs firmware 2.1.6).

# v1.49 — M84, M87, M88: playing like a pianist (firmware 2.1.7)

**M84** (`player/PedalHold.kt`, `Melody.kt`): with `pedalon=0` a note released inside a pedal-down stretch is held to the
pedal's up, at most 10 keys held by the pedal, let go before a re-strike of its key; the melody (a melody/right-hand track
by name, else each cluster's top) in the top two loudness bands and the rest at least two under it (2.1.5's band maths and
flurry rule, `velsteps`/`velmult`/`volume` from dump). Every note the pipeline lengthens (pedal, legato, phrase-end hold) is
marked, and `PlaybackEngine` lets it go at its real strike + `hold` − 100 ms whatever the tempo (`HeldCeiling`).
**M88**: a file is "on the grid" when 95 % of its onsets sit on a 32nd or sixteenth-triplet grid (MAESTRO 0/150, Mutopia
111/111, piano-midi.de 137/150); only then Expression's timing and the legato overlap (25/40 ms, gaps under an eighth of a
beat and 120 ms, never into its own key, never past the limit, not on a pedal-held note). The timing log line ends "; on
the grid" or "; played".
**M87** (firmware 2.1.7: `velsmooth`, `strikecomp`, `holdpwm`, `holdafter`, `strikebypass`, `stepdelay`; facts `!compproto`,
`!strikelag`, `!delaykeys`): the four rows show while the dump lists them; writing `strikecomp`/`velsteps`/`fullpower`/
`strikebypass` re-reads `!strikelag`. With L = `!strikelag` > 0: Now playing (roll, falling notes, score, scrubber, the key
strip via `HeardKeys`, the panel's roll) draws at the position − L; `HeldKeys` counts each note from its note-on to its
note-off + L (the averaging window is never widened); the Keys tab and the key test/safety sweep hold `strikebypass 1` (a
temporary write, sent again at each connection). `PowerHost.pedalDown` counts only with `pedalon=1` (unknown: not counted).
The app never sends `holdpwm` unless a person changes it. Emulator: `debug.stevenpiano.strikelag <ms>` seeds key 60's delay
row; `debug.stevenpiano.pianist none` makes a 2.1.6 piano.

## The release: 1.49 (versionCode 60)

Plays more like a pianist. Typed-in pieces get the melody a touch ahead, chords rolled, notes joined smoothly and phrases shaped; recordings keep their own timing. Melody louder puts the tune over the accompaniment, and Hold notes for the pedal holds notes through the pedal marks on a piano with no pedal, always let go before the piano's safety limit. With piano firmware 2.1.7: Smooth between steps, Notes on time (soft and loud notes sound together) and Lighter hold, each off until switched on.

# v1.50 — M89: the hybrid and the board guard (firmware 2.1.8)

Firmware 2.1.8 (`strikewin 0|40..300`, `topfull 0|1`, `i2cguard 0|1`, each saved and off by default; facts `!hybridproto=1`,
`!i2cfix`, `!strayfix`, `!chipfix`, counters since boot). `piano/Hybrid.kt` holds the names, ranges and the attention rule.
The three rows sit in Loudness steps after M87's and show while the dump lists them; Lighter hold's line says it does
nothing while the strike window is on (the firmware's window takes precedence over the `holdpwm` drop). The counters are
Facts after I²C errors, listed only with `!hybridproto=1`, read again with the status (`liveFacts`) and by the web panel's
System (`diagFacts`); *Read status* now asks only for live facts the dump listed (a 2.1.7 piano answers `get !i2cfix`
"unknown"). `Attention.guard`: `!strayfix` or `!chipfix` above 0 is an item (`Part.Guard`, amber), whatever is playing and
whether the 24 V is on; `!i2cfix` never is. The power watches are unchanged: `BoardWatch` already counts each held key at
full-power watts, so the window and `topfull` are covered; the `!i2cfails` cut is untouched (the guard's read-backs count
apart). Emulator: `debug.stevenpiano.hybrid none` makes a 2.1.7 piano; `debug.stevenpiano.guardfix` seeds the counters.

## The release: 1.50 (versionCode 61)

With piano firmware 2.1.8: Full force after the strike (a soft note uses PWM only while the hammer is thrown, then holds at full power), Loudest step at full power, and Board guard (every write to the power boards is checked, and outputs that shouldn't be on are switched off), each off until switched on. Firmware and status shows the guard's counters, in amber when it had to switch off a stray output or reset a board.

# v1.51 — M90: the camera (who comes to the piano)

Copied from Steven's Pong machine ("Palm", `pong_people.py`, described by its own session; brief
`~/.claude/plans/m90-piano-faces-brief.md`). Package `faces/`, in its own process `:faces` (`FacesService`, unexported,
foreground type `camera`; `CAMERA` + `FOREGROUND_SERVICE_CAMERA`, granted by the device owner with
`setPermissionGrantState`). The main process binds it (`FacesClient`): the binder accepts the app's own uid only; calls
have a deadline, at most 3 threads and 6 queued (refused at once when full); a HELLO every 15 s, and after 3 misses the
main process kills `:faces`. Checked on the emulator: the player's lateness stays 0-3 ms with the camera off, on, frozen
(SIGSTOP; ended after 51 s) and killed (back in 5 s). Models (`FaceModels`, release `models`, SHA-256 pinned, OpenCV Zoo
48b10fa): `faces-yunet-v1.onnx` (YuNet 2023mar, MIT, 232,589 B) and `faces-sface-v1.onnx` (SFace 2021dec, Apache-2.0,
38,696,353 B), on ONNX Runtime 1.28 with inputs through direct buffers (a look 24 ms + ~16 ms a face on the emulator, not
450). `YuNet.kt` decodes and NMSes, `FaceAlign.kt` does the 5-point 112x112 alignment. `PeopleRules.kt` holds Palm's
numbers: name ≥ 0.50 with a 0.10 lead; tracking holds at 0.30 (no break, own ≥ 0.50 within 10 s) and 0.40 after one; a
new person after 3 looks (face ≥ 56 px, score ≥ 0.90, Laplacian ≥ 35; < 36 px ignored); ≤ 12 pictures, one per 20 s,
< 0.80 alike, only when sure (≥ 0.55, 0.10 lead, ≥ 0.40 to the mean); suggestions from 0.30, `not_same` remembered;
auto-merge of two unnamed only (average ≥ 0.62, closest ≥ 0.66), never two in one frame. The bench is a face ≥ 80 px wide
(a guess). Visits are computed (sighting extended within 10 s, visit gap 5 min); a player is at the bench during a piece
started on the tablet. The greeter: ticked Greet and named, Greeting on, 2 strong looks running, once a visit, 3 a day.
`PeopleDatabase` (Room, its own file, schema 1); crops and snapshots in app-private storage (backups already exclude
everything). `MinuteRecorder`: MediaCodec H.264 + MediaMuxer, one MP4 a minute, no audio track; `RecordingRules` keeps
minutes with motion or a face ± 60 s, 7 days, ≤ min(20 GB, 25% of free). Web (`FacesRoutes`, 11 READ + 6 WRITE): live MJPEG
on the tablet's own address only (one viewer, ≤ 10 fps, 5 min); over the relay (no Range, bodies ≤ 16 MB) `/api/faces/still`
as a data URL and whole minute MP4s; pictures `Cache-Control: private, no-store`; Delete everyone needs the session's
confirm. CSP gains `media-src 'self' blob:`. The tablet: `CameraCard` (Piano › System), the "Camera on" capsule and the
greeting card (`FacesOverlays`). Not settled: Delete everyone empties the file, so person ids start again (nothing of the
old ones is left to inherit); after a crash the camera is refused ~5 s and retried after 30 s; a minute left undecided by
a crash is kept until the 7 days. Emulator: boot with `-camera-front emulated` and push the models with `run-as`.

## The release: 1.51 (versionCode 62)

The piano can see who comes to it, off until switched on: the tablet's front camera learns faces, counts visitors, notes who played each piece and records the minutes when someone is there (kept 7 days, no sound). The web panel's new People page shows the live view with names, visitors, who played and the recordings, and lets you name, join and delete people. Greeting says hi on the tablet, only to people ticked on the panel. Everything stays on the tablet.

# v1.52 — the camera over Tailscale only

Steven's rule (2026-12-07): the face feature is for Tailscale devices, not the internet link. `facesRoutes()` wraps every
camera route in `tailnetOnly`: on the relay's edge (`Edge.relayed`) each answers 404 before its handler runs, signed in
or not. The panel drops the People section and its menu items (`PEOPLE_HERE = ROOT === ''`) and Settings › Camera
(`host.RELAYED`) through the relay; the phones' tab bar sizes itself to five or six places. The relay-only still and
whole-minute paths in `people.js` stay but are no longer reached. Test: `FacesRoutesTest` — every camera route through
the relay, with a good relay session, is 404 and reaches nothing.

## The release: 1.52 (versionCode 63)

The camera's People page and Settings › Camera are now only on the web panel opened over Tailscale; on the internet link they are gone and the tablet refuses every camera request there.

# v1.53 — the 24 V off before the tablet stops, held notes at full power

Steven (2026-12-28): "when the tablet is about to shut down, the power should shut down on the SwitchBot", and with PWM on, a
key held down should be at full power. The SwitchBot has no timer, so a tablet that stops leaves the 24 V as it was.

- **The battery** (`TabletBattery`, `RailKeeper.tabletBattery`, from every `ACTION_BATTERY_CHANGED`): at 10% or less and not
  charging (or "charging" with nothing plugged in: `BatteryReading.onCharger`), or 3% or less even while charging, every want ends, what plays on the piano stops and the plug is CUT at once,
  outside the routine's turn. Over at 15%, or 5% while charging; then the On hours' want comes back if it held or began
  meanwhile (never one a fault ended). Put off during a firmware update, until its outcome.
- **The power menu** (`RailKeeper.covered`, from `MainActivity.onWindowFocusChanged`): Android announces a shutdown and takes
  Bluetooth down at the same moment, so the plug is CUT before, when a panel of Android's comes over the app (the app resumed,
  the focus in none of its windows: the power menu, the notifications, a system dialog; apps aren't told which, and no
  broadcast says so). Only with nothing using the piano: a piece plays on. Back 2 s after the app is in front again, 2 minutes
  at most, with the On hours or Turn the piano on as they were. Android 10 and later.
- **Android's shutdown or restart** (`RailKeeper.tabletStopping`, from `ACTION_SHUTDOWN`, a receiver registered for the life of
  the process): the same CUT, three tries, 8 s at most (Android waits 10 s). It seldom gets there: on the emulator Bluetooth
  began to go off within 10 ms of the broadcast and was off after 0.3 s. How it went is kept (`last_shutdown`) and logged at
  the next start, when the app CUTs anyway. So a shutdown in the middle of a piece may leave the 24 V on, and a tablet switched
  off by holding its power button, or that crashes, sends nothing: the outlet timer stays the backstop.
- All are reasons of `plugUnsafe()` (`TABLET_LOW`, `TABLET_COVERED`, `TABLET_STOPPING`), so every start is refused as with a silent plug. Not
  faults: no cool-down, no safety check. A refused guest play no longer lets go of the piano.
- **Held notes** (`Hybrid.windowDue`): Full power switched off (tablet, panel, or the loudness steps' calibration once its
  settings are read again) sends `strikewin 100` first, on a piano with `!hybridproto=1` and the window off. PWM then only
  throws the hammer; a window someone set, or switched off afterwards, is left alone.

Tests: `RailKeeperTest` (the shutdown mid-piece, while waking and with a plug that misses the first try; the battery with
the On hours, a fault, an update, another instrument; the edges; the power menu with nothing playing, mid-piece, then a
shutdown, and during an update), `PianoSettingsRepositoryTest` (the window with Full power
off, an earlier firmware, the calibration).

## The release: 1.53 (versionCode 64)

The piano's 24 V power now goes off before the tablet does: when the battery is almost empty and not charging, and, if nothing is playing, as soon as the power menu opens. With Full power off, notes that are held go to full power just after the strike (piano firmware 2.1.8 or later), so there is much less electrical noise.
