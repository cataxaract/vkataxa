## v1.2.0

### Added
- Music home sections (UI-MU-10, `music_home_sections`, on by default): the native Music home gets "Мои плейлисты" (own playlists, most recently played first), "Рекомендации" and "Новая музыка специально для тебя" (built from tracks played for at least 10 seconds); the existing "Недавнее" (`music_recent`) is placed by the same editor. Sections are reordered and hidden in Settings → Music → "Разделы Главной" or in the dock-bar editor, saved per account and reset to the native order; newly discovered native titles are added to the list on the next open.
- Upper music tab visibility (UI-MU-09 follow-up, `music_tab_order`): the dock-bar editor and Music settings keep the saved tab order, allow moving tabs and hiding/showing them, refuse to hide the last visible tab, and reset both order and visibility. Drag handles and "Переместить выше/ниже", "Изменить видимость" accessibility actions are available.
- Cached playlist playback: cached playlists now show "Слушать" and "Перемешать" in the header and start the current playlist through the existing player presenter; no second service or queue is created.
- Import result dialog: after CSV/local imports the screen shows the target, added this run, already present, not found and add errors, lists up to 100 not-found tracks, marks a partially read CSV, and opens the VK playlist or "Моя музыка". The local target uses the actual VK playlist name.
- Dedupe screen refinements: search/delete actions moved to a fixed footer ("Удалить выбранные · N"), source filters grouped in a panel, duration and ID shown in one line, protected exact duplicates explained, and deletion blocked after an incomplete scan.

### Changed
- Direct Spotify import was removed: the OAuth/Premium screen, Spotify Java API client, encrypted token store and playlist picker are gone. Import now supports only CSV (Exportify/GDPR) and local files, and Spotify Premium is no longer needed or used. Saved CSV/local paused jobs are preserved; a saved non-CSV Spotify job now asks to choose a CSV and an existing playlist.
- The import screen is rebuilt as a settings-style page with separate "CSV-плейлист" and "Локальные файлы" panels, a "Продолжить импорт" row, linked CSV playlists with a "⋯" menu and the hourly add-budget row. Dialogs follow the VKataxa dark/light theme (BUG-60).
- Smart shuffle now plans 15 source tracks ahead: it reads the playlist context (up to 2,000 tracks), takes up to three artist-diverse seeds, fills a shared candidate pool, moves/removes planned inserts when the queue changes, marks planned anchors in "Далее" and inserted tracks on the cover. The 50-inserts/session cap remains, candidate requests are capped at 12 batches, and VK 6/9/14 still stop the session without retries.
- Local import to a playlist treats a confident title/artist/duration match in the target as already present even when the VK UID differs; tracks added during matching are no longer counted twice as skipped.
- Music settings regrouped into "Воспроизведение и рекомендации", "Интерфейс и вкладки", "Импорт и поиск повторов", "Офлайн и кэш", MP3 and integrations; the import entry is now "Импорт музыки".
- With `music_offline_ready`, the cache hook returns only a validated READY file and never falls back to the raw cache path after a failed check; track IDs were removed from validator and offline-hit logs.
- `VkPlaylistApi` now exposes account-scoped user playlist and playlist-track reads for smart shuffle and import; the unused `SPOTIFY_SYNC`, `SPOTIFY_VPN` and `MAX_USERBOT` flags were removed.

### Fixed
- The seek bar no longer shows the thumb at the end and "−0:00" when the native player has no usable duration: the metadata duration is used, remaining time is recalculated, and seeking is disabled with a clear accessibility label. The compact mini-player progress uses the same values.
- Music home: catalog `music_recommended_playlists` blocks are converted into a normal playlist carousel instead of being dropped with their header, and `header_extended` blocks with only `top_title` keep the title. Empty recent history still adds no header or cards.
- When bulk selection is off, tapping a playlist row without a native click handler plays the track again; the selection indicator no longer covers the title and is drawn as a rounded square.
- The playlist smart-shuffle control no longer overlaps "Слушать"/native header actions; the action row is laid out with the control and restored when the mode is disabled.
- The dedupe delete action stays in the footer after a rescan, shows the selected count and hides for a partial report; the status is scrolled into view after search or deletion.
- Local import no longer fails with "Не найдено ни одного трека" when matching finds nothing; the result is shown with 0 added.

### Verified
- `:app:compileDevJavaWithJavac --offline` EXIT=0.
- `buildVTLDev --offline` BUILD SUCCESSFUL in 56 s; APK is 80,106,145 bytes, zipaligned and signed with the existing debug certificate (`apksigner verify` EXIT=0).
- Earlier feature checks remain in `FEATURES.md` (UI-MU-09 tab order, UI-MU-06 seek bar, BUG-64 import screen, MU-20 CSV runs). This exact APK was not installed on a device in the release step.

### Known limitations
- `music_home_sections` is on by default, but its sections/editor were not device-verified for this build (light theme, large font, TalkBack, account switch). The editor learns native section titles when the home opens; unknown blocks stay in their native place.
- `music_recent` remains off by default; "Недавнее" is added to the home editor only with that flag. `music_tab_order`, `music_smart_shuffle`, `spotify_csv_sync`, `music_offline_ready`, `music_background_playback` and `music_compact_mini_player` also remain off by default.
- Smart shuffle is limited to the read playlist (2,000 tracks), 50 inserts per session and 12 candidate batches; planned marks are visual and an insert may be skipped if recommendations run out or the queue changes. TalkBack and the stop reason still need device acceptance.
- Direct Spotify OAuth import is no longer available; CSV must be exported by the user. A saved non-CSV Spotify job cannot resume without choosing a CSV and an existing playlist.
- VK captcha (error 14) still blocks large imports, and VK may return `image_not_supported` without a solvable image; the full 755-row CSV run is unfinished.
- The large cached-catalog "Перемешать все" still fails with `FAILED BINDER TRANSACTION` and needs queue paging/trimming. Dedupe deletion remains user-driven and irreversible; destructive acceptance and light/large-font/TalkBack passes are partial.
- APK metadata remains VK 5.56.1 (4839); the mod release is 1.2.0.

## v1.1.8

### Added
- Offline playback baseline (MU-15, `music_offline_ready`, off by default): a local MP3 is published as READY only after its size/MP3 frame sync pass and an atomic `.part` replacement; legacy `track_old.mp3` files are recovered; the native player receives `file://.../vt_tracks/<id>/track.mp3`; cached lists omit missing/unreadable files; queue downloads now report one terminal success or failure.
- CSV add-only preview (MU-20, `spotify_csv_sync`, off by default): the confirmation shows the target, how many tracks will be added, already present, and preserved outside the CSV, plus file warnings/partial state. Repeat imports reuse stable source IDs and resolve the actual VK UIDs after adding.
- Music top-tab order (UI-MU-09, `music_tab_order`, off by default): drag the upper Music tabs in the dock-bar editor, save the order per account, apply it to the Music catalog, and reset it.
- "Недавнее" on the Music home (UI-MU-05, `music_recent`, off by default): the native home section is updated from actual playback history and account state, with no empty placeholder row.
- Smart-shuffle accessibility and status: recommendation rows get a TalkBack label on Android < 30, a stop reason is shown in the player/toast, and the temporary mode selector was removed from Music settings; the mode remains on the player control.

### Changed
- Smart shuffle discards a late recommendation after a manual skip, isolates an old request when the mode changes, and stops on VK 9/14 with a single request and no retries. Large queues are capped at 50 inserts per session.
- Background playback fallback now actually receives the last-activity pause (duplicate Activity entries fixed) and ignores media sessions of foreign packages; it logs the exact condition when it acquires or releases the fallback locks.
- Captcha dialog adds "Получить новую капчу", detects a placeholder image, and disables outside-touch dismissal. Paused import jobs show the saved counts and the reason (captcha/flood/budget).
- CSV import is add-only; the CSV card is hidden unless `spotify_csv_sync` is enabled, while the hourly budget control remains available.

### Fixed
- `ID3Tagger` no longer loses the file for MP3s without an ID3v2 tag or leaves only `track_old.mp3`; a failed tag restores the source before an optional publish.
- Queue download completion no longer hangs or finishes without UI feedback: synchronous failures and worker exceptions report `onFailure`, and the aggregate reports success only after all tracks, otherwise the first error once.
- Removing a cached track/playlist is account-scoped; a file shared by another playlist is kept while any membership still references it.
- Offline playback no longer silently substitutes the network for a missing local file in airplane mode; missing files are skipped from the injected list.

### Verified
- `compileDevJavaWithJavac` and the full `buildVTLDev` succeed; APK is 80,093,857 bytes, zipaligned and signed with the existing debug certificate.
- JVM fake-data runs: cache validator (valid/ID3/random/tiny/missing/legacy recovery) and queue aggregate (all success, success+failure, first error) pass.
- Device A001T (Android 16): airplane-mode cold start shows cached tracks; a selected track logs `VT:MusicCache: offline hit`, plays `file://.../track.mp3` with ExoPlayer READY, pause keeps position (15,156 ms), next/prev work, shuffle changes the playback order, and a missing file is omitted. 862 tracks became READY after legacy recovery; a new MP3 downloaded as 5,690,202 bytes without `_old`.
- Background playback: Home, lock screen (~60 s, Dozing) and forced Doze (~90 s, IDLE) keep PLAYING and advance the track; `PlayerService` is foreground and holds the native lock; pause/stop release the locks; media keys 85/87/88 work. Forced fallback acquired `VKataxa:MusicBackground` and a Wi-Fi lock, then released both on pause.

### Known limitations
- "Перемешать все" from the cached catalog with a large restored queue still fails with `FAILED BINDER TRANSACTION` (parcel 5,746,844 bytes); `PlayerService` does not start. The baseline selected-track/next/prev/shuffle path works, but queue paging/trimming is still needed.
- Full device playlist-download completion and two-playlist membership deletion remain unverified; the file stayed after "Удалить из кеша" with another playlist reference, but membership was not read independently from the DB.
- `music_offline_ready`, `spotify_csv_sync`, `music_tab_order`, `music_recent`, `music_background_playback` and `music_smart_shuffle` remain off by default. Real VK captcha submission, full 100-track import, light theme, large font and TalkBack acceptance are still pending.
- Background fallback cannot connect on a cold start with foreground service denied and no previously posted VK media notification (no media token).
- Smart shuffle remains limited to the active queue, 50 inserts/session and a fixed activation interval; the cached-catalog shuffle blocker above is separate.
- APK metadata remains VK 5.56.1 (4839); the mod release is 1.1.8.

## v1.1.7

### Added
- Manual VK captcha (BUG-16): error 14 opens a dialog with the captcha image and code field; `validation_url`/placeholder falls back to the browser, the answer is sent as a single `captcha_sid`/`captcha_key` retry, and the paused job/offset survives a restart. No OCR, anti-captcha services or automatic retry loops.
- CSV import target selection: after parsing, choose "My Music", an existing playlist or a new playlist (name prefilled); tracks already in the target are skipped, duplicate CSV rows are not added twice, and a user-selected playlist is never deleted with the CSV link ("Clear link" only).
- Stable CSV IDs and large-file support (IMP-4): `Track URI`/Spotify ID, then ISRC, then a metadata hash; `CsvSnapshot` stores SHA-256, row order/count, warnings and partial status; the streaming parser handles BOM, quoted/multiline fields, duplicates, local tracks and episodes; partial/malformed files never trigger mirror deletion.
- Hourly add-budget control (BUG-27/BUG-43): the import screen offers 60/120/300/600 adds per hour; changing it applies to a paused job without waiting for the window, and the tail of the window is used instead of dropping a whole 10-track chunk.
- Music queue/UI updates: drag to reorder upcoming tracks, repeat/loop control, smart-shuffle/repeat indicators, updated compact mini-player controls, playlist track removal from the row menu and selection panel behind `music_playlist_remove_item` (off by default).

### Changed
- Error 6 is treated as flood-like together with error 9: exponential backoff, and `nextAllowedAt` is persisted so a restart does not reset the wait.
- CSV sync mappings now use stable source IDs; old `csv:<index>:<title>` mappings are migrated by an unambiguous title, while import progress keeps the existing metadata item keys so paused jobs still resume.
- CSV import is add-only when a target is chosen; the legacy CSV row "Sync" still uses mirror logic, but a partial CSV is downgraded to add-only.
- The hourly budget default remains 60; the chosen value is stored in preferences and survives restarts.

### Fixed
- BUG-16: captcha no longer remains an honest pause without a way to enter the code; error 14 still stops the queue and keeps progress.
- BUG-27/BUG-43: budget changes apply immediately; the remaining quota is consumed by a smaller final chunk.
- CSV import no longer creates a duplicate playlist when the user selects an existing target; duplicates already in that playlist or repeated in the file are skipped.
- CSV files larger than 5 MB no longer fail immediately: the parser streams and stops with a partial result at 32 MB/20,000 tracks.
- Partial/malformed CSV (unclosed quote, truncation, invalid rows) no longer removes VK tracks during sync.
- CSV parser no longer depends on row indexes, so inserting/reordering rows preserves source IDs.

### Verified
- `compileDevJavaWithJavac` and `buildVTLDev` succeed; APK is signed and installed over the previous build.
- IMP-4 JVM harness 25/25 (Exportify fixture, reorder/insert, fallback, BOM/multiline, duplicates/local/episodes, partial, SHA-256, 20k limit, item key/legacy migration); real `Liked_Songs.csv` (755 rows) and its reversed copy produce the same stable ID set.
- Device A001T (Android 16): CSV target/dedup (13 rows, one duplicate → 12 tracks; 13-row re-import into an existing playlist → +1), hourly budget 60→120 persists after force-stop, paused job resumed from 60 to 95/120 and stopped at the budget, reordered 14-row CSV → +1 track, no FATAL/SQLite/VerifyError.
- Manual captcha UI was previously checked with a fake challenge (image/field/validation_url/empty code/late continuation); a real VK error 14 was not triggered in the final run.

### Known limitations
- Real VK captcha code submission and the 100-track acceptance are still pending; the final device run did not produce error 14.
- Full 755-row import and real 100-track adds were not run; import tests used 12–14 row subsets.
- The hourly budget was set to 120 for testing and left there; a paused job may still hit the window because earlier adds count toward the rolling hour. Raise to 300/600 or wait for the window.
- Legacy CSV sync mappings are migrated only when the title is unambiguous; ambiguous/renamed rows can lose their old link (VK tracks are not deleted by an add-only import).
- `CsvSnapshot` warnings/partial state and the budget/target controls are temporary minimal UI; the dedicated import screen and snapshot presentation remain for the UI pass.
- Music queue/smart-shuffle/playlist-removal UI acceptance is partial; `music_playlist_remove_item` remains off by default.
- APK metadata remains VK 5.56.1 (4839); the mod release is 1.1.7.

## v1.1.6

### Added
- Smart shuffle (MU-17, `music_smart_shuffle`, off by default): the player shuffle control cycles ordered → shuffle → smart; smart mode inserts a VK recommendation after every N source tracks, marks it in the queue and player, stores the interval in Music settings, and keeps the current track when the mode changes. Recommendations are read-only and the playlist itself is not modified.
- Dedupe screen (MU-14, `music_dedupe`, now on by default): selected `My Music`/playlist areas are scanned on demand, exact and similar groups are shown separately, and deletion is user-driven with account/UID checks. The old music-settings dialog was replaced by a dedicated screen.
- Compact mini player (UI-MU-03, `music_compact_mini_player`, off by default): temporary card over the native mini-player with title/artist, play/pause, next and smart-shuffle state.
- Recent launched playlists (`music_recent`, off by default) are recorded from the actual VK playback context and stored per account; the earlier server-catalog approximation is gone.
- Playlist track selection (MU-02) moved to an in-list selection mode; the playlist toolbar can start smart shuffle from the current playlist.

### Changed
- `music_dedupe` now defaults to enabled; `music_smart_shuffle`, `music_compact_mini_player` and `music_recent` remain opt-in. The dev “Флаги фич” dialog still lists all registry entries and does not distinguish implemented flags from TODO placeholders.
- Music settings were tightened around the new dedupe entry; the old in-dialog duplicate scan was removed.

### Fixed
- BUG-62: `SpotifyImportActivity` no longer crashes with `RejectedExecutionException` when a stale import dialog or a late callback submits work after `onDestroy`; late UI callbacks are dropped, executor rejection is caught, and a paused job is preserved.
- BUG-63: native `ThumbsImageView` thumbnail binding is guarded against exceptions; a failed cover update leaves the placeholder/previous image instead of crashing the music list.

### Verified
- `compileDevJavaWithJavac` and `buildVTLDev` succeed; APK is signed and verified.
- BUG-63 was smoke-tested on the device: about 800 tracks of My Music were scrolled in both directions, rows without covers showed placeholders, and the crash buffer/AndroidRuntime remained empty.
- MU-17 was checked on the device with a 100-track queue: smart mode reported `source=100`, inserted a recommendation after the configured interval, and preserved the current track on mode change. MU-14's screen was checked on the phone; TalkBack acceptance is partial.

### Known limitations
- Full runtime acceptance was not run: A→B→A switching, resume-import, real sync, destructive dedupe deletion, STAT/VKMe scenarios, owner-target imports, and timeout/cancel late callbacks still need a controlled test account/playlist.
- MU-17 has a 50-inserts-per-session cap, snapshots only the currently loaded queue, and can insert a late recommendation after a manual skip; VK 9/14 was not tested on the device. The flag remains off.
- MU-14's full destructive acceptance and TalkBack pass are still pending. `music_compact_mini_player` and `music_recent` remain off by default; their UI acceptance is partial.
- BUG-16 captcha remains an honest pause with saved progress; manual captcha entry is not implemented.
- Spotify→VK mirroring is not implemented; a Spotify Developer App in development mode requires Premium for its owner, so this build does not promise a no-Premium API sync.
- APK metadata remains VK 5.56.1 (4839); the mod release is 1.1.6.

## v1.1.5

### Security
- VK access tokens no longer appear in URLs: the `vkscripts.ru` STAT webview was removed and `AudioGet` no longer sends `access_key=<token>`; tokens stay in `Authorization` headers.
- `VtLog` now redacts stack traces and JSON/query secrets (`access_token`, `refresh_token`, `client_secret`, `session_key`, `password`, `token`, `sk`); `CrashReporter` sanitizes saved/uploaded crash logs. Last.fm no longer logs its session key or raw auth response; Spotify exceptions no longer include raw response bodies.
- VK Me OAuth credentials moved from the URL query to a POST form body.

### Fixed
- BUG-51: local imports remember the selected track set in `music_import.db` v6 and resume only that set; legacy jobs without a set require an explicit selection.
- BUG-52: sync keeps the previous source→VK mapping when a match misses; a VK track is removed only when its source disappeared or was remapped.
- BUG-53: dedupe refuses to delete the last distinct UID in a group, deduplicates commands per UID, and blocks a stale plan after an account switch.
- BUG-54: cache and repository state are account-scoped. `PlaylistCacheDb` v3 stores a nullable account column, legacy rows are preserved but not attributed, cached playlist queries/deletes are account-filtered, and downloader membership is written to the launching account. A→B→A and late callbacks no longer mix state; shared files are removed only when unreferenced.
- BUG-48/BUG-55: sync/import journal, items and Spotify mapping are scoped to the account that launched the import; the target playlist owner is used only for VK API calls.
- BUG-44/BUG-47/BUG-56: a 30-second add timeout no longer refunds the hourly budget (conservative), a CSV resume locks other actions until parsing finishes, and an operation token prevents late callbacks from changing a newer import. Adds require a persisted budget reservation and intent.

### Added
- Backend for the future “Недавнее” music section (UI-MU-05): `MusicRepository.recentPlaylists()` / `refreshRecentPlaylists()` behind `music_recent` (off by default). The server recent feed returns tracks; their unique album/playlist-like objects are exposed (limit 20, account-scoped, 15-minute TTL). This is not guaranteed to be the original playback playlist and the UI section is not added yet.

### Verified
- `compileDevJavaWithJavac` and `buildVTLDev` succeed; APK installed over the previous build on the test device. App launch, Music home, My Music, Playlists, track action sheet and Settings open without a FATAL exception.
- Synthetic sqlite migrations v5→v6 (`music_import.db`) and v2→v3 (`vt_lite_cache_playlists.db`) preserve jobs/legacy rows; sync and dedupe scenario tables were checked.

### Known limitations
- Full runtime acceptance was not run: A→B→A switching, resume-import, real sync, dedupe deletion, STAT/VKMe scenarios, owner-target imports, and timeout/cancel late callbacks still need a controlled test account/playlist.
- Legacy cache and Spotify mapping rows with an unknown account are preserved but hidden; there is no “claim legacy” UI yet.
- `music_recent` is backend-only; UI-MU-05 is still TODO. The recent source is the album/playlist of recent tracks, not a guaranteed launch-playlist history.
- `MusicCacheDb`/`isCachedTrack` and the LibVKX cache count remain shared across accounts; account scoping covers playlist membership, repository state and removals.
- APK metadata remains VK 5.56.1 (4839); the mod release is 1.1.5.

## v1.1.4

### Added
- Background playback safety net (BG-01, `music_background_playback`, off by default): the mod reads the native VK Music media session from its notification and, only when playback is active in the background while `PlayerService` is not foreground, keeps a partial wake lock and a Wi-Fi lock; both are released on pause/stop and when the flag is disabled. The stock player service remains the primary path.
- Queue screen from the player list icon (UI-MU-01, `music_queue_tap`, off by default); the existing swipe is unchanged.
- Explicit "Выбрать треки" action in the playlist toolbar (MU-02, `music_bulk`, off by default); long-press selection is preserved.
- "Собрано редакцией" can be hidden on the music home (UI-MU-02, `music_hide_editorial`, off by default).
- Dedupe dialog now shows the number of exact and similar groups separately (MU-14, `music_dedupe`).

### Changed
- My Wave header and controls refreshed: a larger play/pause label, the first track row, mode chips, a rounded header and clearer loading/empty states.
- Playlist bulk selection resolves the current `MusicPlaylistScreenAdapter`, so the selection dialog no longer depends on the older merged adapter only.
- The dedupe entry now describes exact duplicates and similar tracks instead of a read-only report.

### Fixed
- Bulk selection could open with no tracks on the current playlist screen; it now reads tracks from the playlist screen adapter.
- The dedupe summary no longer hides exact duplicates when similar groups are present.

### Known limitations
- `music_background_playback`, `music_queue_tap`, `music_hide_editorial`, `music_bulk` and `music_dedupe` are feature flags disabled by default; enable them in "Флаги фич".
- Background playback was verified on the installed v1.1.3 baseline (home, lock, Doze, media buttons); the new APK with `music_background_playback` enabled was not installed or measured.
- Queue restoration after a force-stop is still not implemented; the player service stops and the queue is lost.
- The My Wave layout was checked on the device at 100% and 130% without network; light theme, TalkBack, mode switching and playback were not verified.
- Offline music library (MU-19) and the UI redesign cards (UI-01..UI-04, UI-MSG-01, UI-MU-03) are roadmap only; not included in this build.
- APK metadata remains VK 5.56.1 (4839); the mod release is 1.1.4 in README/RELEASE_NOTES and the git tag.

## v1.1.3

### Added
- Import stabilization (IMP-1): the journal is DB v5 with `source`, `key_version` and a persistent hourly add budget. Local jobs are scoped to the source (SAF tree or `media`), legacy `local` jobs are migrated, and CSV/local resume uses the saved source instead of asking for the file/folder again.
- Duplicate search in "Моя музыка" and all playlists (read-only): exact duplicates by VK track id, similar tracks by normalized artist/title/duration; totals and examples. Similar tracks can be selected with checkboxes and deleted after confirmation: "Моя музыка" unlikes, a playlist removes only that playlist entry. Behind `music_dedupe`.
- Local import selection (IMP-3): after the SAF scan, tracks can be filtered by artist/title and selected with checkboxes before choosing a target. The import footer has a Cancel action; progress is kept as a paused job. Behind `import_ui`.

### Changed
- Import add budget is reserved in `music_import.db`, refunded on failed/timeout chunks and survives restarts; the limit is 60 per rolling hour by default (`music_import_budget_per_hour`).
- A successful CSV/Spotify sync clears its journal job, so it no longer appears as a stale paused import; the label and source are stored for resume.
- Import DB access uses one helper, WAL and a safe `busy_timeout` (rawQuery in `onOpen`) to avoid SQLITE_BUSY on Android 16.

### Fixed
- Failed, cancelled or refunded chunks no longer consume the hourly budget; the budget survives an app restart.
- Legacy item keys are detected and the user gets a warning before a one-time re-search; already added VK ids are still de-duplicated.
- `resumeJob` no longer invents "Spotify" for CSV/local jobs; CSV/local resume reads the persisted source when available.
- Successful sync jobs no longer remain in the paused list after completion.

### Known limitations
- VK captcha (error 14) is still not solvable in the client. The 100-track acceptance stopped after 40 processed tracks (39 added, 1 not found); the `paused_captcha` job is saved and was not retried.
- The live Cancel action was not observed on a long import: the 1-track test import completed before the tap. The cancel path is built and installed but not end-to-end verified.
- Duplicate deletion is user-driven and irreversible; no deletions were performed during testing. Metadata-based "similar" groups may include different versions/remasters; check duration and the shown track id.
- `music_dedupe` and `import_ui` are feature flags, disabled by default; enable them in "Флаги фич".
- The hidden dev console (DEV-01) is a planned registry card, not implemented in this build.
- The 100-track acceptance (budget windows, kill, error 9/14) is still not completed.

## v1.1.2

### Added
- Local music import now lets you pick any folder with the system folder picker (SAF): the choice is remembered, the folder is scanned recursively, and "Сбросить" returns to the fast `Music/` + `Download/` scan. The import dialog shows the folder, the first track and the number of files before choosing a target.
- Music sorting: "Сортировка музыки" in Music settings with date added, title, artist and duration. The choice is stored and applied by `MusicRepository` to cached tracks, liked tracks and cached playlists; it is enabled by default and can be disabled in feature flags.
- Paused imports now remember the source name (Spotify playlist or CSV file) and show it with progress in "Прерванные импорты"; Spotify resume reuses the name.

### Changed
- Local import scans are bounded to 60 seconds / 5000 files / depth 8, so a large or unexpected folder cannot hang the import screen.
- Import journal moved to DB v4 to store the source label; existing jobs are migrated without losing progress.

### Fixed
- A track imported with corrupt/empty JSON state is no longer reset and re-added on resume; a JSON serialization failure no longer aborts the import.
- Import DB v1->v2 migration no longer drops the progress table.
- A job left in `matching`/`adding` after a force-stop is shown as paused after 5 minutes without updates and can be resumed; resume is blocked while another import is running.

### Known limitations
- Sorting applies to repository-backed lists (offline cache, cached playlists, liked store); the native online VK music catalog still uses the server order.
- CSV resume still asks for the file again; local resume still asks to start the folder import again. The label is stored, but the source URI is not.
- The SAF picker cannot access `Android/data`; move such folders to `Music/` or `Download/` first.
- Local files missing from the VK catalog are reported but not uploaded; only matched VK tracks are added.
- The 100-track acceptance import was not rerun; imports on the main account were not executed during testing.
- Quick "My Wave"/"Home" shortcuts from playlist/artist/search are blocked: this client has no `Navigator.openMusicWave/openMusicHome` and the menu would need new resources or smali changes.

## v1.1.1

### Added
- Music data facade `MusicRepository` over the existing cache and VK API: music settings, cached tracks, playlist data, track menu state and artist/playlist screens now read through one repository without visual changes.
- Account-scoped local like index (`music_likes.db`): local "liked" state survives restarts, `audio.get` is refreshed with a 15-minute TTL, and `audio.add` is deduplicated before the request.
- Bulk music operations behind `music_bulk`: long-press to select tracks, then add to a playlist, remove from "My music", download or cache. The queue uses 3 workers, a shared rate limiter, progress, cancel and captcha stop.
- Persistent import journal (`music_import.db`): target playlist, matched/missed/added tracks, resume after a captcha stop or app restart, and a paused-jobs dialog with "Continue", "Retry not found" and "Forget".
- Incremental import: CSV/Spotify and local imports add matched batches as soon as they are found; local import can target "My music", an existing playlist or a new playlist.
- Local import now scans `Music/` and `Download/`, including tracks downloaded by the mod.
- Conservative import budget: 60 additions per rolling hour, with a paused status instead of a flood-control retry.

### Changed
- Import no longer uses fixed `Thread.sleep` batches or automatic captcha retries: requests use the shared `RateLimiter`, `error 9` pauses the queue and `error 14` stops it with saved progress.
- The local import card is now "Импорт локальной музыки"; the misleading "only new / all tracks" choice was removed because existing tracks are always deduplicated.
- A 100-track import can span more than one hourly budget window.

### Fixed
- Downloaded tracks were missed because the local scanner only looked at `Music/spotify`; it now uses `Music/%` and `Download/%`.
- Opening the import progress screen could crash on Android 16 because of a `PRAGMA busy_timeout` executed in `onConfigure`; the pragma was removed while keeping WAL.
- Partial import chunks could be added twice after a restart; imports now write `add_intent`, reconcile the target and skip existing/added tracks.
- Paused jobs older than 30 days are hidden and the list is capped; stale jobs no longer clutter the resume dialog.

### Known limitations
- VK captcha (error 14) still cannot be solved in this client. Imports stop honestly and keep their progress, but a very large import must be continued later.
- The hourly budget is intentionally conservative; 100 tracks may require more than one window.
- Local import scans all of `Music/` and `Download/`, so unrelated audio files may appear in the list.
- Local import to a playlist is not incremental yet (it adds after matching); "My music" and CSV/Spotify paths are incremental.
- `v` API was not bumped: `ApiRequest.a(int)` could not be confirmed as the version setter. LibVKX has no add/import API, so VKX cannot be used as the import transport.
- The 100-track acceptance run (kill between chunks, error 9/14) was not completed because it needs a controlled test playlist; bulk-operation acceptance is also still partial.

## v1.1.0

### Added
- Local music import: scan tracks from the device, match them with VK and add only the missing ones to "My music" (dedup against `audio.get`).
- Spotify import improvements: batched search (up to 10 queries per `execute`), better title/artist/duration matching, progress with the current track and per-track statistics (added / already present / not found / errors).
- Captcha placeholder handling while VK asks for confirmation during import.

### Changed
- The own music playlist is now labelled "Понравившиеся" (ru) / "Liked" (default) instead of "My playlist".
- Developer builds can toggle feature flags from Settings → For developers (temporary dev-menu item).
- Release builds are always `zipalign`-ed and verified with `apksigner`; a missing `zipalign` now fails the build instead of being silently skipped.

### Fixed
- Translation via DeepL could hang forever on any text containing "i" (infinite `Matcher` loop) — fixed.
- The news feed could crash while filtering a post with unexpected JSON — a failed filter now keeps the post and logs the error.
- Deleting a message from the local DB could delete same-id messages in other chats; now scoped to `(dialog_id, vk_id)`.
- Deleted-message markers are deduplicated and scoped per account: no more growth with `localId = null` and no leakage between profiles.
- DNR/DNT ("do not read"/"do not type") settings are now stored per account; old rows are migrated.
- Saving a deleted photo or clearing deleted messages no longer depends on a non-null current activity.
- Music cache migration runs in a single transaction, so an interrupted upgrade no longer loses the cache.
- Settings edited in text dialogs are now written to the same preferences file the mod reads.
- Message actions no longer crash on stickers/photos without text.
- HTTP responses in users/verification lists are closed and lists are re-filled instead of growing.

### Security
- VK API requests no longer put `access_token` into URLs: the token is sent in the `Authorization: Bearer` header.
- Spotify OAuth tokens are encrypted with AES/GCM in the Android Keystore (with migration from the old plaintext prefs); the Spotify client id comes from `BuildConfig`.
- StrictMode no longer permits network on every thread: UI-thread disk/network detectors are enabled in log mode.

### Known limitations
- VK captcha (error 14) still cannot be solved in this client. Large CSV/Spotify imports may stop with a captcha request; the honest stop + resumable queue is not finished yet, so very large imports should be split manually.
- "Do not read"/"do not type" rows created before this version are assigned to the account that first opens the database after the update.
- Photos of deleted messages are still stored in one shared folder keyed by message id and are not separated per account yet.
- Spotify OAuth import still requires Premium for the owner of the Spotify application; use CSV import otherwise.

## v1.0.7

### Added
- Added the **My Wave** tab to the music section: VK recommendations via `audio.getRecommendations`, cached queues, automatic refresh and play/pause control.
- Added a Last.fm fallback (`track.getSimilar` + VK search) for cases where VK returns no recommendations or the method is unavailable.
- Added music settings for the recommendation source: Auto, VK or Last.fm.
- Added a Spotify import screen:
  - OAuth Authorization Code Flow with PKCE for Spotify accounts where the app owner has Premium;
  - CSV import without Premium (for example, a playlist exported with Exportify);
  - VK track matching, playlist creation, repeated-import synchronization and playlist deletion.
- Added a compact, theme-aware My Wave layout with mood filters, native VK track rows and a round play/pause button that switches to pause bars while music is playing.

### Changed
- The music settings screen now contains the recommendation source and Spotify import entry.
- The My Wave UI follows the current light/dark theme and accent color instead of being tied to AMOLED + green.

### Fixed
- Spotify import now uses the correct `execute.savePlaylist` response field for the new playlist id.
- Failed playlist imports clean up the partially created VK playlist.
- CSV entries can be synchronized and removed together with their VK playlist.

### Known limitations
- Direct Spotify OAuth import requires an active Premium subscription for the owner of the Spotify application. Without it, use the CSV import path.
- Last.fm fallback depends on Last.fm API availability and may have worse coverage for rare tracks.
- CSV playlist names are taken from the file name; importing a file with the same name updates the existing VK playlist.

## v1.0.6

### Added
- Deleted messages now show a red dot next to the bubble, reusing the unread-message indicator style.
- The photo viewer now offers a "Download" action for deleted photos, including photos that were restored from the local deleted-message cache.
- Added per-chat cleanup: in the chat header or dialog list menu, "Clear deleted messages" removes saved markers, restored photos and local copies of deleted messages for that chat or group. Regular messages are not touched.

### Fixed
- Saving a deleted photo no longer depends on the standard save menu item being present; the custom save action appears when a local deleted photo exists.
- The deleted-photo save confirmation now uses the localized "Photo saved" string instead of a hardcoded message.
- The deleted-message dot now renders red instead of the theme accent: `RecoloredDrawable` now applies `setTint`/`setTintList`, so the status indicator can be recolored.

### Improved
- Nested messages are decrypted only for deleted messages, and the whole deleted-message parser exits early when anti-delete is disabled; loading old history no longer performs unnecessary decryption work.
- README updated with the new deleted-photo download and per-chat cleanup options.
